package com.beeico.httpserver;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.HttpServer;

/**
 * regression for the in-flight exchange counter behind stop(delay)
 * (audit P1-10): the counter is the ONLY thing that keeps a graceful stop
 * from sweeping a connection whose handler is still running, and the only
 * thing that lets an idle stop return early instead of sleeping the whole
 * delay. both halves are pinned here because the counter was swapped from a
 * single AtomicInteger to a striped adder: a missing increment silently
 * truncates responses under load, a missing decrement silently turns every
 * stop(delay) into a full-delay wait.
 */
public class ActiveExchangeDrainTest {

  private HttpServer server;

  private CountDownLatch release;

  @BeforeMethod
  public void setUp() throws IOException {
    release = new CountDownLatch(1);
    server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/hold", exchange -> {
      try {
        if (!release.await(10, TimeUnit.SECONDS)) {
          throw new IOException("test never released the handler");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("released the wait with an interrupt", e);
      }
      exchange.sendResponseHeaders(200, 3);
      try (var os = exchange.getResponseBody()) {
        os.write("fin".getBytes(StandardCharsets.US_ASCII));
      }
    });
    server.createContext("/quick", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(StandardCharsets.US_ASCII));
      }
    });
    server.start();
  }

  @AfterMethod
  public void tearDown() {
    if (server != null) {
      release.countDown();
      server.stop(0);
    }
  }

  /**
   * an exchange inside the filter chain is in-flight work: stop() must wait
   * for it and the response must arrive whole, then return without burning
   * the rest of the delay
   */
  @Test
  public void stopWaitsForAnExchangeInsideTheHandler() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(20000);
      OutputStream out = socket.getOutputStream();
      out.write("GET /hold HTTP/1.1\r\nHost: a.b\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      // the handler is parked on the latch: only the counter can see it
      Thread.sleep(400);
      Thread releaser = new Thread(() -> {
        try {
          Thread.sleep(700);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
        release.countDown();
      });
      releaser.setDaemon(true);
      releaser.start();
      long start = System.currentTimeMillis();
      server.stop(6);
      long elapsed = System.currentTimeMillis() - start;
      Assert.assertTrue(elapsed >= 300,
          "stop(6) returned before the in-flight exchange finished (" + elapsed + "ms) - the increment was lost");
      Assert.assertTrue(elapsed < 5500,
          "stop(6) slept its full delay after the exchange completed (" + elapsed + "ms) - the counter never reached zero");
      String response = readAll(socket.getInputStream());
      Assert.assertTrue(response.endsWith("fin"), "the drained response was truncated: " + response);
      Assert.assertTrue(response.contains("200"), "the drained response lost its status line: " + response);
    }
  }

  /**
   * the mirror case: once a completed exchange releases its count, the next
   * stop must take the early exit rather than wait out the delay
   */
  @Test
  public void stopIsStillFastAfterAnExchangeCompletes() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", server.getAddress().getPort())) {
      socket.setSoTimeout(20000);
      OutputStream out = socket.getOutputStream();
      out.write("GET /quick HTTP/1.1\r\nHost: a.b\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      Assert.assertTrue(readAll(socket.getInputStream()).endsWith("ok"));
    }
    // let the decrement land (it runs on the connection's virtual thread,
    // after the response bytes were already observable to the client)
    Thread.sleep(300);
    long start = System.currentTimeMillis();
    server.stop(4);
    long elapsed = System.currentTimeMillis() - start;
    Assert.assertTrue(elapsed < 3500, "stop(4) waited out the delay after an exchange completed (" + elapsed + "ms)");
  }

  private static String readAll(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    byte[] chunk = new byte[4096];
    int n;
    while ((n = in.read(chunk)) > 0) {
      buf.write(chunk, 0, n);
    }
    return buf.toString(StandardCharsets.ISO_8859_1);
  }

}
