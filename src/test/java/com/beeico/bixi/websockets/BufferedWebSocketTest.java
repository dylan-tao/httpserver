package com.beeico.bixi.websockets;

import org.junit.jupiter.api.Timeout;

import com.beeico.bixi.api.AttributeStore;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.RequestTarget;
import com.beeico.bixi.testutil.Await;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * First coverage for AbstractBufferedWebSocket
 * the byte cap on the pending queue. the frame-count bound alone
 * allowed one frame-size of retention per queue slot when the consumer stalls,
 * so both bounds are written into the config every stub here is handed.
 */
public class BufferedWebSocketTest {

  /**
   * a response stream that blocks forever on write: the drain task parks
   * on the first frame and the queue accumulates, exactly like a stalled
   * network consumer. the latch is what makes "the drain took a frame" an
   * observable state - pending() cannot say it, because a frame stays
   * counted until its write returns
   */
  static final class BlockedOutputStream extends OutputStream {

    final CountDownLatch firstWrite = new CountDownLatch(1);

    @Override
    public void write(int b) throws IOException {
      firstWrite.countDown();
      try {
        Thread.sleep(Long.MAX_VALUE);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted");
      }
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      write(0);
    }

  }

  /**
   * the minimal exchange surface AbstractWebSocket/AbstractBufferedWebSocket touch; every
   * other abstract method is unreachable in this test
   */
  static HttpExchange stubExchange() {
    return stubExchange(new BlockedOutputStream());
  }

  static HttpExchange stubExchange(OutputStream responseBody) {
    return stubExchange(responseBody, queueConfig());
  }

  /**
   * the queue depth this suite drives, written into the config it hands the socket rather than
   * inherited from {@code ServerConfig.defaults()}: the registry default moves, and a loop that says
   * "fill the queue" while assuming 1024 slots quietly stops filling it
   */
  private static final int QUEUE_SLOTS = 64;

  /** the byte bound likewise, so the byte-cap test owns the number it expects to trip */
  private static final String QUEUED_BYTE_CAP = "8mb";

  /** both queue bounds stated on a per-server config, not the process-wide snapshot */
  private static com.beeico.bixi.api.ServerConfig queueConfig() {
    Properties props = new Properties();
    props.setProperty("webSocket.maxPendingFrameCount", String.valueOf(QUEUE_SLOTS));
    props.setProperty("webSocket.maxBufferedSize", QUEUED_BYTE_CAP);
    return com.beeico.bixi.api.ServerConfig.from(props);
  }

  /** a stub carrying the server config under test: the drain pool is picked from it */
  static HttpExchange stubExchange(OutputStream responseBody, com.beeico.bixi.api.ServerConfig config) {
    return new HttpExchange() {

      private final AttributeStore typedAttributes = AttributeStore.create();

      @Override
      public com.beeico.bixi.api.ServerConfig config() {
        return config;
      }

      @Override
      public AttributeStore attributes() {
        return typedAttributes;
      }

      @Override
      public RequestTarget target() {
        return RequestTarget.ofRaw("/ws");
      }

      @Override
      public InputStream getRequestBody() { return new ByteArrayInputStream(new byte[0]); }

      @Override
      public OutputStream getResponseBody() { return responseBody; }

      @Override
      public void close() { /* no-op callback */ }

      @Override
      public com.beeico.bixi.api.HttpPrincipal getPrincipal() {
        throw new UnsupportedOperationException();
      }

      @Override
      public com.beeico.bixi.api.HeaderMap getRequestHeaders() {
        throw new UnsupportedOperationException();
      }

      @Override
      public com.beeico.bixi.api.HeaderMap getResponseHeaders() {
        throw new UnsupportedOperationException();
      }

      @Override
      public void sendResponseHeaders(int rCode, long contentLength) {
        throw new UnsupportedOperationException();
      }

      @Override
      public String getRequestMethod() { return "GET"; }

      @Override
      public com.beeico.bixi.api.AbstractHttpContext getHttpContext() {
        throw new UnsupportedOperationException();
      }

      @Override
      public java.net.InetSocketAddress getLocalAddress() {
        throw new UnsupportedOperationException();
      }

      @Override
      public java.net.InetSocketAddress getRemoteAddress() {
        throw new UnsupportedOperationException();
      }

      @Override
      public String getProtocol() { return "HTTP/1.1"; }

      @Override
      public int getResponseCode() { return -1; }

    };
  }

  @Test
  public void testPendingQueueByteCap() throws Exception {
    CountDownLatch closed = new CountDownLatch(1);
    AtomicInteger closeCount = new AtomicInteger();
    AbstractBufferedWebSocket ws = new AbstractBufferedWebSocket(stubExchange()) {

      @Override
      protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) {
        closeCount.incrementAndGet();
        closed.countDown();
      }

      @Override
      protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

      @Override
      protected void onPong(WebSocketFrame pong) { /* no-op callback */ }

    };

    ws.state = WebSocketState.OPEN; // the stub never runs readWebsocket
    // 1MB binary frames: the drain task parks on frame 1 (blocked output),
    // the queue accumulates, and the configured byte cap must trip
    byte[] payload = new byte[1024 * 1024];
    try {
      for (int i = 0; i < 32; i++) {
        ws.sendFrame(new WebSocketFrame(OpCode.BINARY, true, payload));
      }
      Assertions.fail("the " + QUEUED_BYTE_CAP + " cap must trip before 32MB of queued frames");
    } catch (WebSocketException expected) {
      // queue byte cap is local resource protection: TRY_AGAIN_LATER, session stays open
      Assertions.assertEquals(expected.getCode(), CloseCode.TRY_AGAIN_LATER);
      Assertions.assertTrue(ws.isOpen(), "exceeding the queue byte cap must not close the session");
      Assertions.assertEquals(closed.getCount(), 1L, "no onClose may fire for a rejected enqueue");
    } finally {
      // unblocks the drain task (future.get times out and cancels with
      // interrupt) and runs the close path exactly once
      ws.doClose(CloseCode.NORMAL_CLOSURE, "test done", false);
    }
    Assertions.assertTrue(closed.await(5, TimeUnit.SECONDS), "onClose must fire exactly once");
    Assertions.assertEquals(closeCount.get(), 1, "onClose must not double-fire");
  }

  /**
   * regression guard for the full-queue/close race: if the CLOSED check
   * and the enqueue are not atomic, a close completing between them leaves
   * the producer in an unbounded put() on a queue whose drain task is
   * exiting (the poison pill never frees a FULL queue and nobody holds the
   * future to interrupt it), parking the producer virtual thread forever
   * and leaking its frame. sendFrame must notice the close within one
   * offer window and exit with an IOException; a producer that parks past
   * the close fails this test on the join timeout.
   */
  @Test
  @Timeout(value = 15_000, unit = TimeUnit.MILLISECONDS)
  public void testFullQueueSendExitsOnConcurrentClose() throws Exception {
    CountDownLatch closed = new CountDownLatch(1);
    AbstractBufferedWebSocket ws = new AbstractBufferedWebSocket(stubExchange()) {

      @Override
      protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) {
        closed.countDown();
      }

      @Override
      protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

    };

    // park the drain task on frame 1 (blocked output stream): every
    // further frame stays queued, so the configured frame-count queue fills
    byte[] payload = new byte[16];

    // the racing producer: fills the queue then keeps sending against the
    // FULL queue (the state is still OPEN). an unbounded enqueue would park
    // this thread in put() forever once the queue is full and close() runs
    var sendResult = new java.util.concurrent.atomic.AtomicReference<IOException>();
    var sending = new CountDownLatch(1);
    Thread producer = Thread.ofVirtual().start(() -> {
      try {
        sending.countDown();
        // QUEUE_SLOTS slots: fill them, plus extra frames that must park on
        // the full queue until the close frees them (a close that cannot free
        // them parks this loop forever)
        for (int i = 0; i < QUEUE_SLOTS + 64; i++) {
          ws.sendFrame(new WebSocketFrame(OpCode.BINARY, true, payload));
        }
        sendResult.set(new IOException("all frames enqueued - queue never observed full"));
      } catch (IOException e) {
        sendResult.set(e);
      }
    });
    Assertions.assertTrue(sending.await(5, TimeUnit.SECONDS));

    // wait for the full-queue park instead of guessing when it happened: more
    // frames than slots, so a pending count at the cap IS the park
    Assertions.assertTrue(Await.until(5000, () -> ws.pending() >= QUEUE_SLOTS),
        "the producer never filled the queue, so the close raced an empty backlog");

    // the concurrent close: completes the close handshake (blocked output
    // throws in the drain, doCloseLocked runs, state -> CLOSED). the
    // parked producer must observe CLOSED within one offer window
    ws.doClose(CloseCode.NORMAL_CLOSURE, "closing while queue full", false);
    Assertions.assertTrue(closed.await(5, TimeUnit.SECONDS), "the close must complete");

    producer.join(10_000);
    Assertions.assertFalse(producer.isAlive(),
        "the producer must exit after the close instead of parking forever on the full queue");
    Assertions.assertNotNull(sendResult.get(), "the producer must terminate with the closed-websocket IOException");
    Assertions.assertEquals(sendResult.get().getMessage(), "websocket is closed",
        "the exit reason must be the closed state, not a byte-cap or interruption");

    // the accounting the leak left behind: whatever the producer enqueued
    // before the close is the drain's poison-pill-cleared remainder - the
    // producer's own exit proves no frame is stuck in put() anymore
  }

  /**
   * regression guard for the stranded-frame accounting leak: a close
   * racing a sendFrame's CLOSED check can land frames in a queue whose
   * drain task is exiting - never written, never refunded, pinning
   * pending()/queuedBytes (and up to the configured byte cap worth of dead
   * ledger) on the closed websocket. with a STALLED drain (blocked output,
   * canceled by the close timeout) the worst case is deterministic: every
   * queued frame strands. after the close the ledger must be zero -
   * otherwise pending() sits at the full stranded backlog and a re-open
   * against the byte cap is indistinguishable from a live queue.
   */
  @Test
  @Timeout(value = 20_000, unit = TimeUnit.MILLISECONDS)
  public void testCloseReclaimsStrandedFrameAccounting() throws Exception {
    CountDownLatch closed = new CountDownLatch(1);
    BlockedOutputStream blocked = new BlockedOutputStream();
    AbstractBufferedWebSocket ws = new AbstractBufferedWebSocket(stubExchange(blocked)) {

      @Override
      protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) {
        closed.countDown();
      }

      @Override
      protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

    };

    // park the drain task on frame 1 (blocked output stream): every
    // further frame stays queued - a stalled-consumer backlog
    byte[] payload = new byte[2048];
    for (int i = 0; i < 32; i++) {
      ws.sendFrame(new WebSocketFrame(OpCode.BINARY, true, payload));
    }
    // the drain taking frame 1 - and stranding in the blocked write - is what
    // leaves the rest queued, so wait on the write itself rather than on a
    // 200ms guess. pending() still reports 32 here: an in-flight frame is
    // refunded only once its write returns
    Assertions.assertTrue(blocked.firstWrite.await(5, TimeUnit.SECONDS),
        "the drain never claimed frame 1, so no backlog was stranded");

    // the concurrent close: the drain write fails on the closed stream,
    // the drain exits, the close completes - the 31 queued frames are
    // stranded with no consumer. the sweep must reclaim every one
    ws.doClose(CloseCode.NORMAL_CLOSURE, "reclaim test", false);
    Assertions.assertTrue(closed.await(10, TimeUnit.SECONDS), "the close must complete");

    // the drain task runs its finally-sweep asynchronously of doClose's
    // afterClosed hook: both are quick, but the ledger only reaches zero once
    // whichever exit won the race has refunded its frames
    Assertions.assertTrue(Await.until(5000, () -> ws.pending() == 0 && ws.queuedBytesLeft() == 0),
        "the ledger never settled (pending=" + ws.pending() + ", queuedBytes=" + ws.queuedBytesLeft() + ")");
    Assertions.assertEquals(ws.pending(), 0, "a closed websocket must not carry stranded-frame pending accounting");
    Assertions.assertEquals(ws.queuedBytesLeft(), 0, "a closed websocket must not carry stranded queuedBytes accounting");
  }

  /**
   * webSocket.maxBufferedSize=-1 turns the byte CAP off, not the byte LEDGER:
   * every refund path runs whatever the cap says, so an accumulate-only-when-capped
   * counter drifted one payload below zero per refunded frame on the unlimited
   * setting, and queuedBytesLeft() then reported a number unrelated to what the
   * queue holds. the same settlement assertion, without a cap to lean on
   */
  @Test
  @Timeout(value = 20_000, unit = TimeUnit.MILLISECONDS)
  public void testUnlimitedByteCapStillSettlesAtZero() throws Exception {
    Properties props = new Properties();
    props.setProperty("webSocket.maxBufferedSize", "-1");
    CountDownLatch closed = new CountDownLatch(1);
    AbstractBufferedWebSocket ws =
        new AbstractBufferedWebSocket(stubExchange(new BlockedOutputStream(), com.beeico.bixi.api.ServerConfig.from(props))) {

          @Override
          protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) {
            closed.countDown();
          }

          @Override
          protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

        };

    byte[] payload = new byte[2048];
    for (int i = 0; i < 8; i++) {
      ws.sendFrame(new WebSocketFrame(OpCode.BINARY, true, payload));
    }
    ws.doClose(CloseCode.NORMAL_CLOSURE, "uncapped ledger", false);
    Assertions.assertTrue(closed.await(10, TimeUnit.SECONDS), "the close must complete");
    Assertions.assertTrue(Await.until(5000, () -> ws.pending() == 0 && ws.queuedBytesLeft() == 0),
        "an uncapped ledger must still settle at zero (pending=" + ws.pending() + ", queuedBytes=" + ws.queuedBytesLeft()
            + ")");
  }

  /**
   * the drain pool is picked per socket, from this socket's own server config: one
   * static pool built from the process-wide snapshot by whichever socket arrived
   * first would make a server that switched {@code virtualThread.enabled} off keep
   * draining frames on the pool another server in the same process had chosen.
   */
  @Test
  @Timeout(value = 15_000, unit = TimeUnit.MILLISECONDS)
  public void testDrainPoolFollowsTheServersVirtualThreadSetting() throws Exception {
    java.util.Properties off = new java.util.Properties();
    off.setProperty("dispatch.virtualThreadEnabled", "false");
    AbstractBufferedWebSocket platform =
        new AbstractBufferedWebSocket(stubExchange(new BlockedOutputStream(), com.beeico.bixi.api.ServerConfig.from(off))) {

          @Override
          protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) { /* no-op callback */ }

          @Override
          protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

          @Override
          protected void onPong(WebSocketFrame pong) { /* no-op callback */ }

        };
    AbstractBufferedWebSocket virtual = new AbstractBufferedWebSocket(stubExchange()) {

      @Override
      protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) { /* no-op callback */ }

      @Override
      protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

      @Override
      protected void onPong(WebSocketFrame pong) { /* no-op callback */ }

    };
    try {
      Assertions.assertTrue(Await.until(5000, () -> drained(platform) != null), "the platform drain never started");
      Assertions.assertTrue(Await.until(5000, () -> drained(virtual) != null), "the virtual drain never started");
      Assertions.assertFalse(drained(platform).isVirtual(),
          "a server with dispatch.virtualThreadEnabled=false must not drain frames on a virtual thread");
      Assertions.assertTrue(drained(virtual).isVirtual(),
          "the default server drains on virtual threads, and its own socket is unaffected by the other one");
    } finally {
      platform.doClose(CloseCode.NORMAL_CLOSURE, "test done", false);
      virtual.doClose(CloseCode.NORMAL_CLOSURE, "test done", false);
    }
  }

  /**
   * forced close against a full queue and a stalled drain: the pill must LAND
   * without parking the calling thread. the full-queue fallback used to end in
   * {@code queue.put()} - the only drain that frees a slot is the one parked in
   * the blocked write this close exists to cut short - and the re-offers after a
   * null poll were unchecked, so a racing producer could silently swallow the
   * pill and leave the drain in {@code take()} forever
   */
  @Test
  @Timeout(value = 20_000, unit = TimeUnit.MILLISECONDS)
  public void testForcedClosePillLandsOnAFullQueue() throws Exception {
    BlockedOutputStream blocked = new BlockedOutputStream();
    AbstractBufferedWebSocket ws = new AbstractBufferedWebSocket(stubExchange(blocked)) {

      @Override
      protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) { /* no-op callback */ }

      @Override
      protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

      @Override
      protected void onPong(WebSocketFrame pong) { /* no-op callback */ }

    };
    var started = new CountDownLatch(1);
    Thread producer = Thread.ofVirtual().start(() -> {
      started.countDown();
      try {
        for (int i = 0; i < QUEUE_SLOTS + 64; i++) {
          ws.sendFrame(new WebSocketFrame(OpCode.BINARY, true, new byte[2048]));
        }
      } catch (IOException closed) {
        // the expected exit once the close lands
      }
    });
    Assertions.assertTrue(started.await(5, TimeUnit.SECONDS));
    Assertions.assertTrue(blocked.firstWrite.await(5, TimeUnit.SECONDS), "the drain never claimed frame 1");
    Assertions.assertTrue(Await.until(5000, () -> ws.pending() >= QUEUE_SLOTS),
        "the queue never filled, so the pill had room to land anyway");

    CountDownLatch returned = new CountDownLatch(1);
    Thread.ofVirtual().start(() -> {
      ws.prepareForcedClose();
      returned.countDown();
    }).join();
    Assertions.assertTrue(returned.await(5, TimeUnit.SECONDS),
        "prepareForcedClose parked behind the stalled drain instead of dropping doomed frames to land the pill");

    // finishing the close: the future wait interrupts the parked write, the
    // drain unwinds through its finally-sweep, and every dropped or stranded
    // frame refunds - the ledger must come back to zero
    ws.doClose(CloseCode.NORMAL_CLOSURE, "forced close settle", false);
    Assertions.assertTrue(Await.until(5000, () -> ws.pending() == 0 && ws.queuedBytesLeft() == 0),
        "the forced close left stranded accounting (pending=" + ws.pending() + ", queuedBytes=" + ws.queuedBytesLeft() + ")");
    producer.join(10_000);
    Assertions.assertFalse(producer.isAlive(), "the producer must exit once the close lands");
  }

  private static Thread drained(AbstractBufferedWebSocket ws) {
    try {
      java.lang.reflect.Field field = AbstractBufferedWebSocket.class.getDeclaredField("drainThread");
      field.setAccessible(true);
      return (Thread) field.get(ws);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("BufferedWebSocket has no drainThread field to read", e);
    }
  }

  /**
   * RFC 6455 5.5.1 at the buffered entry point: frames accepted BEFORE
   * close() still flush in order (the drain writes through the unguarded
   * primitive), a data frame offered after it is rejected because it would
   * queue behind the Close, and control frames stay enqueuable - they are
   * the handshake itself
   */
  @Test
  @Timeout(value = 15_000, unit = TimeUnit.MILLISECONDS)
  public void testClosingRejectsNewDataButFlushesQueued() throws Exception {
    java.io.ByteArrayOutputStream wire = new java.io.ByteArrayOutputStream();
    OutputStream out = new OutputStream() {

      @Override
      public void write(int b) {
        wire.write(b);
      }

      @Override
      public void write(byte[] b, int off, int len) {
        wire.write(b, off, len);
      }

    };
    AbstractBufferedWebSocket ws = new AbstractBufferedWebSocket(stubExchange(out)) {

      @Override
      protected void onClose(CloseCode code, String reason, boolean initiatedByRemote) { /* no-op callback */ }

      @Override
      protected void onMessage(WebSocketFrame message) { /* no-op callback */ }

    };
    ws.state = WebSocketState.OPEN; // the stub never runs readWebsocket
    byte[] payload = new byte[16];
    ws.sendFrame(new WebSocketFrame(OpCode.BINARY, true, payload));
    ws.close(CloseCode.NORMAL_CLOSURE, "bye");
    try {
      ws.sendFrame(new WebSocketFrame(OpCode.BINARY, true, payload));
      Assertions.fail("a data frame queued after close() would reach the wire behind the Close");
    } catch (IOException expected) {
      Assertions.assertTrue(expected.getMessage().contains("closing"), expected.getMessage());
    }
    ws.sendFrame(new WebSocketFrame(OpCode.PONG, true, payload));
    Assertions.assertTrue(Await.until(10_000, () -> frameIndex(wire.toByteArray(), 0x8A) >= 0),
        "the drain must flush all three frames");
    byte[] seen = wire.toByteArray();
    int binary = frameIndex(seen, 0x82);
    int closeFrame = frameIndex(seen, 0x88);
    Assertions.assertTrue(binary >= 0 && closeFrame >= 0, "the pre-close data and the Close must both reach the wire");
    Assertions.assertTrue(binary < closeFrame && closeFrame < frameIndex(seen, 0x8A), "FIFO order: queued data, close, pong");
    ws.doClose(CloseCode.NORMAL_CLOSURE, "test done", false);
  }

  /** first offset of a FIN+opcode header byte in the captured wire, or -1 */
  private static int frameIndex(byte[] wire, int finOpcode) {
    for (int i = 0; i < wire.length; i++) {
      if ((wire[i] & 0xFF) == finOpcode) {
        return i;
      }
    }
    return -1;
  }

}
