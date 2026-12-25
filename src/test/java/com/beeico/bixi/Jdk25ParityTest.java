package com.beeico.bixi;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.api.HttpsConfigurator;
import com.beeico.bixi.api.AbstractHttpsParameters;
import com.beeico.bixi.api.AbstractHttpsServer;
import com.beeico.bixi.testutil.SimpleSSLContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;

/**
 * End-to-end regressions for the JDK 25 parity hardening: request validation
 * (tchar header names, header block budget, "//" URIs), atomic response
 * header writes (a handler retry must not emit a second status line),
 * early-returning stop(), and legacy AbstractHttpsParameters configurators.
 */
public class Jdk25ParityTest {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  private int port() {
    return server.getAddress().getPort();
  }

  /**
   * send a raw request, return the full raw response bytes. tolerates a
   * write failure: an early server rejection may reset the connection
   * while the request is still being sent
   */
  private byte[] rawExchange(byte[] request) throws IOException {
    try (Socket s = new Socket("127.0.0.1", port())) {
      s.setSoTimeout(8000);
      try {
        s.getOutputStream().write(request);
        s.getOutputStream().flush();
      } catch (IOException e) {
        // fall through: read whatever the server sent before closing
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      try {
        while (true) {
          int n = s.getInputStream().read(buf);
          if (n < 0)
            break;
          out.write(buf, 0, n);
        }
      } catch (IOException e) {
        // partial response is still evidence
      }
      return out.toByteArray();
    }
  }

  private static String statusLine(byte[] r) {
    return r.length == 0 ? "<empty>" : new String(r).split("\r\n")[0];
  }

  @Test
  public void doubleSlashUriRejected() throws Exception {
    server.createContext("/", ex -> respond(ex, "ok"));
    server.start();
    byte[] r = rawExchange("GET //foo HTTP/1.1\r\nHost: b\r\nConnection: close\r\n\r\n".getBytes());
    Assertions.assertTrue(statusLine(r).startsWith("HTTP/1.1 400"), "expected 400, got: " + statusLine(r));
  }

  /**
   * only HTTP/1.0 and HTTP/1.1 are supported: anything else (the h2c PRI
   * line is handled earlier) is a 505
   */
  @Test
  public void unsupportedHttpVersionRejected() throws Exception {
    server.createContext("/", ex -> respond(ex, "ok"));
    server.start();
    byte[] r = rawExchange("GET / HTTP/9.9\r\nHost: b\r\nConnection: close\r\n\r\n".getBytes());
    Assertions.assertTrue(statusLine(r).startsWith("HTTP/1.1 505"), "expected 505, got: " + statusLine(r));
  }

  /**
   * leading empty lines are tolerated (RFC 9112 3) but bounded: an
   * unbounded skip lets a peer hold the connection with blank lines
   */
  @Test
  public void excessiveLeadingBlankLinesRejected() throws Exception {
    server.createContext("/", ex -> respond(ex, "ok"));
    server.start();
    byte[] r = rawExchange("\r\n\r\n\r\n\r\n\r\n\r\nGET / HTTP/1.1\r\nHost: b\r\nConnection: close\r\n\r\n".getBytes());
    Assertions.assertTrue(r.length == 0 || statusLine(r).startsWith("HTTP/1.1 400"), "expected 400, got: " + statusLine(r));
  }

  /**
   * a CONNECT target port out of the valid range is a clean 400, not an
   * IllegalArgumentException that kills the connection
   */
  @Test
  public void connectPortOutOfRangeRejected() throws Exception {
    server.createContext("/", new com.beeico.bixi.extras.ProxyHandler() {

      @Override
      protected boolean authorizeConnect(com.beeico.bixi.api.HttpExchange exchange) {
        return true; // the port validation is under test, not auth
      }

    });
    server.start();
    byte[] r = rawExchange("CONNECT example.com:-1 HTTP/1.1\r\nHost: x\r\n\r\n".getBytes());
    Assertions.assertTrue(statusLine(r).startsWith("HTTP/1.1 400"), "expected 400, got: " + statusLine(r));
  }

  @Test
  public void illegalHeaderNameRejected() throws Exception {
    server.createContext("/", ex -> respond(ex, "ok"));
    server.start();
    byte[] r = rawExchange("GET / HTTP/1.1\r\nHost: b\r\nFoo Bar: 1\r\nConnection: close\r\n\r\n".getBytes());
    Assertions.assertTrue(statusLine(r).startsWith("HTTP/1.1 400"), "expected 400, got: " + statusLine(r));
  }

  @Test
  public void headerBlockBudgetRejected() throws Exception {
    server.createContext("/", ex -> respond(ex, "ok"));
    server.start();
    byte[] big = new byte[1024];
    Arrays.fill(big, (byte) 'v');
    StringBuilder sb = new StringBuilder("GET / HTTP/1.1\r\nHost: b\r\n");
    for (int i = 0; i < 16; i++) { // 16 x 1KB = ~16KB > the default header block budget, each line under 8KB
      sb.append("X-Big-").append(i).append(':').append(new String(big)).append("\r\n");
    }
    sb.append("Connection: close\r\n\r\n");
    byte[] r = rawExchange(sb.toString().getBytes());
    Assertions.assertTrue(r.length == 0 || statusLine(r).startsWith("HTTP/1.1 431"),
        "expected rejection, got: " + statusLine(r));
  }

  @Test
  public void requestLineOverHeaderBudgetIs414() throws Exception {
    server.createContext("/", ex -> respond(ex, "ok"));
    server.start();
    // 9KB request line: over the 8KB line budget but below the parser's
    // 2x-line-budget buffer - the case that must classify as 414, not 431
    StringBuilder sb = new StringBuilder("GET /");
    sb.append("x".repeat(9000));
    sb.append(" HTTP/1.1\r\nHost: b\r\nConnection: close\r\n\r\n");
    byte[] r = rawExchange(sb.toString().getBytes());
    Assertions.assertTrue(statusLine(r).startsWith("HTTP/1.1 414"), "expected 414, got: " + statusLine(r));
  }

  @Test
  public void headerValueOverLineSizeIs431() throws Exception {
    server.createContext("/", ex -> respond(ex, "ok"));
    server.start();
    // a 9KB header VALUE is past request.maxLineSize (8kb): the same
    // "one header line too large" the name path answers, so the reply is 431
    // and not a demoted 400 (the README states 431 for either overflow)
    StringBuilder sb = new StringBuilder("GET / HTTP/1.1\r\nHost: b\r\nX-Big: ");
    sb.append("v".repeat(9 * 1024));
    sb.append("\r\nConnection: close\r\n\r\n");
    byte[] r = rawExchange(sb.toString().getBytes());
    Assertions.assertTrue(statusLine(r).startsWith("HTTP/1.1 431"), "expected 431, got: " + statusLine(r));
  }

  @Test
  public void alternatingUrisBeyondMemoSizeStayCorrect() throws Exception {
    for (int i = 0; i < 10; i++) {
      final int n = i;
      server.createContext("/u" + i, ex -> respond(ex, "ok" + n));
    }
    server.start();
    // 30 pipelined requests over 10 distinct targets: exercise all 8 URI
    // memo slots plus LRU eviction on one keep-alive connection
    StringBuilder sb = new StringBuilder();
    for (int round = 0; round < 3; round++) {
      for (int i = 0; i < 10; i++) {
        boolean last = round == 2 && i == 9;
        sb.append("GET /u").append(i).append(" HTTP/1.1\r\nHost: b\r\nConnection: ").append(last ? "close" : "keep-alive")
            .append("\r\n\r\n");
      }
    }
    byte[] r = rawExchange(sb.toString().getBytes());
    String text = new String(r);
    int responses = 0;
    int idx = 0;
    while ((idx = text.indexOf("HTTP/1.1 200", idx)) >= 0) {
      responses++;
      idx += "HTTP/1.1 200".length();
    }
    Assertions.assertEquals(responses, 30, "expected 30 pipelined 200 responses, got " + responses + " in: " + text);
    // a wrong URI memo hit would still return 200 but with the wrong
    // handler's body. verify the bodies appear in request order (ok0..ok9 x3).
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("ok(\\d+)").matcher(text);
    int body = 0;
    while (m.find()) {
      Assertions.assertEquals(Integer.parseInt(m.group(1)), body % 10,
          "response " + body + " carries the wrong handler's body: " + text);
      body++;
    }
    Assertions.assertEquals(body, 30, "expected 30 response bodies, got " + body + ": " + text);
  }

  @Test
  public void atomicResponseHeadersOnRetry() throws Exception {
    server.createContext("/badlist", ex -> {
      ex.getResponseHeaders().set("X-Foo", "clean");
      // the raw API rejects injection at mutation time; the clean value
      // must remain and sendResponseHeaders must emit exactly one head
      try {
        ex.getResponseHeaders().set("X-Foo", "v\r\ninjected");
        Assertions.fail("CRLF injection must be rejected");
      } catch (IllegalArgumentException expected) {
        // expected
      }
      ex.sendResponseHeaders(200, 3);
      try (var os = ex.getResponseBody()) {
        os.write("ok!".getBytes());
      }
    });
    server.start();
    byte[] r = rawExchange("GET /badlist HTTP/1.1\r\nHost: b\r\nConnection: close\r\n\r\n".getBytes());
    int statusLines = 0;
    for (String line : new String(r).split("\r\n")) {
      if (line.startsWith("HTTP/1.1 200"))
        statusLines++;
    }
    Assertions.assertEquals(statusLines, 1, "retry must not emit a second status line: " + new String(r));
  }

  @Test
  public void stopReturnsEarlyWhenIdle() {
    server.createContext("/", ex -> respond(ex, "ok"));
    server.start();
    long t0 = System.nanoTime();
    server.stop(3);
    long ms = (System.nanoTime() - t0) / 1_000_000;
    Assertions.assertTrue(ms < 2500, "stop(3) should return early when idle, took " + ms + "ms");
  }

  @Test
  public void sslConfiguratorApplied() throws Exception {
    SSLContext ctx = new SimpleSSLContext().get();
    AbstractHttpsServer https = com.beeico.bixi.TestServers.createHttps(new InetSocketAddress("127.0.0.1", 0), 0);
    try {
      https.setHttpsConfigurator(new HttpsConfigurator(ctx) {

        @Override
        public void configure(AbstractHttpsParameters params) {
          SSLParameters ssl = new SSLParameters();
          ssl.setCipherSuites(new String[] {"TLS_AES_256_GCM_SHA384"});
          params.setSSLParameters(ssl);
        }

      });
      https.createContext("/", ex -> respond(ex, "ok"));
      https.start();
      int port = https.getAddress().getPort();

      // a client restricted to a cipher the legacy config did NOT
      // enable must fail: the config was applied, not ignored
      Assertions.assertThrows(IOException.class, () -> handshake(ctx, port, "TLS_AES_128_GCM_SHA256"));
      // a client offering the legacy-configured cipher succeeds
      handshake(ctx, port, "TLS_AES_256_GCM_SHA384");
    } finally {
      https.stop(0);
    }
  }

  private static void handshake(SSLContext ctx, int port, String cipher) throws IOException {
    try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", port)) {
      s.setEnabledCipherSuites(new String[] {cipher});
      s.setSoTimeout(5000);
      s.startHandshake();
    }
  }

  static void respond(HttpExchange ex, String body) throws IOException {
    ex.sendResponseHeaders(200, body.getBytes().length);
    try (var os = ex.getResponseBody()) {
      os.write(body.getBytes());
    }
  }

}
