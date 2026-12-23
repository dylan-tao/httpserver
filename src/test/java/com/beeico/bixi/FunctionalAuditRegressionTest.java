package com.beeico.bixi;

import com.beeico.bixi.api.BasicAuthenticator;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.HttpServer;
import com.beeico.bixi.api.RequestTarget;
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.extras.ProxyHandler;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;

/** regressions for the functional review fixes. */
public class FunctionalAuditRegressionTest {

  private HttpServer server;

  @BeforeMethod
  void setUp() {
    server = null;
  }

  @AfterMethod
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  public void requestTargetNormalisesDotSegmentsAfterDecoding() {
    Assert.assertEquals(RequestTarget.ofRaw("/public/%2e%2e/admin").path(), "/admin");
    Assert.assertEquals(RequestTarget.ofRaw("/a/./b/../c").path(), "/a/c");
    Assert.assertEquals(RequestTarget.ofRaw("/bad%zz").path(), "/bad%zz");
  }

  @Test
  public void h1DecodedDotSegmentsCannotBypassPrefixContext() throws Exception {
    server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/public", ex -> {
      ex.sendResponseHeaders(200, 6);
      ex.getResponseBody().write("PUBLIC".getBytes(StandardCharsets.US_ASCII));
      ex.close();
    });
    server.createContext("/admin", ex -> {
      ex.sendResponseHeaders(200, 5);
      ex.getResponseBody().write("ADMIN".getBytes(StandardCharsets.US_ASCII));
      ex.close();
    });
    server.start();
    String response = rawGet(server.getAddress().getPort(), "/public/%2e%2e/admin");
    Assert.assertTrue(response.contains("ADMIN"), response);
    Assert.assertFalse(response.contains("PUBLIC"), response);
  }

  @Test
  public void builderContextFailureDoesNotLeakListeningSocket() throws Exception {
    int port;
    try (ServerSocket probe = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
      port = probe.getLocalPort();
    }
    Assert.assertThrows(IllegalArgumentException.class,
        () -> ServerBuilder.http().port(port).context("not-absolute", ex -> ex.sendResponseHeaders(204, -1)).build());
    try (ServerSocket rebind = new ServerSocket(port, 0, InetAddress.getLoopbackAddress())) {
      Assert.assertEquals(rebind.getLocalPort(), port);
    }
  }

  @Test
  public void builderRejectsMiddlewareForUnknownContext() {
    Assert.assertThrows(IllegalArgumentException.class,
        () -> ServerBuilder.http().context("/known", ex -> ex.sendResponseHeaders(204, -1))
            .middleware("/unknown", com.beeico.bixi.api.Filter.afterHandler("noop", ex -> {})).build());
    Assert.assertThrows(IllegalArgumentException.class, () -> ServerBuilder.http().backlog(-1));
  }

  @Test
  public void responseHeadRejectsControlCharactersInHeaderValues() {
    byte[] statusLine = "HTTP/1.1 200 OK".getBytes(StandardCharsets.ISO_8859_1);
    Assert.assertThrows(IOException.class,
        () -> ResponseHeadCache.headSize(statusLine, com.beeico.bixi.api.HeaderMap.of("X-Test", "a\u0000b")));
    Assert.assertThrows(IOException.class,
        () -> ResponseHeadCache.headSize(statusLine, com.beeico.bixi.api.HeaderMap.of("X-Test", "a\u007fb")));
    Assert.assertThrows(IllegalArgumentException.class, () -> com.beeico.bixi.api.HeaderMap.of("X-Test", "a\r\nInjected: 1"));
  }

  @Test
  public void preRenderedResponseValidatesStatusAndBodylessStatuses() {
    Assert.assertThrows(IllegalArgumentException.class,
        () -> com.beeico.bixi.api.PreRenderedResponse.of(99, com.beeico.bixi.api.HeaderMap.of(), "x"));
    Assert.assertThrows(IllegalArgumentException.class,
        () -> com.beeico.bixi.api.PreRenderedResponse.of(204, com.beeico.bixi.api.HeaderMap.of(), "x"));
    Assert.assertThrows(IllegalArgumentException.class,
        () -> com.beeico.bixi.api.PreRenderedResponse.of(304, com.beeico.bixi.api.HeaderMap.of(), "x"));
    Assert.assertEquals(com.beeico.bixi.api.PreRenderedResponse.of(204, com.beeico.bixi.api.HeaderMap.of(), "").bodyLength(),
        0);
  }

  @Test
  public void h1FragmentInRequestTargetRejected() throws Exception {
    server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", ex -> ex.sendResponseHeaders(204, -1));
    server.start();
    String response =
        rawRequest(server.getAddress().getPort(), "GET /path#fragment HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
    Assert.assertTrue(response.startsWith("HTTP/1.1 400"), response);
  }

  @Test
  public void proxyRejectsMismatchedAbsoluteFormTarget() throws Exception {
    AtomicInteger backendHits = new AtomicInteger();
    HttpServer backend = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    backend.createContext("/", ex -> {
      backendHits.incrementAndGet();
      ex.sendResponseHeaders(200, 2);
      ex.getResponseBody().write("ok".getBytes(StandardCharsets.US_ASCII));
      ex.close();
    });
    backend.start();
    server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", new ProxyHandler(new ProxyHandler.HostPort("127.0.0.1", backend.getAddress().getPort(), "http")));
    server.start();
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(5000);
      OutputStream out = socket.getOutputStream();
      out.write(("GET http://169.254.169.254/latest HTTP/1.1\r\nHost: 169.254.169.254\r\n" + "Connection: close\r\n\r\n")
          .getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
      Assert.assertTrue(response.startsWith("HTTP/1.1 403"), response);
    } finally {
      backend.stop(0);
    }
    Assert.assertEquals(backendHits.get(), 0, "mismatched absolute target must not reach the configured upstream");
  }

  @Test
  public void basicAuthChallengeOnlyOnUnauthorizedResponse() throws Exception {
    server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var ctx = server.createContext("/secure", ex -> ex.sendResponseHeaders(204, -1));
    ctx.setAuthenticator(new BasicAuthenticator("realm") {

      @Override
      public boolean checkCredentials(String username, String password) {
        return "u".equals(username) && "p".equals(password);
      }

    });
    server.start();
    int port = server.getAddress().getPort();
    String unauth = rawRequest(port, "GET /secure HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
    Assert.assertTrue(unauth.startsWith("HTTP/1.1 401"), unauth);
    Assert.assertTrue(unauth.toLowerCase().contains("www-authenticate:"), unauth);
    String creds = Base64.getEncoder().encodeToString("u:p".getBytes(StandardCharsets.ISO_8859_1));
    String auth =
        rawRequest(port, "GET /secure HTTP/1.1\r\nHost: x\r\nAuthorization: Basic " + creds + "\r\nConnection: close\r\n\r\n");
    Assert.assertTrue(auth.startsWith("HTTP/1.1 204"), auth);
    Assert.assertFalse(auth.toLowerCase().contains("www-authenticate:"), auth);
  }

  private static String rawGet(int port, String path) throws IOException {
    return rawRequest(port, "GET " + path + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
  }

  private static String rawRequest(int port, String request) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(8000);
      socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      ByteArrayOutputStream buf = new ByteArrayOutputStream();
      byte[] b = new byte[4096];
      int n;
      try {
        while ((n = socket.getInputStream().read(b)) != -1) {
          buf.write(b, 0, n);
        }
      } catch (java.net.SocketException ignored) {
        // a close-delimited reply may end in RST
      }
      return buf.toString(StandardCharsets.ISO_8859_1);
    }
  }

}
