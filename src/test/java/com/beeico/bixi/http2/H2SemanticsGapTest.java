package com.beeico.bixi.http2;

import com.beeico.bixi.api.AttributeKey;
import com.beeico.bixi.api.HttpsConfigurator;
import com.beeico.bixi.api.AbstractHttpsServer;
import com.beeico.bixi.testutil.SimpleSSLContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

/**
 * the h2 semantic deltas that had ZERO test coverage (third review pass):
 * HEAD/304 body suppression, setAttribute(key, null) removal.
 * (the 101-over-h2 rejection is covered separately: any AbstractWebSocketHandler
 * over ALPN-h2 would hit it, and the h2c prior-knowledge tests send no 101)
 */
public class H2SemanticsGapTest {

  /** identity-compared, so it must be one shared static instance */
  private static final AttributeKey<String> KEY = new AttributeKey<>("k");

  private AbstractHttpsServer server;

  private SSLContext ctx;

  private final AtomicReference<Object> attrValue = new AtomicReference<>(new Object());

  @BeforeEach
  void setUp() throws IOException {
    ctx = new SimpleSSLContext().get();
    server = com.beeico.bixi.TestServers.createHttps(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(ctx));
    server.createContext("/head", ex -> {
      // a HEAD request: any body write is suppressed/discarded, and the
      // response header carries the Content-Length the GET would have had
      ex.sendResponseHeaders(200, 100);
      try (var os = ex.getResponseBody()) {
        os.write(new byte[100]);
      }
    });
    server.createContext("/notmod", ex -> ex.sendResponseHeaders(304, 50));
    server.createContext("/attr", ex -> {
      // remove-then-read must yield null, not NPE or stale value
      ex.setAttribute(KEY, "v");
      ex.setAttribute(KEY, null);
      attrValue.set(ex.getAttribute(KEY));
      ex.sendResponseHeaders(200, -1);
    });
    // handler-set Content-Length must not survive a response whose framing
    // the framework owns (no body / streaming)
    server.createContext("/cl-nobody", ex -> {
      ex.getResponseHeaders().set("Content-Length", "5");
      ex.sendResponseHeaders(200, -1);
    });
    server.createContext("/cl-stream", ex -> {
      ex.getResponseHeaders().set("Content-Length", "5");
      ex.sendResponseHeaders(200, 0);
      try (var os = ex.getResponseBody()) {
        os.write("hi".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      }
    });
    server.createPreRendered("/pre-empty",
        com.beeico.bixi.api.PreRenderedResponse.of(200, com.beeico.bixi.api.HeaderMap.of(), ""));
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  private HttpResponse<String> send(HttpClient client, String path, String method) throws Exception {
    return client.send(HttpRequest.newBuilder(new URI("https://127.0.0.1:" + server.getAddress().getPort() + path))
        .method(method, java.net.http.HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
  }

  @Test
  public void testHeadBodySuppressed() throws Exception {
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).sslContext(ctx)
        .connectTimeout(Duration.ofSeconds(10)).build()) {
      HttpResponse<String> r = send(client, "/head", "HEAD");
      Assertions.assertEquals(r.version(), HttpClient.Version.HTTP_2);
      Assertions.assertEquals(r.statusCode(), 200);
      Assertions.assertEquals(r.body(), "", "HEAD over h2 must suppress the body");
    }
  }

  @Test
  public void test304SuppressesBodyAndCL() throws Exception {
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).sslContext(ctx)
        .connectTimeout(Duration.ofSeconds(10)).build()) {
      HttpResponse<String> r = send(client, "/notmod", "GET");
      Assertions.assertEquals(r.statusCode(), 304);
      Assertions.assertEquals(r.body(), "", "304 must not carry a body");
      Assertions.assertFalse(r.headers().firstValue("content-length").isPresent(), "304 must not carry Content-Length");
    }
  }

  @Test
  public void testSetAttributeNullRemoves() throws Exception {
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).sslContext(ctx)
        .connectTimeout(Duration.ofSeconds(10)).build()) {
      HttpResponse<String> r = send(client, "/attr", "GET");
      Assertions.assertEquals(r.statusCode(), 200);
      Assertions.assertNull(attrValue.get(), "setAttribute(key, null) must remove");
    }
  }

  /**
   * h1 answers sendResponseHeaders(200, -1) with Content-Length: 0; h2 must
   * not let a handler-set Content-Length leak onto a bodyless response
   */
  @Test
  public void testNoBodyResponseOwnsContentLength() throws Exception {
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).sslContext(ctx)
        .connectTimeout(Duration.ofSeconds(10)).build()) {
      HttpResponse<String> r = send(client, "/cl-nobody", "GET");
      Assertions.assertEquals(r.statusCode(), 200);
      Assertions.assertEquals(r.body(), "");
      Assertions.assertEquals(r.headers().firstValue("content-length").orElse(null), "0",
          "h2 must override a handler-set Content-Length on a bodyless response");
    }
  }

  /** streaming (length 0) has no fixed length: a handler-set Content-Length must be dropped */
  @Test
  public void testStreamedResponseDropsContentLength() throws Exception {
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).sslContext(ctx)
        .connectTimeout(Duration.ofSeconds(10)).build()) {
      HttpResponse<String> r = send(client, "/cl-stream", "GET");
      Assertions.assertEquals(r.statusCode(), 200);
      Assertions.assertEquals(r.body(), "hi");
      Assertions.assertFalse(r.headers().firstValue("content-length").isPresent(),
          "streamed h2 response must not carry a Content-Length: " + r.headers().firstValue("content-length"));
    }
  }

  /** an empty pre-rendered response uses the -1 length path and must match h1's Content-Length: 0 */
  @Test
  public void testPreRenderedEmptyBodyOwnsContentLength() throws Exception {
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).sslContext(ctx)
        .connectTimeout(Duration.ofSeconds(10)).build()) {
      HttpResponse<String> r = send(client, "/pre-empty", "GET");
      Assertions.assertEquals(r.statusCode(), 200);
      Assertions.assertEquals(r.body(), "");
      Assertions.assertEquals(r.headers().firstValue("content-length").orElse(null), "0",
          "empty pre-rendered h2 response must carry Content-Length: 0");
    }
  }

}
