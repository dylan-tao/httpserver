package com.beeico.bixi.http2.internal;

import com.beeico.bixi.internal.UnsyncedBufferedOutputStream;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Serializing frame writer for one HTTP/2 connection.
 * <p>
 * Every frame byte emitted by protocol code goes through this {@link OutputStream}. Producers
 * append into chunked staging buffers under a short queue lock; a dedicated writer thread owns
 * the underlying socket stream and performs the blocking write/flush syscalls. This keeps the
 * connection protocol lock free of socket I/O: a stalled peer can block only the writer thread,
 * while the reader thread can still process WINDOW_UPDATE/PING/SETTINGS and enqueue control frames.
 * <p>
 * Ordering is preserved by the FIFO queue (all producers already serialize frame construction under
 * the connection lock). Data producers call {@link #awaitCapacity(long)} outside the connection
 * lock so a slow socket applies backpressure without blocking the reader.
 */
final class Http2OutputWriter extends OutputStream {

  /** SOFT_QUEUE_BYTES. */
  private static final long SOFT_QUEUE_BYTES = 8L * 1024 * 1024;

  /** HARD_QUEUE_BYTES. */
  private static final long HARD_QUEUE_BYTES = 128L * 1024 * 1024;

  /** MAX_POOLED_CHUNKS. */
  private static final int MAX_POOLED_CHUNKS = 4;

  /** Chunk. */
  private static final Chunk FLUSH_MARKER = new Chunk(null, true);

  /** Chunk. */
  private static final Chunk SHRINK_MARKER = new Chunk(null, false);

  /** sink. */
  private final OutputStream sink;

  /** chunkSize. */
  private final int chunkSize;

  /** onFailure. */
  private final Consumer<IOException> onFailure;

  /** ReentrantLock. */
  private final ReentrantLock lock = new ReentrantLock();

  /** newCondition. */
  private final Condition notEmpty = lock.newCondition();

  /** newCondition. */
  private final Condition notFull = lock.newCondition();

  /** queue. */
  private final ArrayDeque<Chunk> queue = new ArrayDeque<>();

  /** pool. */
  private final ArrayDeque<Chunk> pool = new ArrayDeque<>();

  /** single. */
  private final byte[] single = new byte[1];

  /** current producer staging chunk, guarded by {@link #lock} */
  private Chunk current;

  /** bytes currently owned by the queue/writer, guarded by {@link #lock} */
  private long queuedBytes;

  /** stopping. */
  private boolean stopping;

  /** closed. */
  private boolean closed;

  /** failure. */
  private IOException failure;

  /** writerThread. */
  private final Thread writerThread;

  /** Chunk. */
  private static final class Chunk {

    /** data. */
    final byte[] data;

    /** len. */
    int len;

    /** flush. */
    boolean flush;

    /** barrier. */
    CompletableFuture<Void> barrier;

    Chunk(final byte[] data, final boolean flush) {
      this.data = data;
      this.flush = flush;
    }

    Chunk(final byte[] data, final int len, final boolean flush, final CompletableFuture<Void> barrier) {
      this.data = data;
      this.len = len;
      this.flush = flush;
      this.barrier = barrier;
    }

  }

  Http2OutputWriter(final OutputStream sink, final int chunkSize, final Consumer<IOException> onFailure) {
    super();
    this.sink = sink;
    this.chunkSize = (int) Math.clamp((long) chunkSize + 16, 32_768L, 65_536L);
    this.onFailure = onFailure;
    this.writerThread = Thread.ofVirtual().name("beeico-bixi-h2-writer").unstarted(this::run);
    this.writerThread.start();
  }

  @Override
  public void write(final int b) throws IOException {
    single[0] = (byte) b;
    write(single, 0, 1);
  }

  @Override
  public void write(final byte[] b, int off, final int len) throws IOException {
    if ((off | len) < 0 || len > b.length - off) {
      throw new IndexOutOfBoundsException();
    }
    if (len == 0) {
      return;
    }
    lock.lock();
    try {
      checkOpenLocked();
      int remaining = len;
      while (remaining > 0) {
        if (current == null) {
          current = borrowChunkLocked();
        }
        final int space = current.data.length - current.len;
        if (space == 0) {
          enqueueLocked(current);
          current = null;
          continue;
        }
        final int n = Math.min(space, remaining);
        System.arraycopy(b, off, current.data, current.len, n);
        current.len += n;
        off += n;
        remaining -= n;
        if (current.len == current.data.length) {
          enqueueLocked(current);
          current = null;
        }
      }
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void flush() throws IOException {
    lock.lock();
    try {
      checkOpenLocked();
      if (current != null && current.len > 0) {
        current.flush = true;
        enqueueLocked(current);
        current = null;
      } else {
        queue.addLast(FLUSH_MARKER);
        notEmpty.signal();
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Block the calling producer (outside the connection protocol lock) while the writer queue is
   * above its soft byte budget. Used for DATA payloads only; control/header frames must never block
   * the reader thread.
   */
  void awaitCapacity(final long bytes) throws IOException {
    if (bytes <= 0) {
      return;
    }
    lock.lock();
    try {
      final long limit = Math.max(SOFT_QUEUE_BYTES, bytes);
      while (!closed && failure == null && queuedBytes + bytes > limit) {
        try {
          notFull.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          final InterruptedIOException interrupted = new InterruptedIOException("interrupted waiting for http2 write capacity");
          interrupted.initCause(e);
          throw interrupted;
        }
      }
      checkOpenLocked();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Enqueue a flush barrier and wait until every byte queued before it reached the sink (and the
   * sink flush completed). Used by graceful connection close and the bounded GOAWAY best-effort.
   */
  void flushAndWait() throws IOException {
    final CompletableFuture<Void> barrier = enqueueBarrier();
    if (barrier == null) {
      return;
    }
    try {
      barrier.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      final InterruptedIOException interrupted = new InterruptedIOException("interrupted waiting for http2 writer flush");
      interrupted.initCause(e);
      throw interrupted;
    } catch (ExecutionException e) {
      final Throwable cause = e.getCause();
      if (cause instanceof IOException io) {
        throw io;
      }
      throw new IOException("http2 writer flush failed", cause);
    }
  }

  /** Enqueue a flush barrier and wait at most {@code timeoutMillis}; false on timeout */
  boolean awaitFlush(final long timeoutMillis) throws IOException {
    final CompletableFuture<Void> barrier = enqueueBarrier();
    if (barrier == null) {
      return true;
    }
    try {
      barrier.get(timeoutMillis, TimeUnit.MILLISECONDS);
      return true;
    } catch (TimeoutException e) {
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    } catch (ExecutionException e) {
      final Throwable cause = e.getCause();
      if (cause instanceof IOException io) {
        throw io;
      }
      throw new IOException("http2 writer flush failed", cause);
    }
  }

  /** Queue an asynchronous idle shrink for the sink staging buffer and chunk pool. */
  void requestShrink() {
    lock.lock();
    try {
      if (!closed && !stopping) {
        queue.addLast(SHRINK_MARKER);
        notEmpty.signal();
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Stop accepting new frames, discard queued buffers and wake blocked producers. Idempotent.
   */
  void shutdown() {
    final List<Chunk> drained;
    lock.lock();
    try {
      if (stopping) {
        return;
      }
      stopping = true;
      closed = true;
      drained = new ArrayList<>(queue);
      queue.clear();
      queuedBytes = 0;
      if (current != null) {
        current = null;
      }
      notFull.signalAll();
      notEmpty.signalAll();
    } finally {
      lock.unlock();
    }
    final IOException closedFailure = new IOException("http2 output closed");
    for (final Chunk c : drained) {
      if (c.barrier != null) {
        c.barrier.completeExceptionally(closedFailure);
      }
    }
    if (Thread.currentThread() != writerThread) {
      writerThread.interrupt();
    }
  }

  private CompletableFuture<Void> enqueueBarrier() throws IOException {
    final CompletableFuture<Void> barrier = new CompletableFuture<>();
    lock.lock();
    try {
      if (failure != null) {
        throw new IOException("http2 output failed", failure);
      }
      if (closed || stopping) {
        return null;
      }
      if (current != null && current.len > 0) {
        current.flush = false;
        enqueueLocked(current);
        current = null;
      }
      queue.addLast(new Chunk(null, 0, true, barrier));
      notEmpty.signal();
      return barrier;
    } finally {
      lock.unlock();
    }
  }

  private void checkOpenLocked() throws IOException {
    if (failure != null) {
      throw new IOException("http2 output failed", failure);
    }
    if (closed || stopping) {
      throw new IOException("http2 output closed");
    }
  }

  private Chunk borrowChunkLocked() {
    final Chunk c = pool.pollFirst();
    if (c == null) {
      return new Chunk(new byte[chunkSize], false);
    }
    c.len = 0;
    c.flush = false;
    c.barrier = null;
    return c;
  }

  private void enqueueLocked(final Chunk c) throws IOException {
    if (queuedBytes + c.len > HARD_QUEUE_BYTES) {
      throw new IOException("http2 outbound queue limit exceeded");
    }
    queuedBytes += c.len;
    queue.addLast(c);
    notEmpty.signal();
  }

  private void releaseChunkLocked(final Chunk c) {
    queuedBytes -= c.len;
    notFull.signalAll();
    if (c.data == null) {
      return;
    }
    c.len = 0;
    c.flush = false;
    c.barrier = null;
    if (pool.size() < MAX_POOLED_CHUNKS) {
      pool.addLast(c);
    }
  }

  private void run() {
    for (;;) {
      final Chunk c = awaitNextChunk();
      if (c == null) {
        return;
      }
      if (c == SHRINK_MARKER) {
        shrinkNow();
        continue;
      }
      if (!writeChunk(c)) {
        return;
      }
      lock.lock();
      try {
        releaseChunkLocked(c);
      } finally {
        lock.unlock();
      }
    }
  }

  private Chunk awaitNextChunk() {
    lock.lock();
    try {
      while (queue.isEmpty() && !stopping) {
        try {
          notEmpty.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return null;
        }
      }
      return queue.pollFirst();
    } finally {
      lock.unlock();
    }
  }

  private boolean writeChunk(final Chunk c) {
    try {
      if (c.data != null && c.len > 0) {
        sink.write(c.data, 0, c.len);
      }
      if (c.flush) {
        sink.flush();
      }
      if (c.barrier != null) {
        c.barrier.complete(null);
      }
      return true;
    } catch (IOException | RuntimeException e) {
      final IOException ioFailure = e instanceof IOException io ? io : new IOException(e);
      fail(ioFailure, c);
      return false;
    }
  }

  private void shrinkNow() {
    try {
      if (sink instanceof UnsyncedBufferedOutputStream nos) {
        nos.releaseBuffer();
      }
    } catch (RuntimeException ignored) {
      // shrink is best-effort; connection teardown may race it
    }
    lock.lock();
    try {
      pool.clear();
      if (current != null && current.len == 0) {
        current = null;
      }
    } finally {
      lock.unlock();
    }
  }

  private void fail(final IOException error, final Chunk inFlight) {
    final List<Chunk> drained;
    lock.lock();
    try {
      if (failure == null) {
        failure = error;
      }
      closed = true;
      stopping = true;
      drained = new ArrayList<>(queue);
      queue.clear();
      queuedBytes = 0;
      current = null;
      if (inFlight != null && inFlight.barrier != null) {
        inFlight.barrier.completeExceptionally(error);
      }
      notFull.signalAll();
      notEmpty.signalAll();
    } finally {
      lock.unlock();
    }
    for (final Chunk c : drained) {
      if (c.barrier != null) {
        c.barrier.completeExceptionally(error);
      }
    }
    if (onFailure != null) {
      onFailure.accept(error);
    }
  }

}
