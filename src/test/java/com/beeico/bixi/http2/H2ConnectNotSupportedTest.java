package com.beeico.bixi.http2;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Timeout;

import com.beeico.bixi.TestServers;
import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * HTTP/2 CONNECT is not supported: a structurally valid classic CONNECT
 * (RFC 9113 8.5: :method + :authority only) is refused with 501 at stream level
 * instead of a generic 400 or a protocol reset; CONNECT carrying :scheme/:path
 * is malformed and gets a stream PROTOCOL_ERROR; an unsupported :protocol
 * pseudo-header is a STREAM error (RFC 9113 8.3.1) and must not kill the
 * connection for other multiplexed streams.
 */
public class H2ConnectNotSupportedTest {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws Exception {
    server = TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", ex -> {
      ex.sendResponseHeaders(200, 2);
      ex.getResponseBody().write("ok".getBytes(StandardCharsets.US_ASCII));
      ex.close();
    });
    server.start();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  public void classicConnectIsRefusedWith501() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int id = client.sendRawRequest(":method", "CONNECT", ":authority", "example.com:443");
      var r = client.awaitResponse(id);
      Assertions.assertNull(r.rstErrorCode(), "CONNECT must be answered, not reset");
      Assertions.assertEquals(r.status(), 501, "CONNECT must be refused with 501");
      Assertions.assertTrue(r.data().length > 0, "the standard error page body accompanies the status");
    }
  }

  @Test
  public void connectWithPathIsMalformed() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int id = client.sendRequest("CONNECT", "/", true);
      var r = client.awaitResponse(id);
      Assertions.assertEquals(r.status(), -1, "CONNECT with :path must not reach a handler");
      Assertions.assertNotNull(r.rstErrorCode(), "CONNECT with :path must be reset");
      Assertions.assertEquals((int) r.rstErrorCode(), H2Client.PROTOCOL_ERROR);
    }
  }

  @Test
  public void unknownProtocolPseudoHeaderIsStreamScoped() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int bad = client.sendRequest("GET", "/", true, ":protocol", "websocket");
      var badResp = client.awaitResponse(bad);
      Assertions.assertNotNull(badResp.rstErrorCode(), ":protocol without the setting must be rejected");
      Assertions.assertFalse(badResp.goaway(), ":protocol must not GOAWAY the connection");
      int ok = client.sendRequest("GET", "/", true);
      var okResp = client.awaitResponse(ok);
      Assertions.assertEquals(okResp.status(), 200, "connection must stay usable for other streams");
      Assertions.assertEquals(new String(okResp.data(), StandardCharsets.US_ASCII), "ok");
    }
  }

  @Test
  @Timeout(value = 60_000, unit = TimeUnit.MILLISECONDS)
  public void malformedConnectFloodLeavesTheConnectionHealthy() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      for (int i = 0; i < 60; i++) {
        int connect = client.sendRawRequest(":method", "CONNECT", ":authority", "example.com:443");
        var connectResp = client.awaitResponse(connect);
        Assertions.assertEquals(connectResp.status(), 501, "iteration " + i);
        Assertions.assertFalse(connectResp.goaway(), "CONNECT must stay stream scoped");

        int bad = client.sendRequest("GET", "/", true, ":protocol", "websocket");
        var badResp = client.awaitResponse(bad);
        Assertions.assertNotNull(badResp.rstErrorCode(), ":protocol must be rejected per stream at iteration " + i);
        Assertions.assertFalse(badResp.goaway(), ":protocol rejection must not GOAWAY at iteration " + i);

        int ok = client.sendRequest("GET", "/", true);
        var okResp = client.awaitResponse(ok);
        Assertions.assertEquals(okResp.status(), 200, "normal stream must survive at iteration " + i);
        Assertions.assertEquals(new String(okResp.data(), StandardCharsets.US_ASCII), "ok");
      }
    }
  }

}
