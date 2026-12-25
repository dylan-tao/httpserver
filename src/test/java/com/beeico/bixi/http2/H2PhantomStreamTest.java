package com.beeico.bixi.http2;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * regression guards for the phantom-stream dispatch: a
 * stream-level WINDOW_UPDATE or DATA frame carrying a stream id the
 * connection never opened must not fall into the common new-stream path,
 * which unconditionally HPACK-decodes the (empty) header-block assembly
 * and fails the ":path" validation with a connection-killing GOAWAY.
 * <p>
 * lock-in cases: a WU/DATA on an IDLE stream id is a connection error of
 * type PROTOCOL_ERROR (RFC 7540 5.1) - the outcome is right, only the
 * code path is accidental; and frames for a GOAWAY-refused stream are
 * re-refused, keeping the connection alive.
 * <p>
 * a refused stream's IN-FLIGHT DATA/WU must stay refused: the
 * max-concurrent refusal branch advances lastSeenStreamId, because
 * otherwise - once the registry dips back below the limit - those frames
 * fall through both refusal checks into the phantom path and GOAWAY every
 * concurrent stream.
 */
public class H2PhantomStreamTest {

  private static final int REFUSED_STREAM = 0x7;

  private static final int PROTOCOL_ERROR = 0x1;

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/echo", exchange -> {
      byte[] body = exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        os.write(body);
      }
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
   * lock-in: a stream-level WINDOW_UPDATE on an idle (never-opened) stream
   * id is a connection error of type PROTOCOL_ERROR (RFC 7540 5.1). today
   * it arrives via the phantom decode ("missing required header field
   * :path"), after the frame-type guard it arrives via a dedicated check -
   * both must GOAWAY the connection
   */
  @Test
  public void testWindowUpdateOnIdleStreamIsConnectionError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      client.writeWindowUpdate(1, 1000);
      var response = client.awaitResponse(1);
      Assertions.assertTrue(response.goaway(), "WU on an idle stream must be a connection error");
      Assertions.assertEquals(client.goawayErrorCode, PROTOCOL_ERROR, "the GOAWAY must carry PROTOCOL_ERROR");
    }
  }

  /** lock-in: the same rule for a bare DATA frame on an idle stream id */
  @Test
  public void testDataOnIdleStreamIsConnectionError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      client.writeRawFrame(H2Client.TYPE_DATA, 0, 101, new byte[] {'x'});
      var response = client.awaitResponse(101);
      Assertions.assertTrue(response.goaway(), "DATA on an idle stream must be a connection error");
      Assertions.assertEquals(client.goawayErrorCode, PROTOCOL_ERROR, "the GOAWAY must carry PROTOCOL_ERROR");
    }
  }

  /**
   * lock-in: an in-flight WINDOW_UPDATE for a GOAWAY-refused stream is
   * re-refused (the id stays beyond the boundary), and the connection
   * keeps serving its in-flight streams
   */
  @Test
  public void testWindowUpdateOnGoawayRefusedStreamKeepsConnection() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      // stream 1 in flight: the handler is parked reading its body
      client.sendRequest("POST", "/echo", false);

      // the peer's GOAWAY(NO_ERROR): no new streams beyond 100
      client.writeRawFrame(H2Client.TYPE_GOAWAY, 0, 0, new byte[] {0, 0, 0, 100, 0, 0, 0, 0});

      client.sendRequest(101, "GET", "/echo", true);
      var refused = client.awaitResponse(101);
      Assertions.assertEquals(refused.rstErrorCode(), Integer.valueOf(REFUSED_STREAM), "stream 101 must be refused");

      // a WINDOW_UPDATE the client may legally still have in flight for
      // the refused stream (sent before the RST was seen)
      client.writeWindowUpdate(101, 1000);

      // the connection survives: the in-flight stream completes
      client.sendData(1, "done".getBytes(StandardCharsets.UTF_8), true);
      var response = client.awaitResponse(1);
      Assertions.assertFalse(response.goaway(), "in-flight WU on a refused stream must not GOAWAY the connection");
      Assertions.assertEquals(response.status(), 200, "the in-flight stream must complete");
      Assertions.assertEquals(new String(response.data(), StandardCharsets.UTF_8), "done");
    }
  }

  /** lock-in: the same scenario with an in-flight DATA frame */
  @Test
  public void testDataOnGoawayRefusedStreamKeepsConnection() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      client.sendRequest("POST", "/echo", false);
      client.writeRawFrame(H2Client.TYPE_GOAWAY, 0, 0, new byte[] {0, 0, 0, 100, 0, 0, 0, 0});

      client.sendRequest(101, "GET", "/echo", true);
      var refused = client.awaitResponse(101);
      Assertions.assertEquals(refused.rstErrorCode(), Integer.valueOf(REFUSED_STREAM), "stream 101 must be refused");

      client.writeRawFrame(H2Client.TYPE_DATA, 0, 101, new byte[] {'x'});

      client.sendData(1, "done".getBytes(StandardCharsets.UTF_8), true);
      var response = client.awaitResponse(1);
      Assertions.assertFalse(response.goaway(), "in-flight DATA on a refused stream must not GOAWAY the connection");
      Assertions.assertEquals(response.status(), 200, "the in-flight stream must complete");
      Assertions.assertEquals(new String(response.data(), StandardCharsets.UTF_8), "done");
    }
  }

  /**
   * the max-concurrent refusal advances lastSeenStreamId, so once the
   * registry dips back below the limit the refused stream's in-flight DATA
   * routes into the existing closed-stream ignore branch: falling through
   * both refusal checks into the phantom path would kill every concurrent
   * stream
   */
  @Test
  public void testDataOnConcurrentRefusedStreamKeepsConnection() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      // fill SETTINGS_MAX_CONCURRENT_STREAMS (default 128) with parked POSTs
      for (int i = 0; i < 128; i++) {
        client.sendRequest("POST", "/echo", false);
      }
      int refused = client.sendRequest("POST", "/echo", false); // stream id 257
      var refusal = client.awaitResponse(refused);
      Assertions.assertEquals(refusal.rstErrorCode(), Integer.valueOf(REFUSED_STREAM), "the 129th stream must be refused");

      // free one slot: the RST is processed synchronously by the reader,
      // so the registry has already dipped before the next frame arrives
      client.sendRstStream(3, H2Client.CANCEL);

      // in-flight DATA for the refused stream, with the registry below the
      // limit: must be ignored as a closed-stream frame, not phantom-created
      client.writeRawFrame(H2Client.TYPE_DATA, 0, refused, new byte[] {'x'});

      // the connection survives: all accepted streams complete (their
      // responses batch-flush at the last close)
      for (int i = 0; i < 128; i++) {
        int id = 2 * i + 1;
        if (id != 3) { // cancelled above
          client.sendData(id, "done".getBytes(StandardCharsets.UTF_8), true);
        }
      }
      var first = client.awaitResponse(1, 15_000);
      Assertions.assertFalse(first.goaway(), "in-flight DATA on a refused stream must not GOAWAY the connection");
      Assertions.assertEquals(first.status(), 200, "the connection must keep serving accepted streams");
      var last = client.awaitResponse(255, 15_000);
      Assertions.assertEquals(last.status(), 200, "the last accepted stream must complete too");
    }
  }

  /** the same phantom-path guard for an in-flight WINDOW_UPDATE */
  @Test
  public void testWindowUpdateOnConcurrentRefusedStreamKeepsConnection() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      for (int i = 0; i < 128; i++) {
        client.sendRequest("POST", "/echo", false);
      }
      int refused = client.sendRequest("POST", "/echo", false); // stream id 257
      var refusal = client.awaitResponse(refused);
      Assertions.assertEquals(refusal.rstErrorCode(), Integer.valueOf(REFUSED_STREAM), "the 129th stream must be refused");

      client.sendRstStream(3, H2Client.CANCEL);
      client.writeWindowUpdate(refused, 1000);

      for (int i = 0; i < 128; i++) {
        int id = 2 * i + 1;
        if (id != 3) { // cancelled above
          client.sendData(id, "done".getBytes(StandardCharsets.UTF_8), true);
        }
      }
      var first = client.awaitResponse(1, 15_000);
      Assertions.assertFalse(first.goaway(), "in-flight WU on a refused stream must not GOAWAY the connection");
      Assertions.assertEquals(first.status(), 200, "the connection must keep serving accepted streams");
      var last = client.awaitResponse(255, 15_000);
      Assertions.assertEquals(last.status(), 200, "the last accepted stream must complete too");
    }
  }

}
