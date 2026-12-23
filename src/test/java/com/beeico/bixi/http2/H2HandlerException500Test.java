package com.beeico.bixi.http2;

import com.beeico.bixi.TestServers;
import com.beeico.bixi.api.HttpServer;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * h2 handler exception parity with h1: an exception before the final response
 * is committed is answered with a stream-level 500; an exception after a
 * committed response must not append a second status.
 */
public class H2HandlerException500Test {

  private HttpServer server;

  @BeforeMethod
  void setUp() throws Exception {
    server = TestServers.createH2c(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/boom", ex -> {
      throw new IllegalStateException("handler exploded");
    });
    server.createContext("/boom-io", ex -> {
      throw new IOException("disk gone");
    });
    server.createContext("/after", ex -> {
      ex.sendResponseHeaders(200, 2);
      var body = ex.getResponseBody();
      body.write("ok".getBytes(StandardCharsets.US_ASCII));
      body.close();
      throw new IllegalStateException("late failure after complete response");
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
  public void runtimeExceptionBeforeHeadersAnswers500() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int id = client.sendRequest("GET", "/boom", true);
      var r = client.awaitResponse(id);
      Assert.assertNull(r.rstErrorCode(), "h2 handler failure must be answered, not reset");
      Assert.assertEquals(r.status(), 500, "expected stream-level 500");
    }
  }

  @Test
  public void ioExceptionBeforeHeadersAnswers500() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int id = client.sendRequest("GET", "/boom-io", true);
      var r = client.awaitResponse(id);
      Assert.assertNull(r.rstErrorCode(), "h2 handler IOException must be answered, not reset");
      Assert.assertEquals(r.status(), 500, "expected stream-level 500");
    }
  }

  @Test
  public void exceptionAfterCommittedHeadersDoesNotAppendStatus() throws Exception {
    try (H2Client client = new H2Client(server.getAddress().getPort())) {
      int id = client.sendRequest("GET", "/after", true);
      var r = client.awaitResponse(id);
      Assert.assertEquals(r.status(), 200, "committed response must survive");
      Assert.assertEquals(new String(r.data(), StandardCharsets.US_ASCII), "ok", "body must be intact without a second status");
      int ok = client.sendRequest("GET", "/after", true);
      Assert.assertEquals(client.awaitResponse(ok).status(), 200, "stream state must remain clean");
    }
  }

}
