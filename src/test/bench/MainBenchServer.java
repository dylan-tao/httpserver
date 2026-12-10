import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.Executors;

/**
 * Benchmark server for the main branch. It uses only the JDK HttpServer API
 * exposed by main's HttpServerProvider, so the same load can drive both
 * builds. Compile it against main's target/classes.
 */
public class MainBenchServer {

  static void main(String[] args) throws Exception {
    int port = args.length > 0 ? Integer.parseInt(args[0]) : 18080;
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 1024);
    server.createContext("/hello", exchange -> {
      byte[] body = new byte[128];
      Arrays.fill(body, (byte) 'h');
      exchange.getResponseHeaders().set("Content-Type", "text/plain");
      exchange.sendResponseHeaders(200, body.length);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write(body);
      }
    });
    server.createContext("/bulk64k", exchange -> {
      byte[] body = new byte[64 * 1024];
      Arrays.fill(body, (byte) 'b');
      exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
      exchange.sendResponseHeaders(200, body.length);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write(body);
      }
    });
    server.createContext("/__shutdown", exchange -> {
      byte[] body = "bye".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, body.length);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write(body);
      }
      new Thread(() -> {
        try {
          Thread.sleep(200);
        } catch (InterruptedException ignored) {
          Thread.currentThread().interrupt();
        }
        System.exit(0);
      }).start();
    });
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    System.out.println("MainBenchServer listening on 127.0.0.1:" + port);
    synchronized (MainBenchServer.class) {
      while (true) {
        try {
          MainBenchServer.class.wait();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }
}
