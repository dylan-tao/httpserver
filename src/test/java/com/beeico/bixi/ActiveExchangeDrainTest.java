package com.beeico.bixi;

import com.beeico.bixi.api.AbstractHttpServer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * regression for the in-flight exchange counter behind stop(delay): the
 * counter is the ONLY thing that keeps a graceful stop
 * from sweeping a connection whose handler is still running, and the only
 * thing that lets an idle stop return early instead of sleeping the whole
 * delay. both halves are pinned because a missing increment silently truncates
 * responses under load and a missing decrement silently turns every
 * stop(delay) into a full-delay wait - consequences no response-level test
 * reproduces reliably.
 * <p>
 * the counter itself is read through {@code ServerImpl.activeExchangeCount()}
 * and the states are waited for (handler parked, count reached) instead of
 * slept for, per the repo rule of waiting on observable state; the elapsed-time
 * bounds stay because the drain behavior is what they assert.
 */
public class ActiveExchangeDrainTest {

  private AbstractHttpServer server;

  private CountDownLatch release;

  /** set by the /hold handler the moment it is parked: the drain window is only observable through it */
  private volatile boolean handlerParked;

  @BeforeEach
  public void setUp() throws IOException {
    release = new CountDownLatch(1);
    handlerParked = false;
    server = TestServers.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/hold", exchange -> {
      handlerParked = true;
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

  @AfterEach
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
      // wait for the handler to actually be parked on the latch, not for an
      // arbitrary settle window: until this flips, the exchange has not reached
      // the counter and stop() would legitimately return at once
      long deadline = System.currentTimeMillis() + 10000;
      while (!handlerParked && System.currentTimeMillis() < deadline) {
        Thread.sleep(10);
      }
      Assertions.assertTrue(handlerParked, "the request never reached the handler");
      Assertions.assertTrue(awaitCounter(1, 5000), "the parked exchange is not counted as in-flight - the increment is lost");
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
      Assertions.assertTrue(elapsed >= 300,
          "stop(6) returned before the in-flight exchange finished (" + elapsed + "ms) - the increment was lost");
      Assertions.assertTrue(elapsed < 5500,
          "stop(6) slept its full delay after the exchange completed (" + elapsed + "ms) - the counter never reached zero");
      String response = readAll(socket.getInputStream());
      Assertions.assertTrue(response.endsWith("fin"), "the drained response was truncated: " + response);
      Assertions.assertTrue(response.contains("200"), "the drained response lost its status line: " + response);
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
      Assertions.assertTrue(readAll(socket.getInputStream()).endsWith("ok"));
    }
    // the decrement lands on the connection's virtual thread after the response
    // bytes were already observable to the client: wait for it to be visible
    // rather than guessing a settle time, otherwise stop() has no reason to
    // take the early exit yet
    Assertions.assertTrue(awaitCounter(0, 5000), "the completed exchange never released its count");
    long start = System.currentTimeMillis();
    server.stop(4);
    long elapsed = System.currentTimeMillis() - start;
    Assertions.assertTrue(elapsed < 3500, "stop(4) waited out the delay after an exchange completed (" + elapsed + "ms)");
  }

  /** poll the in-flight counter until it reads {@code expected}, or report the timeout */
  private boolean awaitCounter(long expected, long millis) throws InterruptedException {
    ServerImpl impl = ((ServerFacadeImpl) server).server;
    long deadline = System.currentTimeMillis() + millis;
    while (System.currentTimeMillis() < deadline) {
      if (impl.activeExchangeCount() == expected) {
        return true;
      }
      Thread.sleep(10);
    }
    return impl.activeExchangeCount() == expected;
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
