package com.beeico.bixi.http2;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Regression tests for the 2026-09-21 review batch
 * a trailer on an interleaved (older, still open) stream must not be rejected
 * by the out-of-order HEADERS guard, and a bare-LF HTTP/1.1 request line must
 * be rejected (CRLF-only, request-smuggling hardening).
 */
public class Review3Test {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/echo", Review3Test::echo);
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  /**
   * stream 1 POST (no END_STREAM) + interleaved new stream 3 + stream 1
   * trailer: both streams must complete, no GOAWAY
   */
  @Test
  public void testInterleavedStreamTrailer() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream1 = client.sendRequest("POST", "/echo", false);
      int stream3 = client.sendRequest("GET", "/echo", true);
      // trailer on the OLDER stream while stream 3 is the most recent one:
      // the out-of-order guard must not fire before the trailer check
      client.sendTrailer(stream1, "x-trailer", "value", true);

      var response3 = client.awaitResponse(stream3);
      Assertions.assertFalse(response3.goaway(), "interleaved trailer must not trigger GOAWAY");
      Assertions.assertEquals(response3.status(), 200, "stream 3 must complete");

      var response1 = client.awaitResponse(stream1);
      Assertions.assertFalse(response1.goaway());
      Assertions.assertNull(response1.rstErrorCode());
      Assertions.assertEquals(response1.status(), 200, "stream 1 must complete after its trailer");
    }
  }

  /** a bare-LF request line must be rejected (request-smuggling hardening) */
  @Test
  public void testBareLfRequestLineRejected() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(5000);
      // LF-only request: no CR anywhere. RFC 9112 2.2 lets a receiver
      // MAY accept bare LF, but accepting it is a message-boundary
      // differential against a strict front proxy - reject instead.
      socket.getOutputStream().write("GET /echo HTTP/1.1\nHost: h\n\n".getBytes());
      socket.getOutputStream().flush();
      String head = readHead(socket);
      Assertions.assertTrue(head.startsWith("HTTP/1.1 400"), "bare-LF request line must be rejected, got: " + head);
    }
  }

  private static void echo(HttpExchange exchange) throws IOException {
    byte[] body = exchange.getRequestBody().readAllBytes();
    if (body.length == 0) {
      exchange.sendResponseHeaders(200, -1);
    } else {
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        os.write(body);
      }
    }
  }

  private static String readHead(Socket socket) throws IOException {
    var in = socket.getInputStream();
    StringBuilder sb = new StringBuilder();
    int c;
    while ((c = in.read()) != -1) {
      sb.append((char) c);
      int n = sb.length();
      if (n >= 4 && sb.charAt(n - 4) == '\r' && sb.charAt(n - 3) == '\n' && sb.charAt(n - 2) == '\r'
          && sb.charAt(n - 1) == '\n') {
        break;
      }
    }
    return sb.toString();
  }

}
