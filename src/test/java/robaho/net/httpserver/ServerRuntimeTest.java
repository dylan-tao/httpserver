package robaho.net.httpserver;

import robaho.net.httpserver.api.HttpExchange;
import robaho.net.httpserver.api.HttpServer;
import robaho.net.httpserver.api.ServerBuilder;
import robaho.net.httpserver.api.ServerOptions;
import robaho.net.httpserver.api.ServerRuntime;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Verifies that the core artifact exposes lifecycle without an executable entry point. */
public class ServerRuntimeTest {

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
    ServerRuntime runtime =
        ServerBuilder.http().host("127.0.0.1").port(0).options(ServerOptions.defaults().withGracefulStopDelay(Duration.ZERO))
            .context("/", ServerRuntimeTest::respond).build();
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
    ServerRuntime runtime;
    try (ServerRuntime created =
        ServerBuilder.http().address(new InetSocketAddress("127.0.0.1", 0)).context("/", ServerRuntimeTest::respond).build()) {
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
    HttpServer server = robaho.net.httpserver.TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    Assert.assertTrue(server instanceof ServerRuntime);
    server.createContext("/", ServerRuntimeTest::respond);
    server.start();
    Assert.assertTrue(((ServerRuntime) server).isRunning());
    server.stop();
    ((ServerRuntime) server).awaitTermination();
    Assert.assertFalse(((ServerRuntime) server).isRunning());
  }

  @Test
  public void httpsBuilderRequiresConfigurator() {
    Assert.expectThrows(IllegalStateException.class, () -> ServerBuilder.https().build());
  }

}
