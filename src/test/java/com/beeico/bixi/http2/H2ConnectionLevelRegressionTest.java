package com.beeico.bixi.http2;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Regressions for h2 connection-level behaviour:
 * malformed frames and broken handlers must stay stream-scoped - they may
 * never tear the connection down without a GOAWAY, wedge the reader thread,
 * or leak the in-progress accounting that gates the final flush.
 */
public class H2ConnectionLevelRegressionTest {

  private AbstractHttpServer server;

  private final AtomicInteger okRequests = new AtomicInteger();

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/ok", ex -> {
      okRequests.incrementAndGet();
      ex.sendResponseHeaders(200, -1);
    });
    server.createContext("/boom", ex -> {
      // handler dies BEFORE any response headers: if the missing-:status
      // encode IOException is allowed to escalate, it takes the whole
      // connection down
      throw new RuntimeException("handler died before responding");
    });
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  /**
   * a handler that dies before sendResponseHeaders is answered with a
   * stream-level 500 (h1 parity): the connection stays usable for other
   * streams. a connection-scoped failure would leave it zombie - later
   * responses without END_STREAM would hang the client
   */
  @Test
  public void testHandlerDeathStaysStreamScoped() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int bad = client.sendRequest("GET", "/boom", true);
      var r = client.awaitResponse(bad);
      // the stream must fail with a definite 500, not hang
      Assertions.assertNull(r.rstErrorCode(), "uncommitted handler failure is answered with 500, not a reset");
      Assertions.assertEquals(r.status(), 500, "handler death before commit must answer 500");
      Assertions.assertFalse(r.goaway(), "a broken handler must not kill the connection");
      // the connection must still serve
      int ok = client.sendRequest("GET", "/ok", true);
      var okResp = client.awaitResponse(ok);
      Assertions.assertEquals(okResp.status(), 200, "connection must survive a broken handler");
      Assertions.assertFalse(okResp.goaway());
    }
  }

  /**
   * a truncated PRIORITY HEADERS frame must be a FRAME_SIZE_ERROR
   * connection error (GOAWAY visible to the client), never an uncaught
   * ArrayIndexOutOfBoundsException tearing the TCP connection silently
   */
  @Test
  public void testTruncatedPriorityHeadersGetsGoaway() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      // HEADERS len=4 flags=PRIORITY: too short for the 5 priority bytes
      client.writeRawFrame(H2Client.TYPE_HEADERS, 0x20, 1, new byte[] {0, 0, 0, 2});
      var r = client.awaitResponse(1);
      Assertions.assertTrue(r.goaway(), "a truncated frame must GOAWAY (connection error)");
      Assertions.assertEquals(client.goawayErrorCode, 0x6, "FRAME_SIZE_ERROR (RFC 7540 6.2)");
    }
  }

  /**
   * a PADDED HEADERS frame with length 0 must be FRAME_SIZE_ERROR, not a
   * raw IOException misdiagnosed as end-of-stream
   */
  @Test
  public void testEmptyPaddedHeadersRejected() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      client.writeRawFrame(H2Client.TYPE_HEADERS, 0x08, 1, new byte[0]);
      var r = client.awaitResponse(1);
      Assertions.assertTrue(r.goaway(), "an empty PADDED frame must GOAWAY");
      Assertions.assertEquals(client.goawayErrorCode, 0x6, "FRAME_SIZE_ERROR");
    }
  }

  /**
   * an overflowing HPACK varint (dynamic table size update with 5
   * continuation bytes wrapping the int accumulator) must be a
   * COMPRESSION_ERROR connection error. accepting the wrapped NEGATIVE
   * size silently wipes the table and permanently desyncs the
   * connection's HPACK state
   */
  @Test
  public void testVarintOverflowRejected() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      // size update, 5-bit prefix 31, continuation bytes 0,0,0,0 then
      // 0xFF (contributes a negative amount once wrapped) then 0x00
      byte[] block = H2Client.encodeHeaders(":method", "GET", ":scheme", "http", ":path", "/ok", ":authority", "x");
      java.io.ByteArrayOutputStream payload = new java.io.ByteArrayOutputStream();
      payload.write(0x3F);
      payload.write(0x80);
      payload.write(0x80);
      payload.write(0x80);
      payload.write(0x80);
      payload.write(0xFF);
      payload.write(0x00);
      payload.write(block);
      client.writeRawFrame(H2Client.TYPE_HEADERS, H2Client.FLAG_END_HEADERS | H2Client.FLAG_END_STREAM, 1,
          payload.toByteArray());
      var r = client.awaitResponse(1);
      Assertions.assertTrue(r.goaway(), "an overflowing varint must GOAWAY (COMPRESSION_ERROR)");
      Assertions.assertEquals(client.goawayErrorCode, 0x9, "COMPRESSION_ERROR (RFC 7541 5.1)");
    }
  }

  /**
   * a WINDOW_UPDATE overflow (two 2^31-1 increments) must reset the
   * stream with FLOW_CONTROL_ERROR while the connection stays alive and
   * the reader never wedges
   */
  @Test
  public void testWindowUpdateOverflowStaysStreamScoped() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int s = client.sendRequest("GET", "/ok", true);
      var first = client.awaitResponse(s);
      Assertions.assertEquals(first.status(), 200);
      // two max increments push the stream send window over 2^31-1
      byte[] wu = new byte[4];
      wu[0] = 0x7F;
      wu[1] = (byte) 0xFF;
      wu[2] = (byte) 0xFF;
      wu[3] = (byte) 0xFF;
      client.writeRawFrame(0x8, 0, s, wu); // TYPE_WINDOW_UPDATE
      client.writeRawFrame(0x8, 0, s, wu);
      // the connection must still serve new streams: a reader thread
      // wedged in a flow-control park would stop serving them
      int ok = client.sendRequest("GET", "/ok", true);
      var okResp = client.awaitResponse(ok);
      Assertions.assertEquals(okResp.status(), 200, "connection must survive a window overflow");
      Assertions.assertFalse(okResp.goaway());
    }
  }

  /**
   * a client RST_STREAM must not leak the in-progress accounting: after
   * the reset, later responses must still be flushed promptly (a leaked
   * count disabled the connection-level final flush)
   */
  @Test
  public void testRstDoesNotLeakFlushAccounting() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      // open a stream, then cancel it before the handler finishes
      int s = client.sendRequest("GET", "/ok", true);
      byte[] rst = new byte[4];
      rst[3] = 0x8; // CANCEL
      client.writeRawFrame(0x3, 0, s, rst); // TYPE_RST_STREAM
      // the follow-up response must arrive WITHOUT waiting for a ping
      // flush: the 1s keepalive ping would rescue a leaked count inside
      // the default 15s await, making the leak invisible - bound it well
      // under the ping interval
      long t0 = System.nanoTime();
      int ok = client.sendRequest("GET", "/ok", true);
      var okResp = client.awaitResponse(ok);
      long ms = (System.nanoTime() - t0) / 1_000_000;
      Assertions.assertEquals(okResp.status(), 200);
      Assertions.assertFalse(okResp.goaway());
      Assertions.assertTrue(ms < 500, "response after an RST must flush promptly, took " + ms + "ms");
    }
  }

}
