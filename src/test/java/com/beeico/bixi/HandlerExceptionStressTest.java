package com.beeico.bixi;

import org.junit.jupiter.api.Timeout;

import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerLifecycle;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stress: handler exceptions (RuntimeException, IOException, and a throw after
 * a committed response) must never leak a connection or hang a client, even
 * under concurrent traffic on the same server.
 */
public class HandlerExceptionStressTest {

  @Test
  @Timeout(value = 60_000, unit = TimeUnit.MILLISECONDS)
  public void handlerFailuresUnderConcurrentLoadDoNotLeakOrHang() throws Exception {
    ServerLifecycle server = ServerBuilder.http().port(0).context("/boom", ex -> {
      throw new IllegalStateException("boom");
    }).context("/boom-io", ex -> {
      throw new IOException("boom io");
    }).context("/after", ex -> {
      ex.sendResponseHeaders(200, 2);
      ex.getResponseBody().write("ok".getBytes(StandardCharsets.US_ASCII));
      throw new IllegalStateException("late");
    }).build();
    server.start();
    try {
      int threads = 16;
      int iterations = 40;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      AtomicInteger ok = new AtomicInteger();
      AtomicInteger failures = new AtomicInteger();
      CountDownLatch done = new CountDownLatch(threads);
      String[] paths = {"/boom", "/boom-io", "/after"};
      String[] expected = {"500", "500", "200"};
      for (int t = 0; t < threads; t++) {
        int tid = t;
        pool.execute(() -> {
          try {
            for (int i = 0; i < iterations; i++) {
              int idx = (tid + i) % 3;
              try (Socket s = new Socket("127.0.0.1", server.address().getPort())) {
                s.setSoTimeout(5000);
                String req = "GET " + paths[idx] + " HTTP/1.1\r\nHost: localhost\r\nConnection: keep-alive\r\n\r\n";
                s.getOutputStream().write(req.getBytes(StandardCharsets.ISO_8859_1));
                s.getOutputStream().flush();
                String response = new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                if (response.startsWith("HTTP/1.1 " + expected[idx])) {
                  ok.incrementAndGet();
                } else {
                  failures.incrementAndGet();
                }
              } catch (IOException e) {
                failures.incrementAndGet();
              }
            }
          } finally {
            done.countDown();
          }
        });
      }
      Assertions.assertTrue(done.await(40, TimeUnit.SECONDS), "stress clients must finish in time");
      pool.shutdownNow();
      Assertions.assertEquals(failures.get(), 0, "every exchange must end with its expected status and no hang");
      Assertions.assertEquals(ok.get(), threads * iterations);
      ServerFacadeImpl impl = (ServerFacadeImpl) server;
      long deadline = System.currentTimeMillis() + 5000;
      while (impl.server.connectionCount().get() > 0 && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
      Assertions.assertEquals(impl.server.connectionCount().get(), 0, "failed exchanges must not leak connections");
    } finally {
      server.stop();
    }
  }

}
