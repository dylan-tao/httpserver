package com.beeico.bixi;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.HttpServer;
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerOptions;
import com.beeico.bixi.api.ServerLifecycle;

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
    Assert.assertFalse(runtime.isRunning());
    Assert.assertNotNull(runtime.address());
    try {
      runtime.start();
      Assert.assertTrue(runtime.isRunning());
      String response = get(runtime.address().getPort());
      Assert.assertTrue(response.startsWith("HTTP/1.1 200"), response);
      Assert.assertTrue(response.endsWith("hello"), response);
    } finally {
      runtime.stop(Duration.ZERO);
    }
    Assert.assertFalse(runtime.isRunning());
    runtime.awaitTermination();
  }

  @Test
  public void closeStopsLegacyFactoryServer() throws Exception {
    ServerLifecycle runtime;
    try (ServerLifecycle created = ServerBuilder.http().address(new InetSocketAddress("127.0.0.1", 0))
        .context("/", ServerLifecycleTest::respond).build()) {
      runtime = created;
      runtime.start();
      Assert.assertTrue(runtime.isRunning());
      Assert.assertTrue(get(runtime.address().getPort()).contains("hello"));
    }
    Assert.assertFalse(runtime.isRunning());
    runtime.awaitTermination();
  }

  @Test
  public void legacyFactoryIsAlsoARuntime() throws Exception {
    HttpServer server = com.beeico.bixi.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    Assert.assertTrue(server instanceof ServerLifecycle);
    server.createContext("/", ServerLifecycleTest::respond);
    server.start();
    Assert.assertTrue(((ServerLifecycle) server).isRunning());
    server.stop();
    ((ServerLifecycle) server).awaitTermination();
    Assert.assertFalse(((ServerLifecycle) server).isRunning());
  }

  @Test
  public void httpsBuilderRequiresConfigurator() {
    Assert.expectThrows(IllegalStateException.class, () -> ServerBuilder.https().build());
  }

}
