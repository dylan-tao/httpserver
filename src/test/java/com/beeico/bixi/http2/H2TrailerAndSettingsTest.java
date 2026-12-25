package com.beeico.bixi.http2;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * Regression guards for the HTTP/2 conformance fixes:
 * <ul>
 * <li>a SETTINGS frame may repeat an identifier; values are processed in
 * order and the last one wins (RFC 9113 6.5)</li>
 * <li>a trailer HEADERS block must end the stream and must not carry
 * pseudo-header fields (RFC 9113 8.1.2.6), both stream errors of type
 * PROTOCOL_ERROR</li>
 * </ul>
 */
public class H2TrailerAndSettingsTest {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/echo", exchange -> {
      byte[] body = exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(200, body.length);
      try (var os = exchange.getResponseBody()) {
        os.write(body);
      }
    });
    server.createContext("/empty", exchange -> exchange.sendResponseHeaders(200, -1));
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  public void duplicateInitialWindowSizeSettingsAreProcessedInOrder() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      // SETTINGS_INITIAL_WINDOW_SIZE=100, then =1 in the same frame: last wins
      byte[] settings = {0, 4, 0, 0, 0, 100, 0, 4, 0, 0, 0, 1};
      client.writeRawFrame(H2Client.TYPE_SETTINGS, 0, 0, settings);
      int stream = client.sendRequest("GET", "/empty", true);
      var response = client.awaitResponse(stream, 5_000);
      Assertions.assertFalse(response.goaway(), "repeated SETTINGS identifiers must not be a connection error");
      Assertions.assertNull(response.rstErrorCode(), "the request must not be reset");
      Assertions.assertEquals(response.status(), 200);
    }
  }

  @Test
  public void trailerWithoutEndStreamIsProtocolError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("POST", "/echo", false);
      client.sendData(stream, "test".getBytes(StandardCharsets.UTF_8), false);
      byte[] trailers = H2Client.encodeHeaders("x-trailer", "v");
      client.writeRawFrame(H2Client.TYPE_HEADERS, H2Client.FLAG_END_HEADERS, stream, trailers);
      var response = client.awaitResponse(stream, 5_000);
      Assertions.assertFalse(response.goaway(), "malformed trailers are a stream error, not a connection error");
      Assertions.assertEquals(response.rstErrorCode(), Integer.valueOf(H2Client.PROTOCOL_ERROR),
          "a trailer without END_STREAM must reset the stream with PROTOCOL_ERROR");
    }
  }

  @Test
  public void pseudoHeaderInTrailersIsProtocolError() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("POST", "/echo", false);
      client.sendData(stream, "test".getBytes(StandardCharsets.UTF_8), false);
      byte[] trailers = H2Client.encodeHeaders(":method", "POST");
      client.writeRawFrame(H2Client.TYPE_HEADERS, H2Client.FLAG_END_STREAM | H2Client.FLAG_END_HEADERS, stream, trailers);
      var response = client.awaitResponse(stream, 5_000);
      Assertions.assertFalse(response.goaway(), "malformed trailers are a stream error, not a connection error");
      Assertions.assertEquals(response.rstErrorCode(), Integer.valueOf(H2Client.PROTOCOL_ERROR),
          "a pseudo-header in trailers must reset the stream with PROTOCOL_ERROR");
    }
  }

}
