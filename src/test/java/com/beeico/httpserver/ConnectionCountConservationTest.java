package com.beeico.httpserver;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.HttpServer;

/**
 * Regression guard for connection-count conservation: the reservation
 * increment must run unconditionally so every accept/close cycle balances.
 * The count is read directly from the server instead of through a diagnostic
 * endpoint, which is no longer part of the library.
 */
public class ConnectionCountConservationTest {

  private HttpServer server;

  @BeforeMethod
  void setUp() throws IOException {
    server = com.beeico.httpserver.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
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
  public void testConnectionCyclesConserveTheCount() throws Exception {
    int port = server.getAddress().getPort();

    for (int i = 0; i < 6; i++) {
      HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/").openConnection();
      conn.setRequestProperty("Connection", "close");
      Assert.assertEquals(conn.getResponseCode(), 200);
      conn.getInputStream().readAllBytes();
      conn.disconnect();
    }
    for (int i = 0; i < 2; i++) {
      try (Socket probe = new Socket("127.0.0.1", port)) {
        probe.getOutputStream().flush();
      }
    }

    long deadline = System.currentTimeMillis() + 5_000;
    int active = activeConnections();
    while (active != 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
      active = activeConnections();
    }
    Assert.assertEquals(active, 0, "the live connection count must be conserved across connection cycles");
  }

  /** the 503 reject path must release its reservation exactly once */
  @Test
  public void testRejectedConnectionConservesTheCount() throws Exception {
    server.stop(0);
    var props = new java.util.Properties();
    props.setProperty("connection.maxCount", "1");
    var limited = com.beeico.httpserver.api.ServerBuilder.http().config(com.beeico.httpserver.api.ServerConfig.from(props))
        .port(0).context("/", exchange -> {
          exchange.sendResponseHeaders(200, 2);
          exchange.getResponseBody().write("ok".getBytes(StandardCharsets.UTF_8));
          exchange.close();
        }).build();
    limited.start();
    try {
      int port = ((InetSocketAddress) limited.address()).getPort();
      try (Socket hold = new Socket("127.0.0.1", port); Socket rejected = new Socket("127.0.0.1", port)) {
        rejected.setSoTimeout(2000);
        byte[] head = new byte[64];
        int n = rejected.getInputStream().read(head);
        Assert.assertTrue(n > 0 && new String(head, 0, n, StandardCharsets.ISO_8859_1).startsWith("HTTP/1.1 503"),
            "the over-limit connection must be answered with 503");
      }
      long deadline = System.currentTimeMillis() + 5000;
      int active = ((HttpServerImpl) limited).server.connectionCount().get();
      while (active != 0 && System.currentTimeMillis() < deadline) {
        Thread.sleep(50);
        active = ((HttpServerImpl) limited).server.connectionCount().get();
      }
      Assert.assertEquals(active, 0, "a 503 reject must not drift the connection count");
    } finally {
      limited.stop();
    }
  }

  private int activeConnections() {
    return ((HttpServerImpl) server).server.connectionCount().get();
  }

}
