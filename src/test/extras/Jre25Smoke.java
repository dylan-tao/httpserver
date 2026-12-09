import robaho.net.httpserver.api.HttpExchange;
import robaho.net.httpserver.api.ServerBuilder;
import robaho.net.httpserver.api.ServerRuntime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Application-side smoke main used by the JRE25 verification script. It lives
 * in the test tree on purpose: the core jar is a library with no main method.
 */
public class Jre25Smoke {

  public static void main(String[] args) throws Exception {
    if (Runtime.version().feature() != 25) {
      throw new AssertionError("expected Java 25 runtime, got " + Runtime.version());
    }
    if (ModuleLayer.boot().findModule("jdk.httpserver").isPresent()) {
      throw new AssertionError("jdk.httpserver must be absent from the minimal JRE25 image");
    }

    ServerRuntime runtime = ServerBuilder.http()
        .address(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
        .context("/", Jre25Smoke::handle)
        .build();
    try {
      if (runtime.isRunning()) {
        throw new AssertionError("server must not be running before start");
      }
      runtime.start();
      if (!runtime.isRunning()) {
        throw new AssertionError("server must be running after start");
      }

      String response = get(runtime.address().getPort());
      if (!response.startsWith("HTTP/1.1 200") || !response.endsWith("jre25-ok")) {
        throw new AssertionError("unexpected response: " + response);
      }
      System.out.println("JRE25_OK " + Runtime.version());
    } finally {
      runtime.stop(Duration.ZERO);
      runtime.awaitTermination();
    }
    if (runtime.isRunning()) {
      throw new AssertionError("server must be stopped");
    }
  }

  private static String get(int port) throws IOException {
    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
      socket.setSoTimeout(5000);
      socket.getOutputStream()
          .write("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
      socket.getOutputStream().flush();
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int n;
      while ((n = socket.getInputStream().read(buffer)) >= 0) {
        out.write(buffer, 0, n);
      }
      return out.toString(StandardCharsets.UTF_8);
    }
  }

  private static void handle(HttpExchange exchange) throws IOException {
    byte[] body = "jre25-ok".getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(200, body.length);
    try (var os = exchange.getResponseBody()) {
      os.write(body);
    }
  }
}
