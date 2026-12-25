package com.beeico.bixi.http2;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;

/**
 * Browser-shaped h2 load: several concurrent connections, each with several
 * interleaved streams. every other h2 test uses a single connection; the
 * connection-scoped state (flow-control windows, the HPACK dynamic table,
 * frame interleaving) is exactly where cross-connection bugs hide. each
 * request carries a unique marker that the handler echoes, so any
 * cross-stream or cross-connection bleed shows up as a mismatched body.
 */
public class MultiConnectionH2Test {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/echo", exchange -> {
      // echo the request path as a marker: /echo/conn0-stream3 style
      String marker = exchange.getRequestPath();
      byte[] body = marker.getBytes(java.nio.charset.StandardCharsets.UTF_8);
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
  public void testMultiConnectionInterleavedStreams() throws Exception {
    int conns = 3;
    int streamsPerConn = 4;
    H2Client[] clients = new H2Client[conns];
    try {
      for (int c = 0; c < conns; c++) {
        clients[c] = new H2Client(server.getAddress().getPort());
      }
      // open all streams first: requests are in flight concurrently on
      // every connection before any response is read
      int[][] streamIds = new int[conns][streamsPerConn];
      for (int c = 0; c < conns; c++) {
        for (int s = 0; s < streamsPerConn; s++) {
          streamIds[c][s] = clients[c].sendRequest("GET", "/echo/conn" + c + "-stream" + s, true);
        }
      }
      // then collect: every response must carry its own marker
      for (int c = 0; c < conns; c++) {
        for (int s = 0; s < streamsPerConn; s++) {
          var response = clients[c].awaitResponse(streamIds[c][s]);
          Assertions.assertFalse(response.goaway(), "connection " + c + " must not see a GOAWAY");
          Assertions.assertNull(response.rstErrorCode(), "stream " + s + " on connection " + c + " must not be reset");
          Assertions.assertEquals(response.status(), 200, "stream " + s + " on connection " + c);
          String expected = "/echo/conn" + c + "-stream" + s;
          Assertions.assertEquals(new String(response.data(), java.nio.charset.StandardCharsets.UTF_8), expected,
              "response bleed on connection " + c + " stream " + s);
        }
      }
    } finally {
      for (H2Client c : clients) {
        if (c != null) {
          c.close();
        }
      }
    }
  }

}
