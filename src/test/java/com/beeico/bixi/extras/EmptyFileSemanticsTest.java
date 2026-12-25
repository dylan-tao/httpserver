package com.beeico.bixi.extras;

import com.beeico.bixi.api.HttpsConfigurator;
import com.beeico.bixi.api.AbstractHttpsServer;
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerLifecycle;
import com.beeico.bixi.testutil.SimpleSSLContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * an empty file has a KNOWN length of zero: StaticFileResponder and
 * sendFile(Path) must answer 200 with "Content-Length: 0" on both HEAD and
 * GET - not the contentLen==0 chunked convention (h1) / open data stream (h2).
 */
public class EmptyFileSemanticsTest {

  private ServerLifecycle server;

  private Path emptyFile;

  @BeforeEach
  void setUp() throws IOException {
    emptyFile = Files.createTempFile("bixi-empty", ".txt");
    Assertions.assertEquals(Files.size(emptyFile), 0L);
    server = ServerBuilder.http().port(0).context("/serve", ex -> {
      StaticFileResponder.serve(ex, emptyFile, "text/plain");
    }).context("/direct", ex -> {
      ex.responseBody().status(200).sendFile(emptyFile);
    }).build();
    server.start();
  }

  @AfterEach
  void tearDown() throws IOException {
    if (server != null) {
      server.stop();
    }
    if (emptyFile != null) {
      Files.deleteIfExists(emptyFile);
    }
  }

  @Test
  public void staticFileResponderGetEmptyFile() throws Exception {
    assertEmptyFixedLength(request("GET", "/serve"));
  }

  @Test
  public void staticFileResponderHeadEmptyFile() throws Exception {
    assertEmptyFixedLength(request("HEAD", "/serve"));
  }

  @Test
  public void sendFileGetEmptyFile() throws Exception {
    assertEmptyFixedLength(request("GET", "/direct"));
  }

  @Test
  public void sendFileHeadEmptyFile() throws Exception {
    assertEmptyFixedLength(request("HEAD", "/direct"));
  }

  @Test
  public void tlsH1EmptyFileIsFixedLength() throws Exception {
    SSLContext ctx = new SimpleSSLContext().get();
    AbstractHttpsServer https = com.beeico.bixi.TestServers.createHttps(new InetSocketAddress("127.0.0.1", 0), 0);
    https.setHttpsConfigurator(new HttpsConfigurator(ctx));
    https.createContext("/serve", ex -> StaticFileResponder.serve(ex, emptyFile, "text/plain"));
    https.createContext("/direct", ex -> ex.responseBody().status(200).sendFile(emptyFile));
    https.start();
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(ctx).build()) {
      for (String path : new String[] {"/serve", "/direct"}) {
        for (String method : new String[] {"GET", "HEAD"}) {
          HttpResponse<String> resp =
              client.send(HttpRequest.newBuilder(URI.create("https://localhost:" + https.getAddress().getPort() + path))
                  .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
          assertFixedLength(resp, "tls h1 " + method + " " + path);
        }
      }
    } finally {
      https.stop(0);
    }
  }

  @Test
  public void h2EmptyFileIsFixedLengthWithEndStream() throws Exception {
    SSLContext ctx = new SimpleSSLContext().get();
    AbstractHttpsServer https = com.beeico.bixi.TestServers.createHttps(new InetSocketAddress("127.0.0.1", 0), 0);
    https.setHttpsConfigurator(new HttpsConfigurator(ctx));
    https.createContext("/serve", ex -> StaticFileResponder.serve(ex, emptyFile, "text/plain"));
    https.createContext("/direct", ex -> ex.responseBody().status(200).sendFile(emptyFile));
    https.start();
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).sslContext(ctx).build()) {
      for (String path : new String[] {"/serve", "/direct"}) {
        for (String method : new String[] {"GET", "HEAD"}) {
          HttpResponse<String> resp =
              client.send(HttpRequest.newBuilder(URI.create("https://localhost:" + https.getAddress().getPort() + path))
                  .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
          Assertions.assertEquals(resp.version(), HttpClient.Version.HTTP_2, "the ALPN client must negotiate h2");
          assertFixedLength(resp, "h2 " + method + " " + path);
        }
      }
    } finally {
      https.stop(0);
    }
  }

  private static void assertFixedLength(HttpResponse<String> resp, String label) {
    Assertions.assertEquals(resp.statusCode(), 200, label + ": expected 200");
    Assertions.assertTrue(resp.headers().firstValue("Transfer-Encoding").isEmpty(), label + ": empty file must not be chunked");
    Assertions.assertEquals(resp.headers().firstValue("Content-Length").orElse(null), "0",
        label + ": expected Content-Length: 0");
    Assertions.assertEquals(resp.body(), "", label + ": empty file must carry no body");
  }

  private String request(String method, String path) throws Exception {
    try (Socket s = new Socket("127.0.0.1", server.address().getPort())) {
      s.setSoTimeout(5000);
      String req = method + " " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
      s.getOutputStream().write(req.getBytes(StandardCharsets.ISO_8859_1));
      s.getOutputStream().flush();
      InputStream in = s.getInputStream();
      return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
    }
  }

  private static void assertEmptyFixedLength(String response) {
    String head = response.substring(0, Math.max(0, response.indexOf("\r\n\r\n")));
    String lower = head.toLowerCase(Locale.ROOT);
    Assertions.assertTrue(head.startsWith("HTTP/1.1 200"), "expected 200, got: " + head);
    Assertions.assertFalse(lower.contains("transfer-encoding"), "empty file must not be chunked: " + head);
    Assertions.assertTrue(lower.contains("content-length: 0"), "expected Content-Length: 0, got: " + head);
    Assertions.assertEquals(response.substring(response.indexOf("\r\n\r\n") + 4), "", "empty file must carry no body");
  }

}
