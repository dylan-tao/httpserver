package com.beeico.bixi.http2;

import com.beeico.bixi.TestServers;
import com.beeico.bixi.api.HttpServer;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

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

  private HttpServer server;

  @BeforeMethod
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

  @AfterMethod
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
      Assert.assertNull(r.rstErrorCode(), "CONNECT must be answered, not reset");
      Assert.assertEquals(r.status(), 501, "CONNECT must be refused with 501");
      Assert.assertTrue(r.data().length > 0, "the standard error page body accompanies the status");
    }
  }

  @Test
  public void connectWithPathIsMalformed() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int id = client.sendRequest("CONNECT", "/", true);
      var r = client.awaitResponse(id);
      Assert.assertEquals(r.status(), -1, "CONNECT with :path must not reach a handler");
      Assert.assertNotNull(r.rstErrorCode(), "CONNECT with :path must be reset");
      Assert.assertEquals((int) r.rstErrorCode(), H2Client.PROTOCOL_ERROR);
    }
  }

  @Test
  public void unknownProtocolPseudoHeaderIsStreamScoped() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int bad = client.sendRequest("GET", "/", true, ":protocol", "websocket");
      var badResp = client.awaitResponse(bad);
      Assert.assertNotNull(badResp.rstErrorCode(), ":protocol without the setting must be rejected");
      Assert.assertFalse(badResp.goaway(), ":protocol must not GOAWAY the connection");
      int ok = client.sendRequest("GET", "/", true);
      var okResp = client.awaitResponse(ok);
      Assert.assertEquals(okResp.status(), 200, "connection must stay usable for other streams");
      Assert.assertEquals(new String(okResp.data(), StandardCharsets.US_ASCII), "ok");
    }
  }

  @Test(timeOut = 60_000)
  public void malformedConnectFloodLeavesTheConnectionHealthy() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      for (int i = 0; i < 60; i++) {
        int connect = client.sendRawRequest(":method", "CONNECT", ":authority", "example.com:443");
        var connectResp = client.awaitResponse(connect);
        Assert.assertEquals(connectResp.status(), 501, "iteration " + i);
        Assert.assertFalse(connectResp.goaway(), "CONNECT must stay stream scoped");

        int bad = client.sendRequest("GET", "/", true, ":protocol", "websocket");
        var badResp = client.awaitResponse(bad);
        Assert.assertNotNull(badResp.rstErrorCode(), ":protocol must be rejected per stream at iteration " + i);
        Assert.assertFalse(badResp.goaway(), ":protocol rejection must not GOAWAY at iteration " + i);

        int ok = client.sendRequest("GET", "/", true);
        var okResp = client.awaitResponse(ok);
        Assert.assertEquals(okResp.status(), 200, "normal stream must survive at iteration " + i);
        Assert.assertEquals(new String(okResp.data(), StandardCharsets.US_ASCII), "ok");
      }
    }
  }

}
