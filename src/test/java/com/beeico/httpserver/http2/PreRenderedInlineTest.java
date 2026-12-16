package com.beeico.httpserver.http2;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import com.beeico.httpserver.TestServers;
import com.beeico.httpserver.api.HeaderMap;
import com.beeico.httpserver.api.HttpServer;
import com.beeico.httpserver.api.PreRendered;

/**
 * Adversarial checks for the HTTP/2 reader inline path for pre-rendered
 * responses: mixed streams, RST races and context removal must all leave the
 * connection usable and never wedge the reader.
 */
public class PreRenderedInlineTest {

  private HttpServer server;

  @BeforeMethod
  void setUp() throws Exception {
    if (!"true".equals(System.getProperty("com.beeico.httpserver.http2OverNonSSL"))) {
      throw new SkipException("com.beeico.httpserver.http2OverNonSSL is not enabled");
    }
    server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createPreRendered("/pre", PreRendered.of(200, HeaderMap.of("X-Kind", "pre"), "PREBODY"));
    // an ordinary handler path on the same server, for mixed-stream checks
    server.createContext("/plain", ex -> {
      byte[] b = "PLAINBODY".getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b);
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

  /** many concurrent pre-rendered streams, then a plain one, on one connection. */
  @Test
  public void mixedMultiplexedStreams() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int n = 200;
      int[] ids = new int[n];
      for (int i = 0; i < n; i++) {
        ids[i] = client.sendRequest("GET", "/pre", true);
      }
      int plain = client.sendRequest("GET", "/plain", true);
      for (int id : ids) {
        var r = client.awaitResponse(id);
        Assert.assertNull(r.rstErrorCode(), "unexpected RST on " + id);
        Assert.assertEquals(r.status(), 200);
        Assert.assertEquals(new String(r.data(), StandardCharsets.UTF_8), "PREBODY");
      }
      var pr = client.awaitResponse(plain);
      assertEqualsBody(pr, "PLAINBODY");
    }
  }

  /** an RST on one stream must not wedge the reader for later pre-rendered streams. */
  @Test
  public void rstThenServerStillServes() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int first = client.sendRequest("GET", "/pre", true);
      int reset = client.sendRequest("GET", "/pre", true);
      client.sendRstStream(reset, 8); // CANCEL
      var r = client.awaitResponse(first);
      assertEqualsBody(r, "PREBODY");

      int after = client.sendRequest("GET", "/pre", true);
      var r2 = client.awaitResponse(after);
      assertEqualsBody(r2, "PREBODY");
    }
  }

  /** removing a pre-rendered context must drop both the handler and the inline index. */
  @Test
  public void removedContextNoLongerServed() throws Exception {
    server.removeContext("/pre");
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int stream = client.sendRequest("GET", "/pre", true);
      var r = client.awaitResponse(stream);
      Assert.assertNotEquals(r.status(), 200, "removed pre-rendered path must not return 200");
    }
  }

  private static void assertEqualsBody(H2Client.Response r, String expected) {
    Assert.assertNull(r.rstErrorCode(), "unexpected RST");
    Assert.assertEquals(r.status(), 200);
    Assert.assertEquals(new String(r.data(), StandardCharsets.UTF_8), expected);
  }

}
