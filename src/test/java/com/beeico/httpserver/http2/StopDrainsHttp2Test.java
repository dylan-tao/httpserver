package com.beeico.httpserver.http2;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ServerBuilder;
import com.beeico.httpserver.api.ServerRuntime;

/**
 * The graceful-stop drain window must still dispatch work. The private
 * DefaultExecutor used to be shut down BEFORE the wait loop, and every h2
 * stream is dispatched through it: a stream opened during the drain threw
 * RejectedExecutionException into its connection's reader loop, which tore
 * down the connection and every other in-flight stream on it.
 */
public class StopDrainsHttp2Test {

  @Test
  public void newStreamDuringGracefulDrainIsServed() throws Exception {
    if (!"true".equals(System.getProperty("com.beeico.httpserver.http2OverNonSSL"))) {
      throw new SkipException("com.beeico.httpserver.http2OverNonSSL is not enabled");
    }
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ServerRuntime server = ServerBuilder.http().port(0).context("/hold", exchange -> {
      entered.countDown();
      try {
        release.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      exchange.sendResponseHeaders(200, -1);
    }).context("/echo", exchange -> {
      exchange.sendResponseHeaders(200, 2);
      try (var os = exchange.getResponseBody()) {
        os.write("ok".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      }
    }).build();
    server.start();

    // a generous window costs no wall-clock time: stopMillis() leaves the
    // drain loop as soon as the held stream is released. it must stay
    // generous though - a stream that arrives AFTER the window ends is
    // correctly refused, and a short window made this test race its own
    // connection sweep on a loaded JVM
    Thread stopping = new Thread(() -> server.stop(Duration.ofSeconds(30)));
    try (var client = new H2Client(server.address().getPort())) {
      client.sendRequest("GET", "/hold", true);
      Assert.assertTrue(entered.await(5, TimeUnit.SECONDS), "the held stream never started");
      stopping.start();

      // opened inside the drain window, on the SAME connection
      int stream = client.sendRequest("GET", "/echo", true);
      var response = client.awaitResponse(stream);
      Assert.assertEquals(response.status(), 200,
          "a stream arriving during the graceful drain must still be served, not kill the connection");

      release.countDown();
      stopping.join(10000);
      Assert.assertFalse(stopping.isAlive(), "stop() must return once the drain window ends");
    } finally {
      release.countDown();
    }
  }

}
