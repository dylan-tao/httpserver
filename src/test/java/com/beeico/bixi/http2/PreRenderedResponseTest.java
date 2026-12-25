package com.beeico.bixi.http2;

import com.beeico.bixi.TestServers;
import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.api.PreRenderedResponse;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

/** Tests for the {@link PreRenderedResponse} response type and createPreRendered API. */
public class PreRenderedResponseTest {

  @Test
  public void immutableCopies() {
    HeaderMap headers = HeaderMap.of("Content-Type", "text/plain");
    byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
    PreRenderedResponse pr = PreRenderedResponse.of(200, headers, body);

    // mutate the inputs after construction
    headers.set("Content-Type", "changed");
    body[0] = 'X';
    // mutate what the accessors hand out
    pr.headers().set("Content-Type", "changed-again");
    byte[] handedOut = pr.body();
    handedOut[0] = 'Y';

    Assertions.assertEquals(pr.status(), 200);
    Assertions.assertEquals(pr.headers().getFirst("Content-Type"), "text/plain");
    Assertions.assertEquals(new String(pr.body(), StandardCharsets.UTF_8), "hello");
    Assertions.assertEquals(pr.bodyLength(), 5);
  }

  @Test
  public void nullResponseRejected() throws Exception {
    Assertions.assertThrows(NullPointerException.class, () -> {
      AbstractHttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createPreRendered("/x", null);
    });
  }

  @Test
  public void nullPathRejected() throws Exception {
    Assertions.assertThrows(NullPointerException.class, () -> {
      AbstractHttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createPreRendered(null, PreRenderedResponse.of(200, HeaderMap.of(), "x"));
    });
  }

  /** h1 (and the generic path) must serve a pre-registered response correctly. */
  @Test
  public void servesOverHttp1() throws Exception {
    AbstractHttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createPreRendered("/hello", PreRenderedResponse.of(200, HeaderMap.of("Content-Type", "text/plain"), "pre-rendered"));
    server.start();
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpRequest request = HttpRequest.newBuilder()
          .uri(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/hello")).GET().build();
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      Assertions.assertEquals(response.statusCode(), 200);
      Assertions.assertEquals(response.body(), "pre-rendered");
      Assertions.assertEquals(response.headers().firstValue("Content-Type").orElse(null), "text/plain");
    } finally {
      server.stop(0);
    }
  }

  /** h2 must serve the same response through the ordinary handler path. */
  @Test
  public void servesOverHttp2() throws Exception {
    AbstractHttpServer server = TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createPreRendered("/hello", PreRenderedResponse.of(201, HeaderMap.of("Content-Type", "text/plain"), "h2-pre"));
    server.start();
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("GET", "/hello", true);
      var response = client.awaitResponse(stream);
      Assertions.assertNull(response.rstErrorCode(), "unexpected RST");
      Assertions.assertEquals(response.status(), 201);
      Assertions.assertEquals(new String(response.data(), StandardCharsets.UTF_8), "h2-pre");
    } finally {
      server.stop(0);
    }
  }

  /** An empty body means no response body (status-only response). */
  @Test
  public void emptyBodyIsNoBody() throws Exception {
    AbstractHttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createPreRendered("/empty", PreRenderedResponse.of(204, HeaderMap.of(), ""));
    server.start();
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpRequest request = HttpRequest.newBuilder()
          .uri(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/empty")).GET().build();
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      Assertions.assertEquals(response.statusCode(), 204);
      Assertions.assertEquals(response.body(), "");
    } finally {
      server.stop(0);
    }
  }

  /**
   * HEAD on a pre-rendered response must not write the body: the framework
   * suppresses it, so a write would fail the exchange and close the h1
   * connection instead of keeping it alive
   */
  @Test
  public void headRequestOmitsBodyAndKeepsHttp1ConnectionAlive() throws Exception {
    AbstractHttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createPreRendered("/hello", PreRenderedResponse.of(200, HeaderMap.of(), "pre-rendered"));
    server.start();
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(3000);
      OutputStream out = socket.getOutputStream();
      InputStream in = socket.getInputStream();
      out.write("HEAD /hello HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      String head = readHead(in);
      Assertions.assertTrue(head.startsWith("HTTP/1.1 200"), head);
      // pipeline the next request on the same connection: the server must
      // still be reading it after the body-less HEAD response
      out.write("GET /hello HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      String next = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
      Assertions.assertTrue(next.startsWith("HTTP/1.1 200"),
          "connection must be reusable after a HEAD pre-rendered response: " + next);
      Assertions.assertTrue(next.contains("pre-rendered"), next);
    } finally {
      server.stop(0);
    }
  }

  /** h2 also keeps the connection usable after a HEAD on a pre-rendered context */
  @Test
  public void headRequestOverHttp2SuppressesBody() throws IOException {
    AbstractHttpServer server = TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createPreRendered("/hello", PreRenderedResponse.of(200, HeaderMap.of(), "pre-rendered"));
    server.start();
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int head = client.sendRequest("HEAD", "/hello", true);
      var hr = client.awaitResponse(head);
      Assertions.assertNull(hr.rstErrorCode(), "unexpected RST on HEAD");
      Assertions.assertEquals(hr.status(), 200);
      Assertions.assertEquals(hr.data().length, 0, "HEAD over h2 must not emit DATA");
      int get = client.sendRequest("GET", "/hello", true);
      var gr = client.awaitResponse(get);
      Assertions.assertEquals(gr.status(), 200);
      Assertions.assertEquals(new String(gr.data(), StandardCharsets.UTF_8), "pre-rendered");
    } finally {
      server.stop(0);
    }
  }

  private static String readHead(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    int prev = -1;
    int b;
    while ((b = in.read()) != -1) {
      buf.write(b);
      if (prev == '\r' && b == '\n' && buf.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) {
        break;
      }
      prev = b;
    }
    return buf.toString(StandardCharsets.ISO_8859_1);
  }

  /**
   * the serving path hands the response's shared body array straight to the
   * output stream instead of copying it per request: a stream that wrote
   * through the array would corrupt every later response, so a repeated serve
   * and the public accessor must still see the original bytes
   */
  @Test
  public void repeatedServesReturnTheSameBytes() throws Exception {
    AbstractHttpServer server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    PreRenderedResponse pr = PreRenderedResponse.of(200, HeaderMap.of("Content-Type", "text/plain"), "shared-body");
    server.createPreRendered("/shared", pr);
    server.start();
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpRequest request = HttpRequest.newBuilder()
          .uri(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/shared")).GET().build();
      for (int i = 0; i < 2; i++) {
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        Assertions.assertEquals(response.body(), "shared-body", "serve " + i);
      }
      Assertions.assertEquals(new String(pr.body(), StandardCharsets.UTF_8), "shared-body");
    } finally {
      server.stop(0);
    }
  }

}
