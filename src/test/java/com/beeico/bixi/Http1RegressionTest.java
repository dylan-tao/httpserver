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
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

/**
 * HTTP/1.1 regressions: the exception path must not
 * skip the request-body EOF guard (request smuggling), and a fixed-length
 * response to an upgrade request must not NPE.
 */
public class Http1RegressionTest {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  /**
   * a handler that responds and then throws must not let the connection be
   * reused when the request body was not fully consumed: leftover body
   * bytes would be parsed as the next request (desync/smuggling)
   */
  @Test
  public void testExceptionPathNoSmuggling() throws Exception {
    server.createContext("/post", exchange -> {
      exchange.sendResponseHeaders(204, -1); // noContentToSend -> close() drains only 64KB
      throw new RuntimeException("boom after 204");
    });
    server.createContext("/target", exchange -> {
      byte[] b = "SMUGGLED".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, b.length);
      try (var os = exchange.getResponseBody()) {
        os.write(b);
      }
    });
    server.start();
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      // 100KB body: 64KB of junk (the drain limit), then a smuggled
      // pipelined request, then padding
      byte[] smuggled = "GET /target HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
      byte[] body = new byte[100000];
      System.arraycopy(smuggled, 0, body, 65536, smuggled.length);
      ByteArrayOutputStream request = new ByteArrayOutputStream();
      request.write("POST /post HTTP/1.1\r\nHost: x\r\nContent-Length: 100000\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      request.write(body);
      socket.getOutputStream().write(request.toByteArray());
      socket.getOutputStream().flush();

      ByteArrayOutputStream buf = new ByteArrayOutputStream();
      byte[] b = new byte[4096];
      int n;
      try {
        while ((n = socket.getInputStream().read(b)) != -1) {
          buf.write(b, 0, n);
        }
      } catch (SocketTimeoutException | SocketException ignored) {
        // the fixed server closes the connection (possibly with a TCP
        // reset due to the unread body): that is the correct outcome
      }
      String response = buf.toString(StandardCharsets.ISO_8859_1);
      Assertions.assertTrue(response.startsWith("HTTP/1.1 204"), "first response must arrive: " + response);
      Assertions.assertFalse(response.contains("SMUGGLED"), "a pipelined request inside the unread body must not be served");
    }
  }

  /**
   * a fixed-length response to a request carrying Connection: Upgrade must
   * be delivered completely (the request body is the raw stream, so there
   * is nothing to drain - dereferencing it NPEd and tore the exchange down
   * mid-close)
   */
  @Test
  public void testUpgradeRequestResponseComplete() throws Exception {
    server.createContext("/plain", exchange -> {
      exchange.sendResponseHeaders(200, 5);
      try (var os = exchange.getResponseBody()) {
        os.write("hello".getBytes(StandardCharsets.UTF_8));
      }
    });
    server.start();
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(5000);
      socket.getOutputStream().write("GET /plain HTTP/1.1\r\nHost: x\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n"
          .getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      String head = readHead(socket.getInputStream());
      Assertions.assertTrue(head.startsWith("HTTP/1.1 200"), head);
      Assertions.assertEquals(readFully(socket.getInputStream(), 5), "hello", "the full response body must be delivered");
      // the connection legitimately closes afterwards: the raw request
      // stream cannot be tracked for keep-alive reuse
    }
  }

  /**
   * InputStream.skip on the request body must go through the HTTP framing
   * (Content-Length state): the inherited FilterInputStream.skip bypassed
   * it, so the framework's drain then consumed pipelined request bytes as
   * body and desynced the connection
   */
  @Test
  public void testSkipKeepsFraming() throws Exception {
    server.createContext("/skip", exchange -> {
      exchange.getRequestBody().skip(5);
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
    });
    server.createContext("/after", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
    });
    server.start();
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      // POST with a 10-byte body, immediately followed by a pipelined GET
      socket.getOutputStream()
          .write("POST /skip HTTP/1.1\r\nHost: x\r\nContent-Length: 10\r\n\r\n0123456789GET /after HTTP/1.1\r\nHost: x\r\n\r\n"
              .getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();

      String head1 = readHead(socket.getInputStream());
      Assertions.assertTrue(head1.startsWith("HTTP/1.1 200"), head1);
      Assertions.assertEquals(readFully(socket.getInputStream(), 2), "ok");

      // the pipelined GET must be served as a REQUEST, not drained as body
      String head2 = readHead(socket.getInputStream());
      Assertions.assertTrue(head2.startsWith("HTTP/1.1 200"), "pipelined request after skip() must be served, got: " + head2);
      Assertions.assertEquals(readFully(socket.getInputStream(), 2), "ok");
    }
  }

  private static String readHead(InputStream in) throws IOException {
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

  private static String readFully(InputStream in, int length) throws IOException {
    byte[] buffer = new byte[length];
    int off = 0;
    while (off < length) {
      int n = in.read(buffer, off, length - off);
      if (n == -1) {
        throw new IOException("EOF after " + off + " of " + length + " bytes");
      }
      off += n;
    }
    return new String(buffer, StandardCharsets.UTF_8);
  }

  /**
   * an all-spaces first line must not crash the exchange: the request-line
   * skip-empty-lines loop breaks on raw non-emptiness, and trimmed() on an
   * all-spaces builder computed a negative length (StringIndexOutOfBounds
   * instead of a clean close)
   */
  @Test
  public void testAllSpacesRequestLine() throws Exception {
    server.start();
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      socket.getOutputStream().write("   \r\n".getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      // the line trims to an empty request line: the server closes the
      // connection cleanly (EOF, no response, no unhandled exception)
      int n = socket.getInputStream().read();
      Assertions.assertEquals(n, -1, "connection must close cleanly on an all-spaces request line");
    }
  }

  /** RFC 9110 5.6.2: method is a token; a request line carrying whitespace inside it is malformed */
  @Test
  public void testInvalidMethodTokenRejected() throws Exception {
    server.createContext("/", exchange -> exchange.sendResponseHeaders(200, -1));
    server.start();
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      socket.getOutputStream()
          .write("GE\tT / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      String head = readHead(socket.getInputStream());
      Assertions.assertTrue(head.startsWith("HTTP/1.1 400"), "control char in method must be rejected, got: " + head);
    }
  }

  /** a double space leaves an empty request-target; that is not a valid request-line */
  @Test
  public void testEmptyRequestTargetRejected() throws Exception {
    server.createContext("/", exchange -> exchange.sendResponseHeaders(200, -1));
    server.start();
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      socket.getOutputStream()
          .write("GET  / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      String head = readHead(socket.getInputStream());
      Assertions.assertTrue(head.startsWith("HTTP/1.1 400"), "empty request-target must be rejected, got: " + head);
    }
  }

  /** RFC 9110 5.5 field-value excludes NUL and C0 controls other than HTAB */
  @Test
  public void testControlCharacterInHeaderValueRejected() throws Exception {
    server.createContext("/", exchange -> exchange.sendResponseHeaders(200, -1));
    server.start();
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(8000);
      socket.getOutputStream().write(
          "GET / HTTP/1.1\r\nHost: x\r\nX-Bad: a\u0001b\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      String head = readHead(socket.getInputStream());
      Assertions.assertTrue(head.startsWith("HTTP/1.1 400"), "control char in header value must be rejected, got: " + head);
    }
  }

  /**
   * a handler that writes fewer bytes than the declared Content-Length and
   * swallows the close exception must still force the connection closed: a
   * keep-alive reuse would splice the next response into the unfinished body
   */
  @Test
  public void testTruncatedFixedLengthResponseClosesConnection() throws Exception {
    server.createContext("/trunc", exchange -> {
      exchange.sendResponseHeaders(200, 10);
      var os = exchange.getResponseBody();
      try {
        os.write("1234".getBytes(StandardCharsets.UTF_8));
        os.close();
      } catch (IOException ignored) {
        // a handler may swallow the insufficient-bytes exception
      }
    });
    server.createContext("/ok", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("OK".getBytes(StandardCharsets.UTF_8));
      }
    });
    server.start();
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(3000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();
      out.write("GET /trunc HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      String head = readHead(in);
      Assertions.assertTrue(head.startsWith("HTTP/1.1 200"), head);
      Assertions.assertEquals(readFully(in, 4), "1234");
      // the connection must close rather than serving the next request
      out.write("GET /ok HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      ByteArrayOutputStream rest = new ByteArrayOutputStream();
      byte[] buf = new byte[256];
      int n;
      try {
        while ((n = in.read(buf)) != -1) {
          rest.write(buf, 0, n);
        }
      } catch (SocketTimeoutException | SocketException ignored) {
        // closed with RST is acceptable; a served second response is not
      }
      Assertions.assertFalse(rest.toString(StandardCharsets.ISO_8859_1).contains("HTTP/1.1 200 OK"),
          "connection must not be reused after a truncated response: " + rest);
    }
  }

}
