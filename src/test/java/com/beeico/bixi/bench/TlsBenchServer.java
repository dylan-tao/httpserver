package com.beeico.bixi.bench;

import com.beeico.bixi.api.AbstractHttpsServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.Executors;

/**
 * TLS arm of the bench harness (candidate-2 project check: TLS record
 * coalescing). same endpoint shapes as BenchServer, served over HTTPS
 * ({@code -Dbeeico.bixi.http2.overSslEnabled=true} enables ALPN h2; the
 * validation driver sets it), so the same scenarios run against the TLS
 * write path where writev does not apply and every flush is one TLS
 * record + one socket write.
 * <p>
 * usage: TlsBenchServer &lt;port&gt; — keystore from the test tree's
 * SimpleSSLContext (testkeys).
 */
public class TlsBenchServer {

  static void main(String[] args) throws Exception {
    int port = args.length > 0 ? Integer.parseInt(args[0]) : 18443;
    var ctx = new com.beeico.bixi.testutil.SimpleSSLContext().get();
    AbstractHttpsServer server = com.beeico.bixi.TestServers.createHttps(new InetSocketAddress("127.0.0.1", port), 1024);
    server.setHttpsConfigurator(new com.beeico.bixi.api.HttpsConfigurator(ctx) {

      @Override
      public void configure(com.beeico.bixi.api.AbstractHttpsParameters params) {
        // defaults: the bench cares about the write path, not the
        // handshake parameters (same shape as SSLSessionTest)
        super.configure(params);
      }

    });
    server.createContext("/hello", ex -> {
      byte[] body = new byte[128];
      Arrays.fill(body, (byte) 'h');
      ex.getResponseHeaders().set("Content-Type", "text/plain");
      ex.sendResponseHeaders(200, body.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(body);
      }
    });
    server.createContext("/bulk64k", ex -> {
      byte[] body = new byte[64 * 1024];
      Arrays.fill(body, (byte) 'b');
      ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
      ex.sendResponseHeaders(200, body.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(body);
      }
    });
    server.createContext("/bulkx16", ex -> {
      byte[] chunk = new byte[64 * 1024];
      Arrays.fill(chunk, (byte) 'c');
      ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
      ex.sendResponseHeaders(200, 16L * chunk.length);
      try (OutputStream os = ex.getResponseBody()) {
        for (int i = 0; i < 16; i++)
          os.write(chunk);
      }
    });
    server.createContext("/echo", ex -> {
      long n;
      try (var in = ex.getRequestBody()) {
        n = in.transferTo(OutputStream.nullOutputStream());
      }
      byte[] body = ("ok " + n).getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders(200, body.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(body);
      }
    });
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    System.out.println("TlsBenchServer listening on https://127.0.0.1:" + port);
    synchronized (TlsBenchServer.class) {
      while (true) {
        try {
          TlsBenchServer.class.wait();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

}
