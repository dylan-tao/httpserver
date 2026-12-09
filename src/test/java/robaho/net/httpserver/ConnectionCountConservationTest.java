package robaho.net.httpserver;

import robaho.net.httpserver.api.HttpServer;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;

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
    server = robaho.net.httpserver.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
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

  private int activeConnections() {
    return ((HttpServerImpl) server).server.connectionCount().get();
  }

}
