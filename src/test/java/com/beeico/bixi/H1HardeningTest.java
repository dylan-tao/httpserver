package com.beeico.bixi;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * h1 P0 protocol-correctness regressions: HEAD rejects must not carry a
 * body, the streamed() declaration must produce chunked framing, handler-set
 * framing headers must not conflict with framework framing, and a multi-valued
 * Expect header must trigger the interim 100.
 */
public class H1HardeningTest {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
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

  private static String sendAndReadAll(Socket socket, String request) throws IOException {
    socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
    socket.getOutputStream().flush();
    return readAll(socket);
  }

  private static String readAll(Socket socket) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    InputStream in = socket.getInputStream();
    byte[] b = new byte[4096];
    int n;
    try {
      while ((n = in.read(b)) != -1) {
        buf.write(b, 0, n);
      }
    } catch (java.net.SocketTimeoutException ignored) {
      // the caller reads until close; a timeout means everything was taken
    }
    return buf.toString(StandardCharsets.ISO_8859_1);
  }

  /**
   * CONNECT targets must use authority-form (host:port) on h1, matching h2's
   * protocol validation; malformed forms are rejected at the parser boundary
   * instead of relying on the CONNECT handler's own port check.
   */
  @Test
  public void testConnectTargetFormIsStrict() throws Exception {
    server.createContext("/", exchange -> exchange.sendResponseHeaders(405, -1));
    for (String bad : new String[] {"/foo", "*", "example.com", "example.com:abc", "http://example.com:80/"}) {
      try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
        socket.setSoTimeout(8000);
        String response = sendAndReadAll(socket, "CONNECT " + bad + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
        Assertions.assertTrue(response.startsWith("HTTP/1.1 400"),
            "CONNECT " + bad + " must be a malformed-target 400, got: " + response.split("\r\n")[0]);
      }
    }
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String response = sendAndReadAll(socket, "CONNECT example.com:443 HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
      Assertions.assertTrue(response.startsWith("HTTP/1.1 405"),
          "a valid authority-form CONNECT must reach the handler, got: " + response.split("\r\n")[0]);
    }
  }

  /** HEAD response headers must describe the body a GET would have returned */
  @Test
  public void testHeadResponseCarriesGetContentLength() throws Exception {
    server.createContext("/head-cl", exchange -> {
      byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        if (!"HEAD".equals(exchange.getRequestMethod())) {
          os.write(body);
        }
      }
    });
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String getResponse = sendAndReadAll(socket, "GET /head-cl HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
      Assertions.assertTrue(getResponse.toLowerCase().contains("content-length: 5"), getResponse);
    }
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String headResponse = sendAndReadAll(socket, "HEAD /head-cl HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
      Assertions.assertTrue(headResponse.startsWith("HTTP/1.1 200"), headResponse);
      Assertions.assertTrue(headResponse.toLowerCase().contains("content-length: 5"),
          "HEAD must carry the GET Content-length: " + headResponse);
      Assertions.assertEquals(headResponse.substring(headResponse.indexOf("\r\n\r\n") + 4), "", "HEAD body must be empty");
    }
  }

  /** HEAD on a rejected path: truthful Content-length, zero body bytes (RFC 9110 9.3.2) */
  @Test
  public void testHeadRejectHasNoBody() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String response = sendAndReadAll(socket, "HEAD /nope HTTP/1.1\r\nHost: x\r\n\r\n");
      Assertions.assertTrue(response.startsWith("HTTP/1.1 404"), response);
      Assertions.assertTrue(response.contains("Content-length:"), response);
      int headEnd = response.indexOf("\r\n\r\n");
      Assertions.assertEquals(response.substring(headEnd + 4), "", "a HEAD reject must not carry a body");
    }
  }

  /** streamed() commits chunked framing, not a silent Content-length: 0 */
  @Test
  public void testStreamedCommitsChunked() throws Exception {
    server.createContext("/streamed", exchange -> {
      var body = exchange.responseBody();
      body.status(200).streamed();
      body.asOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
      body.close();
    });
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String response = sendAndReadAll(socket, "GET /streamed HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
      Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), response);
      Assertions.assertTrue(response.contains("Transfer-encoding: chunked"), response);
      Assertions.assertFalse(response.contains("Content-length:"), response);
      Assertions.assertTrue(response.contains("hello"), response);
    }
  }

  /** a handler-set Transfer-encoding must not survive a framework-owned Content-length */
  @Test
  public void testHandlerTransferEncodingStrippedFromFixedLength() throws Exception {
    server.createContext("/clte", exchange -> {
      exchange.getResponseHeaders().set("Transfer-encoding", "chunked");
      exchange.sendResponseHeaders(200, 5);
      try (var os = exchange.getResponseBody()) {
        os.write("hello".getBytes(StandardCharsets.UTF_8));
      }
    });
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String response = sendAndReadAll(socket, "GET /clte HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
      Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), response);
      Assertions.assertTrue(response.contains("Content-length: 5"), response);
      Assertions.assertFalse(response.contains("Transfer-encoding"), "CL/TE conflict must be resolved: " + response);
    }
  }

  /** 204/205 own their framing: handler-set Content-length/Transfer-encoding must be stripped */
  @Test
  public void testBodylessStatusesStripHandlerFraming() throws Exception {
    server.createContext("/no-content", exchange -> {
      exchange.getResponseHeaders().set("Content-length", "99");
      exchange.getResponseHeaders().set("Transfer-encoding", "chunked");
      exchange.sendResponseHeaders(204, -1);
    });
    server.createContext("/reset-content", exchange -> {
      exchange.getResponseHeaders().set("Content-length", "99");
      exchange.getResponseHeaders().set("Transfer-encoding", "chunked");
      exchange.sendResponseHeaders(205, -1);
    });
    for (int code : new int[] {204, 205}) {
      String path = code == 204 ? "/no-content" : "/reset-content";
      try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
        socket.setSoTimeout(8000);
        String response = sendAndReadAll(socket, "GET " + path + " HTTP/1.1\r\nHost: x\r\n\r\n");
        Assertions.assertTrue(response.startsWith("HTTP/1.1 " + code), response);
        Assertions.assertFalse(response.contains("Content-length:"), code + " must not carry CL: " + response);
        Assertions.assertFalse(response.contains("Transfer-encoding"), code + " must not carry TE: " + response);
        int headEnd = response.indexOf("\r\n\r\n");
        Assertions.assertEquals(response.substring(headEnd + 4), "", code + " must not carry a body");
      }
    }
  }

  /**
   * RFC 9110 10.1.1: the 100-continue expectation may appear in any value
   * of a multi-valued Expect header - scanning only the FIRST value misses
   * the expectation
   */
  @Test
  public void testExpectSecondValueTriggersInterim100() throws Exception {
    server.createContext("/expect", exchange -> {
      byte[] body = exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        os.write(body);
      }
    });
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      socket.getOutputStream().write("POST /expect HTTP/1.1\r\nHost: x\r\nContent-length: 5\r\nExpect: 100-bogus\r\n"
          .getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().write("Expect: 100-continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      // the interim 100 must arrive before the body is sent
      ByteArrayOutputStream interim = new ByteArrayOutputStream();
      InputStream in = socket.getInputStream();
      byte[] b = new byte[1024];
      while (!interim.toString(StandardCharsets.ISO_8859_1).contains("100 Continue")) {
        int n = in.read(b);
        Assertions.assertTrue(n > 0, "server must send the interim 100 before the body is sent");
        interim.write(b, 0, n);
      }
      socket.getOutputStream().write("hello".getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      String response = readAll(socket);
      Assertions.assertTrue(response.contains("HTTP/1.1 200"), response);
    }
  }

  /**
   * RFC 9112 4.1: chunk-size is 1*HEXDIG. A bare CRLF where the first
   * chunk header belongs parses as a zero size in a lenient reader, which
   * ends the body there and reinterprets the real payload as the next
   * pipelined message - the boundary differential must die at the line
   */
  @Test
  public void testEmptyChunkSizeLineIsNotTheTerminator() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String response = sendAndReadAll(socket,
          "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-encoding: chunked\r\n\r\n\r\n5\r\nhello\r\n0\r\n\r\n");
      Assertions.assertFalse(response.startsWith("HTTP/1.1 200"),
          "an empty chunk-size line must fail the request, got: " + response);
    }
  }

  /**
   * RFC 9112 3.3.3: duplicated Content-Length is tolerated when every value
   * is the same and MUST be rejected when they differ. The same-value case
   * is unambiguous framing - refusing it punishes honest senders for no
   * smuggling gain; the differing pair stays a 400
   */
  @Test
  public void testDuplicatedContentLengthAgreementRule() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String response =
          sendAndReadAll(socket, "POST /echo HTTP/1.1\r\nHost: x\r\nContent-length: 2\r\nContent-length: 2\r\n\r\nhi");
      Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), "identical duplicates must be served, got: " + response);
      Assertions.assertTrue(response.endsWith("hi"), response);
    }
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String response =
          sendAndReadAll(socket, "POST /echo HTTP/1.1\r\nHost: x\r\nContent-length: 2\r\nContent-length: 3\r\n\r\nhi");
      Assertions.assertTrue(response.startsWith("HTTP/1.1 400"), "conflicting duplicates must answer 400, got: " + response);
    }
  }

  /**
   * RFC 9112 6.3: chunked is an HTTP/1.1 transfer coding, so a 1.0 message
   * carrying it has no defined framing. serving it would let this server and a
   * front entity read two different messages out of the same bytes
   */
  @Test
  public void testTransferEncodingOnHttp10Rejected() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String response = sendAndReadAll(socket, "POST /echo HTTP/1.0\r\nHost: x\r\nTransfer-encoding: chunked\r\n\r\n0\r\n\r\n");
      Assertions.assertTrue(response.startsWith("HTTP/1.1 400"), response);
    }
    // a 1.0 request that declares its length IS legitimately body-framed
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      String response = sendAndReadAll(socket, "POST /echo HTTP/1.0\r\nHost: x\r\nContent-length: 2\r\n\r\nhi");
      Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), response);
      Assertions.assertTrue(response.endsWith("hi"), response);
    }
  }

  /**
   * "Connection: close" is the peer's promise about the NEXT request, not about
   * the body of THIS one. a handler that answers without reading a declared
   * body leaves those bytes queued (here: more than the request stream's
   * bounded drain consumes), and unconditionally skipping the drain makes
   * the close send RST instead of FIN - which purges the response the
   * client is still entitled to read (RFC 9112 9.6)
   */
  @Test
  public void testResponseSurvivesUnreadBodyOnCloseMode() throws Exception {
    server.createContext("/ignore-body", exchange -> {
      exchange.sendResponseHeaders(200, 3);
      try (var os = exchange.getResponseBody()) {
        os.write("bye".getBytes(StandardCharsets.ISO_8859_1));
      }
    });
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      byte[] body = new byte[96 * 1024];
      java.util.Arrays.fill(body, (byte) 'x');
      String headers =
          "POST /ignore-body HTTP/1.1\r\nHost: x\r\nConnection: close\r\nContent-length: " + body.length + "\r\n\r\n";
      byte[] head = headers.getBytes(StandardCharsets.ISO_8859_1);
      byte[] frame = new byte[head.length + body.length];
      System.arraycopy(head, 0, frame, 0, head.length);
      System.arraycopy(body, 0, frame, head.length, body.length);
      socket.getOutputStream().write(frame);
      socket.getOutputStream().flush();
      String response;
      try {
        response = readAll(socket);
      } catch (java.net.SocketException e) {
        Assertions.fail("closing over the unread request body sent an RST instead of a FIN: " + e, e);
        return;
      }
      Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), response);
      Assertions.assertTrue(response.endsWith("bye"), response);
    }
  }

  /**
   * same rule on the reject path, where there is no tx and therefore no
   * request-stream drain at all: a malformed body-framing rejection arrives
   * while the declared body is still in flight, so the close must still drain
   * it or the client never reads its 400
   */
  @Test
  public void testRejectSurvivesPendingBody() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      byte[] body = new byte[96 * 1024];
      java.util.Arrays.fill(body, (byte) 'y');
      String headers = "POST /echo HTTP/1.1\r\nHost: x\r\nContent-length: 2\r\nContent-length: 3\r\n\r\n";
      byte[] head = headers.getBytes(StandardCharsets.ISO_8859_1);
      byte[] frame = new byte[head.length + body.length];
      System.arraycopy(head, 0, frame, 0, head.length);
      System.arraycopy(body, 0, frame, head.length, body.length);
      socket.getOutputStream().write(frame);
      socket.getOutputStream().flush();
      String response;
      try {
        response = readAll(socket);
      } catch (java.net.SocketException e) {
        Assertions.fail("closing over the rejected request body sent an RST instead of a FIN: " + e, e);
        return;
      }
      Assertions.assertTrue(response.startsWith("HTTP/1.1 400"), response);
    }
  }

}
