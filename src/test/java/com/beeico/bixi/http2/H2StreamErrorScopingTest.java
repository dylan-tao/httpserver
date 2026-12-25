package com.beeico.bixi.http2;

import com.beeico.bixi.TestServers;
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerLifecycle;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;

/**
 * RFC 9113 8.3.1 keeps a malformed REQUEST stream-scoped: one hostile stream
 * carrying a connection-specific field must not GOAWAY the connection and drop
 * every multiplexed stream. A refused stream's recorded END_STREAM must also
 * stay with the stream it belongs to.
 */
public class H2StreamErrorScopingTest {

  private ServerLifecycle server;

  private CountDownLatch hold;

  private void start(int maxConcurrentStreams) throws IOException {
    start("http2.maxConcurrentStreamCount", String.valueOf(maxConcurrentStreams));
  }

  private void start(String... configKeysAndValues) throws IOException {
    hold = new CountDownLatch(1);
    Properties props = new Properties();
    props.putAll(TestServers.h2cProperties());
    for (int i = 0; i < configKeysAndValues.length; i += 2) {
      props.setProperty(configKeysAndValues[i], configKeysAndValues[i + 1]);
    }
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

  @AfterEach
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
      Assertions.assertFalse(response.goaway(),
          "a connection-specific field must not tear down the connection (goaway code " + client.goawayErrorCode + ")");
      Assertions.assertEquals(response.rstErrorCode(), Integer.valueOf(H2Client.PROTOCOL_ERROR));

      int next = client.sendRequest("GET", "/echo", true);
      Assertions.assertEquals(client.awaitResponse(next).status(), 200, "the connection must stay usable");
    }
  }

  /**
   * a split HEADERS block that is refused must not hand its END_STREAM to the
   * next stream: a leaked END_STREAM makes that stream's handler see EOF
   * before any body byte arrives, silently truncating the request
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
      Assertions.assertEquals(rejection.rstErrorCode(), Integer.valueOf(H2Client.REFUSED_STREAM),
          "expected a REFUSED_STREAM reset, got " + rejection + " (goaway code " + client.goawayErrorCode + ")");
      Assertions.assertFalse(rejection.goaway());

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
      Assertions.assertEquals(response.status(), 200);
      Assertions.assertEquals(new String(response.data(), StandardCharsets.UTF_8), new String(body, StandardCharsets.UTF_8),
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
      Assertions.assertFalse(response.goaway(),
          "a conflicting Content-Length must stay stream-scoped (goaway code " + client.goawayErrorCode + ")");
      Assertions.assertEquals(response.rstErrorCode(), Integer.valueOf(H2Client.PROTOCOL_ERROR));

      int next = client.sendRequest("GET", "/echo", true);
      Assertions.assertEquals(client.awaitResponse(next).status(), 200, "the connection must stay usable");
    }
  }

  /**
   * a stream that sends past ITS OWN window is a stream error (RFC 9113 5.1,
   * 6.9.1): one RST_STREAM carrying FLOW_CONTROL_ERROR. The frame still fits the
   * connection window, so nothing about the connection is broken and the other
   * multiplexed streams must survive. A parse-side credit probe that consulted the
   * stream window answered this with a connection error, which took down every
   * stream on the connection and raced the WINDOW_UPDATE that would have reopened
   * the window before the debit
   */
  @Test
  public void dataBeyondStreamWindowResetsOnlyThatStream() throws Exception {
    start("http2.initialWindowSize", "2kb");
    int body = 8 * 1024;
    try (H2Client client = new H2Client(server.address().getPort())) {
      int stream = client.sendRequest("POST", "/echo", false, "content-length", String.valueOf(body));
      // raw write: sendData would keep the client's own bookkeeping honest, and
      // the point is a peer that ignores the credit it was given
      client.writeRawFrame(H2Client.TYPE_DATA, H2Client.FLAG_END_STREAM, stream, new byte[body]);
      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(),
          "a stream over its own window must not tear down the connection (goaway code " + client.goawayErrorCode + ")");
      Assertions.assertEquals(response.rstErrorCode(), Integer.valueOf(H2Client.FLOW_CONTROL_ERROR));

      int next = client.sendRequest("GET", "/echo", true);
      Assertions.assertEquals(client.awaitResponse(next).status(), 200, "the connection must stay usable");
    }
  }

  /**
   * RFC 7540 6.4: at most ONE RST_STREAM may go out per stream. The stale
   * trailing-HEADERS path nests two resets - detection resets immediately, and
   * the block completion closes the stream again (which would reset a second
   * time on a content-length mismatch). Both must collapse to a single frame:
   * a second RST on a stream the peer has already forgotten is itself a
   * protocol violation. The block still has to be decoded before the stream
   * closes, or the connection-level HPACK table desyncs and the next request
   * dies - so the test also drives a fresh stream afterwards.
   */
  @Test
  public void staleTrailingHeadersSendOnlyOneReset() throws Exception {
    start(-1);
    try (H2Client client = new H2Client(server.address().getPort())) {
      // complete a request normally so the stream is half-closed: END_STREAM
      // with an empty body satisfies content-length 0 and keeps the stream
      // registered. use /hold so no handler response races the RST below
      int stream = client.sendRequest("POST", "/hold", false, "content-length", "0");
      client.sendData(stream, new byte[0], true);

      // a trailing HEADERS block on that half-closed stream, complete in one
      // frame. this drives the nested reset path: completeTrailer runs first
      // (and would reset on a length mismatch), then resetAndClose(STREAM_CLOSED)
      // resets again - both must collapse to a single frame on the wire
      byte[] block = H2Client.encodeHeaders("x-trailer", "v");
      client.writeRawFrame(H2Client.TYPE_HEADERS, H2Client.FLAG_END_STREAM | H2Client.FLAG_END_HEADERS, stream, block);

      var response = client.awaitResponse(stream);
      Assertions.assertFalse(response.goaway(), "a stale trailer must stay stream-scoped, not GOAWAY the connection");
      Assertions.assertEquals(response.rstErrorCode(), Integer.valueOf(H2Client.STREAM_CLOSED),
          "the detection reset must carry STREAM_CLOSED");
      Assertions.assertEquals(client.rstCount(stream), 1, "exactly one RST_STREAM must go out per stream");

      // the HPACK block was decoded and the stream state cleared: a new stream
      // must still be serviced on this connection
      int next = client.sendRequest("GET", "/echo", true);
      var nextResponse = client.awaitResponse(next);
      Assertions.assertEquals(nextResponse.status(), 200, "the connection must stay usable after the stale trailer (goaway="
          + client.goawayReceived + " code=" + client.goawayErrorCode + " rst=" + client.rstCount(next) + ")");
    }
  }

}
