package com.beeico.httpserver.http2;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.Test;
import com.beeico.httpserver.TestServers;
import com.beeico.httpserver.api.HeaderMap;
import com.beeico.httpserver.api.HttpServer;
import com.beeico.httpserver.api.PreRendered;

/** Tests for the {@link PreRendered} response type and createPreRendered API. */
public class PreRenderedTest {

  @Test
  public void immutableCopies() {
    HeaderMap headers = HeaderMap.of("Content-Type", "text/plain");
    byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
    PreRendered pr = PreRendered.of(200, headers, body);

    // mutate the inputs after construction
    headers.set("Content-Type", "changed");
    body[0] = 'X';
    // mutate what the accessors hand out
    pr.headers().set("Content-Type", "changed-again");
    byte[] handedOut = pr.body();
    handedOut[0] = 'Y';

    Assert.assertEquals(pr.status(), 200);
    Assert.assertEquals(pr.headers().getFirst("Content-Type"), "text/plain");
    Assert.assertEquals(new String(pr.body(), StandardCharsets.UTF_8), "hello");
    Assert.assertEquals(pr.bodyLength(), 5);
  }

  @Test(expectedExceptions = NullPointerException.class)
  public void nullResponseRejected() throws Exception {
    HttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createPreRendered("/x", null);
  }

  @Test(expectedExceptions = NullPointerException.class)
  public void nullPathRejected() throws Exception {
    HttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createPreRendered(null, PreRendered.of(200, HeaderMap.of(), "x"));
  }

  /** h1 (and the generic path) must serve a pre-registered response correctly. */
  @Test
  public void servesOverHttp1() throws Exception {
    HttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createPreRendered("/hello", PreRendered.of(200, HeaderMap.of("Content-Type", "text/plain"), "pre-rendered"));
    server.start();
    try {
      HttpClient client = HttpClient.newHttpClient();
      HttpRequest request = HttpRequest.newBuilder()
          .uri(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/hello")).GET().build();
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      Assert.assertEquals(response.statusCode(), 200);
      Assert.assertEquals(response.body(), "pre-rendered");
      Assert.assertEquals(response.headers().firstValue("Content-Type").orElse(null), "text/plain");
    } finally {
      server.stop(0);
    }
  }

  /** h2 must serve the same response through the ordinary handler path. */
  @Test
  public void servesOverHttp2() throws Exception {
    if (!"true".equals(System.getProperty("com.beeico.httpserver.http2OverNonSSL"))) {
      throw new SkipException("com.beeico.httpserver.http2OverNonSSL is not enabled");
    }
    HttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createPreRendered("/hello", PreRendered.of(201, HeaderMap.of("Content-Type", "text/plain"), "h2-pre"));
    server.start();
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("GET", "/hello", true);
      var response = client.awaitResponse(stream);
      Assert.assertNull(response.rstErrorCode(), "unexpected RST");
      Assert.assertEquals(response.status(), 201);
      Assert.assertEquals(new String(response.data(), StandardCharsets.UTF_8), "h2-pre");
    } finally {
      server.stop(0);
    }
  }

  /** An empty body means no response body (status-only response). */
  @Test
  public void emptyBodyIsNoBody() throws Exception {
    HttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createPreRendered("/empty", PreRendered.of(204, HeaderMap.of(), ""));
    server.start();
    try {
      HttpClient client = HttpClient.newHttpClient();
      HttpRequest request = HttpRequest.newBuilder()
          .uri(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/empty")).GET().build();
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      Assert.assertEquals(response.statusCode(), 204);
      Assert.assertEquals(response.body(), "");
    } finally {
      server.stop(0);
    }
  }

  /**
   * the serving path hands the response's shared body array straight to the
   * output stream instead of copying it per request: a stream that wrote
   * through the array would corrupt every later response, so a repeated serve
   * and the public accessor must still see the original bytes
   */
  @Test
  public void repeatedServesReturnTheSameBytes() throws Exception {
    HttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    PreRendered pr = PreRendered.of(200, HeaderMap.of("Content-Type", "text/plain"), "shared-body");
    server.createPreRendered("/shared", pr);
    server.start();
    try {
      HttpClient client = HttpClient.newHttpClient();
      HttpRequest request = HttpRequest.newBuilder()
          .uri(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/shared")).GET().build();
      for (int i = 0; i < 2; i++) {
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        Assert.assertEquals(response.body(), "shared-body", "serve " + i);
      }
      Assert.assertEquals(new String(pr.body(), StandardCharsets.UTF_8), "shared-body");
    } finally {
      server.stop(0);
    }
  }

}
