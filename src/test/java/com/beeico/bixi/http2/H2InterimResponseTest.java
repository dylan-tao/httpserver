package com.beeico.bixi.http2;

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

/**
 * regression for h2 interim responses: a handler sending a
 * 1xx (e.g. 103 Early Hints) then the final response must deliver BOTH -
 * a one-shot headersSent latch would swallow the final response. also
 * covers the RFC 9110 8.6 Content-Length suppression for 204. uses the JDK
 * HttpClient over ALPN: it processes 1xx transparently, so a swallowed
 * final response surfaces as a hang/failure here - a client helper that
 * mis-decodes 1xx statuses masks exactly this class of server bug.
 */
public class H2InterimResponseTest {

  private AbstractHttpsServer server;

  private SSLContext ctx;

  @BeforeEach
  void setUp() throws IOException {
    ctx = new SimpleSSLContext().get();
    server = com.beeico.bixi.TestServers.createHttps(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(ctx));
    server.createContext("/hints", exchange -> {
      exchange.getResponseHeaders().add("Link", "</style.css>; rel=preload");
      exchange.sendResponseHeaders(103, -1);
      byte[] body = "final".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        os.write(body);
      }
    });
    server.createContext("/nocontent", exchange -> {
      // 204 with a positive length: h1 forces -1 and warns; h2 must
      // suppress the body AND the Content-Length header (RFC 9110 8.6)
      exchange.sendResponseHeaders(204, 100);
    });
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  private HttpResponse<String> send(HttpClient client, String path) throws Exception {
    return client.send(HttpRequest.newBuilder(new URI("https://127.0.0.1:" + server.getAddress().getPort() + path)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  public void testInterimThenFinalResponse() throws Exception {
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).sslContext(ctx)
        .connectTimeout(Duration.ofSeconds(10)).build()) {
      HttpResponse<String> r = send(client, "/hints");
      Assertions.assertEquals(r.version(), HttpClient.Version.HTTP_2, "must negotiate h2");
      Assertions.assertEquals(r.statusCode(), 200, "the FINAL status must be the exchange's last word");
      Assertions.assertEquals(r.body(), "final", "the final body must be delivered after the 1xx");
    }
  }

  @Test
  public void test204SuppressesContentLength() throws Exception {
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).sslContext(ctx)
        .connectTimeout(Duration.ofSeconds(10)).build()) {
      HttpResponse<String> r = send(client, "/nocontent");
      Assertions.assertEquals(r.statusCode(), 204);
      Assertions.assertFalse(r.headers().firstValue("content-length").isPresent(),
          "204 must not carry Content-Length (RFC 9110 8.6)");
    }
  }

}
