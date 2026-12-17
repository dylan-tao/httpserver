package com.beeico.httpserver.http2;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ServerRuntime;
import com.beeico.httpserver.api.ServerBuilder;
import com.beeico.httpserver.api.ServerConfig;

/**
 * RFC 9113 8.3.1 keeps a malformed REQUEST stream-scoped: one hostile stream
 * carrying a connection-specific field used to GOAWAY the connection and drop
 * every multiplexed stream. A refused stream's recorded END_STREAM must also
 * stay with the stream it belongs to.
 */
public class H2StreamErrorScopingTest {

  private ServerRuntime server;

  private CountDownLatch hold;

  private void start(int maxConcurrentStreams) throws IOException {
    hold = new CountDownLatch(1);
    if (!"true".equals(System.getProperty("com.beeico.httpserver.http2OverNonSSL"))) {
      throw new SkipException("com.beeico.httpserver.http2OverNonSSL is not enabled");
    }
    Properties props = new Properties();
    props.setProperty("http2MaxConcurrentStreams", String.valueOf(maxConcurrentStreams));
    server = ServerBuilder.http().config(ServerConfig.from(props)).port(0).context("/echo", exchange -> {
      byte[] body = exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        os.write(body);
      }
    }).context("/hold", exchange -> {
      try {
        hold.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      exchange.sendResponseHeaders(200, -1);
    }).build();
    server.start();
  }

  @AfterMethod
  void tearDown() {
    hold.countDown();
    if (server != null) {
      server.stop();
    }
  }

  /**
   * 'Upgrade' on a request: a stream error (RST PROTOCOL_ERROR), not a
   * connection error, and the connection keeps serving
   */
  @Test
  public void prohibitedHeaderResetsOnlyThatStream() throws Exception {
    start(-1);
    try (H2Client client = new H2Client(server.address().getPort())) {
      int stream = client.sendRequest("GET", "/echo", true, "upgrade", "websocket");
      var response = client.awaitResponse(stream);
      Assert.assertFalse(response.goaway(),
          "a connection-specific field must not tear down the connection (goaway code " + client.goawayErrorCode + ")");
      Assert.assertEquals(response.rstErrorCode(), Integer.valueOf(H2Client.PROTOCOL_ERROR));

      int next = client.sendRequest("GET", "/echo", true);
      Assert.assertEquals(client.awaitResponse(next).status(), 200, "the connection must stay usable");
    }
  }

  /**
   * a split HEADERS block that is refused must not hand its END_STREAM to the
   * next stream: pre-fix that stream's handler saw EOF before any body byte
   * arrived, silently truncating the request
   */
  @Test
  public void refusedStreamEndStreamDoesNotLeakToNextStream() throws Exception {
    start(1);
    byte[] body = "the-body-must-arrive".getBytes(StandardCharsets.UTF_8);
    try (H2Client client = new H2Client(server.address().getPort())) {
      byte[] occupying =
          H2Client.encodeHeaders(":method", "GET", ":scheme", "http", ":path", "/hold", ":authority", "127.0.0.1");
      client.writeRawFrame(H2Client.TYPE_HEADERS, H2Client.FLAG_END_HEADERS | H2Client.FLAG_END_STREAM, 1, occupying);

      // END_STREAM rides on the HEADERS frame; the CONTINUATION that completes
      // the block cannot carry it
      byte[] refused =
          H2Client.encodeHeaders(":method", "POST", ":scheme", "http", ":path", "/echo", ":authority", "127.0.0.1");
      client.writeRawFrame(H2Client.TYPE_HEADERS, H2Client.FLAG_END_STREAM, 3, refused);
      client.writeRawFrame(H2Client.TYPE_CONTINUATION, H2Client.FLAG_END_HEADERS, 3, new byte[0]);
      var rejection = client.awaitResponse(3);
      Assert.assertEquals(rejection.rstErrorCode(), Integer.valueOf(H2Client.REFUSED_STREAM),
          "expected a REFUSED_STREAM reset, got " + rejection + " (goaway code " + client.goawayErrorCode + ")");
      Assert.assertFalse(rejection.goaway());

      hold.countDown();
      client.awaitResponse(1);

      // the slot is free again, so this stream is accepted. its body arrives
      // AFTER the header block, so a stale pendingEndStream ends it early
      byte[] accepted = H2Client.encodeHeaders(":method", "POST", ":scheme", "http", ":path", "/echo", ":authority",
          "127.0.0.1", "content-length", String.valueOf(body.length));
      client.writeRawFrame(H2Client.TYPE_HEADERS, 0, 5, accepted);
      client.writeRawFrame(H2Client.TYPE_CONTINUATION, H2Client.FLAG_END_HEADERS, 5, new byte[0]);
      client.sendData(5, body, true);

      var response = client.awaitResponse(5);
      Assert.assertEquals(response.status(), 200);
      Assert.assertEquals(new String(response.data(), StandardCharsets.UTF_8), new String(body, StandardCharsets.UTF_8),
          "the refused stream's END_STREAM must not truncate the next stream's request body");
    }
  }

  /**
   * two Content-Length fields with different values: RFC 9110 6.3.5 calls the
   * request malformed. trusting the first value while an intermediary trusts
   * the second is the classic smuggling differential
   */
  @Test
  public void conflictingContentLengthResetsOnlyThatStream() throws Exception {
    start(-1);
    try (H2Client client = new H2Client(server.address().getPort())) {
      int stream = client.sendRequest("POST", "/echo", false, "content-length", "4", "content-length", "11");
      var response = client.awaitResponse(stream);
      Assert.assertFalse(response.goaway(),
          "a conflicting Content-Length must stay stream-scoped (goaway code " + client.goawayErrorCode + ")");
      Assert.assertEquals(response.rstErrorCode(), Integer.valueOf(H2Client.PROTOCOL_ERROR));

      int next = client.sendRequest("GET", "/echo", true);
      Assert.assertEquals(client.awaitResponse(next).status(), 200, "the connection must stay usable");
    }
  }

}
