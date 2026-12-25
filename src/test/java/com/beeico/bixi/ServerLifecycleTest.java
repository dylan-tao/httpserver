package com.beeico.bixi;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerLifecycle;
import com.beeico.bixi.api.ServerOptions;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Verifies that the core artifact exposes lifecycle without an executable entry point. */
public class ServerLifecycleTest {

  private static void respond(HttpExchange exchange) throws IOException {
    byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(200, body.length);
    try (var os = exchange.getResponseBody()) {
      os.write(body);
    }
  }

  private static String get(int port) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(5000);
      socket.getOutputStream()
          .write("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
      socket.getOutputStream().flush();
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      int n;
      while ((n = socket.getInputStream().read(buf)) >= 0) {
        out.write(buf, 0, n);
      }
      return out.toString(StandardCharsets.UTF_8);
    }
  }

  @Test
  public void builderReturnsLifecycleHandle() throws Exception {
    ServerLifecycle runtime =
        ServerBuilder.http().host("127.0.0.1").port(0).options(ServerOptions.defaults().withGracefulStopDelay(Duration.ZERO))
            .context("/", ServerLifecycleTest::respond).build();
    Assertions.assertFalse(runtime.isRunning());
    Assertions.assertNotNull(runtime.address());
    try {
      runtime.start();
      Assertions.assertTrue(runtime.isRunning());
      String response = get(runtime.address().getPort());
      Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), response);
      Assertions.assertTrue(response.endsWith("hello"), response);
    } finally {
      runtime.stop(Duration.ZERO);
    }
    Assertions.assertFalse(runtime.isRunning());
    runtime.awaitTermination();
  }

  @Test
  public void closeStopsLegacyFactoryServer() throws Exception {
    ServerLifecycle runtime;
    try (ServerLifecycle created = ServerBuilder.http().address(new InetSocketAddress("127.0.0.1", 0))
        .context("/", ServerLifecycleTest::respond).build()) {
      runtime = created;
      runtime.start();
      Assertions.assertTrue(runtime.isRunning());
      Assertions.assertTrue(get(runtime.address().getPort()).contains("hello"));
    }
    Assertions.assertFalse(runtime.isRunning());
    runtime.awaitTermination();
  }

  @Test
  public void legacyFactoryIsAlsoARuntime() throws Exception {
    AbstractHttpServer server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    Assertions.assertTrue(server instanceof ServerLifecycle);
    server.createContext("/", ServerLifecycleTest::respond);
    server.start();
    Assertions.assertTrue(server.isRunning());
    server.stop();
    server.awaitTermination();
    Assertions.assertFalse(server.isRunning());
  }

  @Test
  public void httpsBuilderRequiresConfigurator() {
    Assertions.assertThrows(IllegalStateException.class, () -> ServerBuilder.https().build());
  }

}
