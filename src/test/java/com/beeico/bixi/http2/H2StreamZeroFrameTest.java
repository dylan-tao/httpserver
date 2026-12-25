package com.beeico.bixi.http2;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;

/**
 * RFC 7540 compliance guards for stream-0 frames and connection-specific
 * request headers: frames that address a single stream must never carry
 * stream 0, a WINDOW_UPDATE must not interleave with an incomplete header
 * block even at the connection level, and the connection-specific headers
 * (keep-alive, proxy-connection, upgrade) are as prohibited as
 * "connection" itself. silently accepting any of them is the divergence -
 * a stream-0 DATA even debits the connection window on its way to the
 * closed-stream ignore branch.
 */
public class H2StreamZeroFrameTest {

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

  @Test
  public void testStreamZeroDataIsConnectionError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      client.writeRawFrame(H2Client.TYPE_DATA, 0, 0, new byte[] {'x'});
      var response = client.awaitResponse(1);
      Assertions.assertTrue(response.goaway(), "stream-0 DATA must be a connection error, not silently ignored");
      Assertions.assertEquals(client.goawayErrorCode, 0x1, "the GOAWAY must carry PROTOCOL_ERROR");
    }
  }

  /**
   * RFC 9113 8.3.1: a malformed REQUEST is a stream error. one stream carrying
   * a connection-specific field must not GOAWAY the connection
   */
  @Test
  public void testConnectionSpecificHeaderIsStreamError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      // "connection" itself is prohibited; the sibling
      // connection-specific headers must be too
      int stream = client.sendRequest("GET", "/echo", true, "upgrade", "websocket");
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(), "an h2 request carrying 'Upgrade' must stay stream-scoped");
      Assertions.assertEquals(response.rstErrorCode(), Integer.valueOf(H2Client.PROTOCOL_ERROR));
    }
  }

  @Test
  public void testStreamZeroWindowUpdateDuringHeaderBlockIsConnectionError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      // an incomplete header block: HEADERS without END_HEADERS
      byte[] block = H2Client.encodeHeaders(":method", "GET", ":scheme", "http", ":path", "/echo", ":authority", "127.0.0.1");
      client.writeRawFrame(H2Client.TYPE_HEADERS, 0, 1, block);
      // a connection-level WINDOW_UPDATE during the open block: RFC 7540
      // 6.2 allows only CONTINUATION - accepting and crediting the update
      // here is the framing violation
      client.writeWindowUpdate(0, 1000);
      // complete the block: the request must not be served normally
      client.writeRawFrame(H2Client.TYPE_CONTINUATION, H2Client.FLAG_END_HEADERS, 1, new byte[0]);

      var response = client.awaitResponse(1);
      Assertions.assertTrue(response.goaway(), "a stream-0 WINDOW_UPDATE during a header block must be a connection error");
      Assertions.assertEquals(client.goawayErrorCode, 0x1, "the GOAWAY must carry PROTOCOL_ERROR");
    }
  }

}
