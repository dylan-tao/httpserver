package com.beeico.bixi.websockets;

import com.beeico.bixi.ExchangeAttributeKeys;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.ServerConfig;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * a AbstractBufferedWebSocket allows the producer to buffer in user space (by limited
 * kernel buffer size) and provides properties to determine if the consumer is
 * reading the messages via pending()
 */
public abstract class AbstractBufferedWebSocket extends AbstractWebSocket {

  /**
   * one drain pool per virtual-thread setting. keyed on the value each socket's own
   * server carries, so a server that switched virtual threads off does not inherit the
   * pool a different server in the same process created first. two entries at most, and
   * {@code computeIfAbsent} is what makes creation single-winner - no lock, which also
   * keeps this off the monitor-based locking banned under virtual threads (JEP 444)
   */
  private static final ConcurrentMap<Boolean, ExecutorService> EXECUTORS = new ConcurrentHashMap<>(2);

  /**
   * retry interval while the queue is full: each retry re-checks the close
   * state, so a producer parked on a full queue notices a concurrent close
   * within one window (the sendFrame comment explains why put() alone
   * parked it forever)
   */
  private static final long QUEUE_RETRY_NANOS = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(10);

  /** wakes the drain task so it can exit when the connection closes */
  private static final WebSocketFrame POISON_PILL = new WebSocketFrame(OpCode.CLOSE, true, new byte[0]);

  /** webSocket.maxPendingFrameCount bounds the queue so a fast producer cannot exhaust memory */
  private final LinkedBlockingQueue<WebSocketFrame> queue =
      new LinkedBlockingQueue<>(config.getWebSocketMaxPendingFrameCount());

  /**
   * orders state-gated enqueue against close()'s Close-frame enqueue without
   * sharing {@link #lock}: the drain holds {@link #lock} during a blocking
   * socket write and producers must still be able to enqueue (and close must
   * still enqueue its Close frame) while that write runs.
   */
  private final java.util.concurrent.locks.Lock queueLock = new java.util.concurrent.locks.ReentrantLock();

  /** AtomicInteger. */
  private final AtomicInteger pending = new AtomicInteger();

  /**
   * total bytes of queued (not yet written) frames: the frame-count bound
   * alone allowed a full queue of retained frame objects when the consumer stalls
   */
  private final java.util.concurrent.atomic.AtomicLong queuedBytes = new java.util.concurrent.atomic.AtomicLong();

  /**
   * the thread running the drain task, so doClose can detect being called
   * FROM the drain task (waiting on our own future would always time out
   * and self-interrupt via cancel(true))
   */
  private volatile Thread drainThread;

  /** future. */
  private final Future<?> future;

  private static ExecutorService executor(final HttpExchange exchange) {
    return EXECUTORS.computeIfAbsent(exchange.config().getDispatchVirtualThreadEnabled(),
        AbstractBufferedWebSocket::newExecutor);
  }

  private static ExecutorService newExecutor(final boolean virtualThreads) {
    // both branches carry this library's thread name: the platform branch is the
    // one a deployment sees in a jstack, and an unlabelled pool-N-thread-M there
    // is a drain task nobody can attribute. daemon, like the h2 reader threads,
    // so a socket whose consumer never returns cannot hold the JVM open at exit
    final java.util.concurrent.ThreadFactory factory =
        (virtualThreads ? Thread.ofVirtual() : Thread.ofPlatform().daemon(true)).name("beeico-bixi-ws-buffered-", 0).factory();
    return virtualThreads ? Executors.newThreadPerTaskExecutor(factory) : Executors.newCachedThreadPool(factory);
  }

  /**
   * a AbstractBufferedWebSocket that uses the kernel default buffer sizes
   * @param exchange the upgraded exchange
   */
  protected AbstractBufferedWebSocket(final HttpExchange exchange) {
    this(exchange, 0);
  }

  /**
   * a AbstractBufferedWebSocket that allows control over the kernel buffer sizes
   * @param kernelBufferSizeBytes the kernel buffer size in bytes or 0 to use
   *          the default
   * @param exchange the upgraded exchange
   */
  protected AbstractBufferedWebSocket(final HttpExchange exchange, final int kernelBufferSizeBytes) {
    super(exchange);
    if (kernelBufferSizeBytes != 0) {
      exchange.setAttribute(ExchangeAttributeKeys.SOCKET_WRITE_BUFFER, kernelBufferSizeBytes);
    }
    future = executor(exchange).submit(() -> {
      drainThread = Thread.currentThread();
      sendFrames();
    });
  }

  @Override
  void prepareForcedClose() {
    // stop the drain task: without the pill it stays parked in
    // queue.take() after the forced close (leaked virtual thread). the
    // future wait/cancel of the graceful path is skipped here on purpose
    // - the peer is unresponsive, waiting for a stalled drain write
    // would only delay the teardown; the drain exits on the pill as soon
    // as its current write fails
    enqueuePoisonPill();
  }

  /**
   * GUARANTEE the exit pill lands in the queue WITHOUT dropping a live
   * frame and WITHOUT ever blocking the calling (teardown) thread:
   * 1. contains() fast path: an earlier close path's pill serves as-is
   * 2. offer() first: the pill is APPENDED behind every queued frame. a
   * queued CloseFrame is the peer's close handshake - a poll-then-put
   * that unconditionally drops the head frame to make room would, when the
   * drain sits between the backlog and the CloseFrame, drop exactly that
   * CloseFrame: the peer gets EOF with no close completion and
   * hangs (observed as the WebSocketDoubleCloseTest
   * full-suite flake - the JDK client's EOF handling fires onClose(1006)
   * only sometimes; with the CloseFrame delivered it fires onClose(1000)
   * deterministically)
   * 3. the full-queue fallback (offer failed = a full webSocket.maxPendingFrameCount):
   * poll one doomed head frame, refund its accounting, and RETRY the offer.
   * never put(): prepareForcedClose runs precisely against a stalled drain,
   * and a blocking put parked the teardown thread behind the write it was
   * meant to cut short; an unchecked re-offer after a null poll could lose
   * the freed slot to a racing producer and leave the drain in take()
   * forever. Every loop iteration either lands the pill, drops one frame
   * (bounded), or loses the race and retries the landing
   * 4. the remaining producers are close-racing sends whose frames are
   * doomed anyway; the read-loop's own CloseFrame enqueue sits near the
   * TAIL of a full queue, so the head-first drop order cannot reach it
   */
  private void enqueuePoisonPill() {
    while (true) {
      // fast path: a pill is already queued by an earlier close-path call
      if (queue.contains(POISON_PILL)) {
        return;
      }
      // append the pill BEHIND every queued frame: offer() never touches
      // the live frames, and the drain task (a plain take() loop) is
      // guaranteed to write each of them before it reaches the pill
      if (queue.offer(POISON_PILL)) {
        return;
      }
      final WebSocketFrame dropped = queue.poll();
      if (dropped == null || dropped == POISON_PILL) {
        // null: a racing producer took the room an offer needs, retry the
        // landing; pill: a racing close path dequeued it - the retry
        // re-lands it through the same offer
        continue;
      }
      pending.decrementAndGet();
      final var payload = dropped.getBinaryPayload();
      if (payload != null) {
        queuedBytes.addAndGet(-payload.length);
      }
    }
  }

  @Override
  void doClose(final CloseCode code, final String reason, final boolean initiatedByRemote) {
    // do NOT cancel the drain task outright: a queued CloseFrame may still
    // need to be written. enqueue a poison pill behind it and give the
    // drain task a moment to flush before the streams are closed.
    // no lock needed here: the once-only close transition is enforced by
    // the locked super.doClose; this body is safe to run twice.
    enqueuePoisonPill();
    if (Thread.currentThread() != drainThread) {
      // called from the read/user thread: wait for the drain task.
      // from the drain task itself this would deadlock on our own
      // future for the full webSocket.drainTimeout and then self-interrupt
      try {
        future.get(config.getWebSocketDrainTimeout(), java.util.concurrent.TimeUnit.MILLISECONDS);
      } catch (Exception ignored) {
        future.cancel(true);
        if (ignored instanceof InterruptedException) {
          Thread.currentThread().interrupt();
        }
      }
    }
    super.doClose(code, reason, initiatedByRemote);
  }

  /** refund the queue accounting of one frame that will never be written */
  private void refund(final WebSocketFrame frame) {
    if (frame == null) {
      // no frame left the queue: the failure happened before take() handed one out
      return;
    }
    pending.decrementAndGet();
    final var payload = frame.getBinaryPayload();
    if (payload != null) {
      queuedBytes.addAndGet(-payload.length);
    }
  }

  /**
   * sweep frames the drain task will never write and refund their queue
   * accounting. called AFTER the CLOSED transition (the afterClosed hook
   * and the drain task's exit paths): by then every producer that passed
   * the CLOSED check before enqueueing is gone, so what remains in the
   * queue besides a live pill is stranded. identity remove() keeps the
   * pill when the drain task is still running toward it - the pill is
   * what wakes it out of take()
   */
  private void sweepStrandedFrames() {
    java.util.ArrayList<WebSocketFrame> stranded = null;
    for (final WebSocketFrame f : queue) {
      if (f != POISON_PILL) {
        if (stranded == null) {
          stranded = new java.util.ArrayList<>();
        }
        stranded.add(f);
      }
    }
    if (stranded == null) {
      return;
    }
    for (final WebSocketFrame f : stranded) {
      // identity remove: WebSocketFrame has no equals/hashCode, and a
      // value-equal frame could yank the wrong object out from under a
      // live producer's just-successful offer
      if (queue.remove(f)) {
        refund(f);
      }
    }
  }

  /**
   * runs under the websocket lock right after the once-only CLOSED
   * store: a producer that passed sendFrame's CLOSED check
   * just before the close completed could still land its frame in the
   * queue - with the drain task exiting, that frame is never written and
   * its pending/queuedBytes accounting never refunds, pinning up to the
   * 16MB byte cap worth of dead ledger. sweep the strays (a live pill
   * stays: the drain task may still be walking toward it)
   */
  @Override
  void afterClosed() {
    sweepStrandedFrames();
  }

  private void sendFrames() {
    WebSocketFrame inFlight = null;
    try {
      while (true) {
        final var frame = queue.take();
        if (frame == POISON_PILL) {
          return;
        }
        inFlight = frame;
        // not sendFrame: the session may already read CLOSING (close() was
        // called) while these frames were legitimately queued before it, and
        // the lifecycle gate belongs to the accepting entry point only
        lock.lock();
        try {
          writeFrameLocked(frame);
        } finally {
          lock.unlock();
        }
        inFlight = null;
        pending.decrementAndGet();
        final var payload = frame.getBinaryPayload();
        if (payload != null) {
          queuedBytes.addAndGet(-payload.length);
        }
      }
    } catch (IOException ex) {
      // the frame whose write failed is never refunded by the loop's
      // tail: refund it here so the accounting does not leak
      refund(inFlight);
      // doClose is guarded against onException throwing: a user override
      // that fails must not strand the session OPEN on a dead consumer
      try {
        onException(ex);
      } finally {
        doClose(CloseCode.ABNORMAL_CLOSURE, ex.toString(), false);
      }
    } catch (InterruptedException ex) {
      // the drain task is cancelled via future.cancel(true) on the
      // close timeout path - interruption is the expected exit signal.
      // it can only surface from queue.take(), where no frame is in
      // flight: any frame already taken is either written or handled by
      // the IOException/RuntimeException paths
      Thread.currentThread().interrupt();
    } catch (RuntimeException ex) {
      // a wrapper stream installed via wrapResponseBody (or any future
      // unchecked failure inside the frame codec) must not leave the
      // session OPEN with a dead consumer: every later sendFrame would
      // queue silently until the byte cap. close like the IOException
      // path so producers see a closed websocket immediately
      refund(inFlight);
      final IOException wrapped = new IOException("websocket send failed: " + ex, ex);
      try {
        onException(wrapped);
      } finally {
        doClose(CloseCode.ABNORMAL_CLOSURE, wrapped.toString(), false);
      }
    } finally {
      // every exit path (pill, write failure, cancellation) ends the
      // consumer: what is still queued is stranded, and the close may
      // have completed before this task noticed - sweep as the last
      // resort so the ledger reaches zero no matter which exit won the
      // race. no-op when afterClosed already swept an empty queue
      sweepStrandedFrames();
    }
  }

  /**
   * enqueue a frame for asynchronous delivery by the drain task instead
   * of writing it synchronously: producers never block on a slow
   * consumer. the queue is bounded by both frame count
   * (webSocket.maxPendingFrameCount) and total bytes (webSocket.maxBufferedSize,
   * exceeding it throws WebSocketException with TRY_AGAIN_LATER and keeps the
   * session open);
   * a FULL queue parks the producer only for bounded offer windows, and
   * the park exits as soon as the websocket closes. close() flushes
   * queued frames before the streams are closed
   */
  @Override
  public void sendFrame(final WebSocketFrame frame) throws IOException {
    final var payload = frame.getBinaryPayload();
    final int frameBytes = payload == null ? 0 : payload.length;
    final long cap = config.getWebSocketMaxBufferedSize();
    while (true) {
      queueLock.lock();
      try {
        checkSendState(frame);
        reserveQueueBytes(frameBytes, cap);
        pending.incrementAndGet();
        // the state gate and offer share queueLock, so a data frame accepted
        // while OPEN can never land in the queue behind close()'s Close frame
        if (offerOrRefund(frame, frameBytes)) {
          return;
        }
      } finally {
        queueLock.unlock();
      }
      if (!awaitQueueSpace()) {
        throw new IOException("interrupted while queueing frame");
      }
    }
  }

  private void checkSendState(final WebSocketFrame frame) throws IOException {
    if (state == WebSocketState.CLOSED) {
      // after the drain task exited there is no consumer: frames would
      // be silently lost. fail fast like the unbuffered sendFrame does
      throw new IOException("websocket is closed");
    }
    if (state == WebSocketState.CLOSING && !frame.getOpCode().isControlFrame()) {
      // the queued Close frame has committed this session's output: a data
      // frame accepted behind it would reach the wire AFTER the close and
      // cost a compliant peer a 1002 (RFC 6455 5.5.1). control frames stay
      // enqueuable - they are the handshake itself
      throw new IOException("websocket is closing");
    }
    if (Thread.currentThread().isInterrupted()) {
      Thread.interrupted();
      throw new IOException("interrupted while queueing frame");
    }
  }

  private void reserveQueueBytes(final int frameBytes, final long cap) throws IOException {
    // the ledger runs whether or not a cap is configured. Every refund path (the
    // poison pill's victim, the stranded sweep, a failed offer) decrements
    // unconditionally, so accumulating only under a cap left
    // webSocket.maxBufferedSize=-1 counting below zero: what a test then read as
    // "bytes still queued" was a function of how many frames had been refunded
    if (cap == ServerConfig.UNLIMITED) {
      queuedBytes.addAndGet(frameBytes);
      return;
    }
    // bound the retained bytes, not just the frame count: a stalled
    // consumer with a full queue could otherwise pin one frame-size
    // per slot. CAS loop, not add-then-rollback:
    // a concurrent in-cap producer observing an over-cap producer's
    // transient inflated total was wrongly rejected
    while (true) {
      final long current = queuedBytes.get();
      if (current + frameBytes > cap) {
        // local queue resource protection, NOT a single too-large
        // message (1009): report TRY_AGAIN_LATER so the application can
        // retry, and leave the session open instead of killing it
        throw new WebSocketException(CloseCode.TRY_AGAIN_LATER, "buffered frames exceed the " + cap + " byte queue cap");
      }
      if (queuedBytes.compareAndSet(current, current + frameBytes)) {
        return;
      }
    }
  }

  /** returns true when the frame was accepted; false rolls back the reservation for a retry */
  private boolean offerOrRefund(final WebSocketFrame frame, final int frameBytes) throws IOException {
    if (queue.offer(frame)) {
      if (state == WebSocketState.CLOSED) {
        // the close may have completed and swept between the CLOSED check
        // above and this offer: remove identity-wise and refund; the sweep
        // may already have done it (remove false), so refund only if we won
        if (queue.remove(frame)) {
          queuedBytes.addAndGet(-frameBytes);
          pending.decrementAndGet();
        }
        throw new IOException("websocket is closed");
      }
      return true;
    }
    // queue full: roll back and retry outside queueLock so close() and
    // the drain are never blocked by a parked producer
    queuedBytes.addAndGet(-frameBytes);
    pending.decrementAndGet();
    return false;
  }

  private static boolean awaitQueueSpace() {
    if (Thread.currentThread().isInterrupted()) {
      Thread.interrupted();
      return false;
    }
    java.util.concurrent.locks.LockSupport.parkNanos(QUEUE_RETRY_NANOS);
    if (Thread.currentThread().isInterrupted()) {
      Thread.interrupted();
      return false;
    }
    return true;
  }

  /**
   * the number of frames queued but not yet written to the connection:
   * a stalled consumer shows up as a persistently growing value
   * @return number of frames queued but not yet written
   */
  public int pending() {
    return pending.get();
  }

  /**
   * the total bytes of queued (not yet written) frames: the stranded-
   * accounting regression asserts it reaches zero after a close (a
   * leaked value here pins up to the 16MB byte cap of dead ledger)
   * @return total bytes of frames queued but not yet written
   */
  public long queuedBytesLeft() {
    return queuedBytes.get();
  }

}
