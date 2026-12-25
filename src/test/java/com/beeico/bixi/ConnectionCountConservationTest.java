package com.beeico.bixi;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;

/**
 * Regression guard for connection-count conservation: the reservation
 * increment must run unconditionally so every accept/close cycle balances.
 * The count is read directly from the server - no diagnostic endpoint is
 * involved, and none is part of the library.
 */
public class ConnectionCountConservationTest {

  private AbstractHttpServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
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
  public void testConnectionCyclesConserveTheCount() throws Exception {
    int port = server.getAddress().getPort();

    for (int i = 0; i < 6; i++) {
      HttpURLConnection conn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/").toURL().openConnection();
      conn.setRequestProperty("Connection", "close");
      Assertions.assertEquals(conn.getResponseCode(), 200);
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
    Assertions.assertEquals(active, 0, "the live connection count must be conserved across connection cycles");
  }

  /** the 503 reject path must release its reservation exactly once */
  @Test
  public void testRejectedConnectionConservesTheCount() throws Exception {
    server.stop(0);
    var props = new java.util.Properties();
    props.setProperty("connection.maxCount", "1");
    var limited = com.beeico.bixi.api.ServerBuilder.http().config(com.beeico.bixi.api.ServerConfig.from(props)).port(0)
        .context("/", exchange -> {
          exchange.sendResponseHeaders(200, 2);
          exchange.getResponseBody().write("ok".getBytes(StandardCharsets.UTF_8));
          exchange.close();
        }).build();
    limited.start();
    try {
      int port = limited.address().getPort();
      try (Socket hold = new Socket("127.0.0.1", port); Socket rejected = new Socket("127.0.0.1", port)) {
        rejected.setSoTimeout(2000);
        byte[] head = new byte[64];
        int n = rejected.getInputStream().read(head);
        Assertions.assertTrue(n > 0 && new String(head, 0, n, StandardCharsets.ISO_8859_1).startsWith("HTTP/1.1 503"),
            "the over-limit connection must be answered with 503");
      }
      long deadline = System.currentTimeMillis() + 5000;
      int active = ((ServerFacadeImpl) limited).server.connectionCount().get();
      while (active != 0 && System.currentTimeMillis() < deadline) {
        Thread.sleep(50);
        active = ((ServerFacadeImpl) limited).server.connectionCount().get();
      }
      Assertions.assertEquals(active, 0, "a 503 reject must not drift the connection count");
    } finally {
      limited.stop();
    }
  }

  /**
   * a socket accepted while the server is going down must not be counted against a registry that has
   * already swept and will never see it again. stop() used to zero the counter as part of that sweep,
   * so the straggler's own close path decremented a count that no longer included its reservation and
   * left the server one below its true occupancy for the rest of its life - and every later
   * {@code connection.maxCount} check started from that hole.
   */
  @Test
  public void testStopDuringAcceptsConervesEveryReservation() throws Exception {
    var racing = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 16);
    racing.createContext("/", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.UTF_8));
      }
    });
    racing.start();
    int port = racing.getAddress().getPort();
    var impl = (ServerFacadeImpl) racing;
    var quitting = new java.util.concurrent.atomic.AtomicBoolean();
    Runnable churn = () -> {
      while (!quitting.get()) {
        try (var socket = new Socket("127.0.0.1", port)) {
          socket.getOutputStream()
              .write("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
          socket.getOutputStream().flush();
          socket.getInputStream().readAllBytes();
        } catch (IOException expected) {
          // the server is going away mid-request, which is the point
        }
      }
    };
    Thread client = new Thread(churn, "count-race");
    client.setDaemon(true);
    client.start();
    try {
      Thread.sleep(200);
      racing.stop(0);
      int active = impl.server.connectionCount().get();
      Assertions.assertTrue(active >= 0, "stop() must not drive the connection count negative, got " + active);
      long deadline = System.currentTimeMillis() + 5000;
      while (active != 0 && System.currentTimeMillis() < deadline) {
        Thread.sleep(50);
        active = impl.server.connectionCount().get();
      }
      Assertions.assertEquals(active, 0, "every reservation taken around a stop must be released by its owner");
    } finally {
      quitting.set(true);
      client.join(3000);
      racing.stop(0);
    }
  }

  private int activeConnections() {
    return ((ServerFacadeImpl) server).server.connectionCount().get();
  }

}
