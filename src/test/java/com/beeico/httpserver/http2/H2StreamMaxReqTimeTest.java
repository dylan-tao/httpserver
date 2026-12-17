package com.beeico.httpserver.http2;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.ServerBuilder;
import com.beeico.httpserver.api.ServerConfig;
import com.beeico.httpserver.api.ServerRuntime;

/**
 * maxReqTime is documented as a bound on REQUEST processing time. On h1 one
 * connection is one request, so the connection's activity clock is enough. On h2
 * that clock moves with every frame: a peer that keeps sending PINGs (or window
 * updates, or a dribble of DATA) while one stream sits parked in a handler kept
 * that stream - and the connection, and its worker - alive past the limit
 * indefinitely. Only the stream's own age can see it.
 */
public class H2StreamMaxReqTimeTest {

  @Test
  public void stalledStreamIsReclaimedWhileThePeerKeepsTheConnectionActive() throws Exception {
    if (!"true".equals(System.getProperty("com.beeico.httpserver.http2OverNonSSL"))) {
      throw new SkipException("com.beeico.httpserver.http2OverNonSSL is not enabled");
    }
    Properties props = new Properties();
    props.setProperty("maxReqTime", "1");
    props.setProperty("clockTick", "200");
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ServerRuntime server = ServerBuilder.http().port(0).config(ServerConfig.from(props)).context("/hang", exchange -> {
      entered.countDown();
      try {
        release.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      exchange.sendResponseHeaders(200, -1);
    }).build();
    server.start();
    try (var client = new H2Client(server.address().getPort())) {
      int stream = client.sendRequest("GET", "/hang", true);
      Assert.assertTrue(entered.await(5, TimeUnit.SECONDS), "the held stream never started");

      // a PING every 300ms keeps the CONNECTION clock permanently fresh: the old
      // check never saw this request as overdue, so nothing was ever reclaimed
      boolean reclaimed = false;
      long until = System.currentTimeMillis() + 8000;
      while (!reclaimed && System.currentTimeMillis() < until) {
        client.writeRawFrame(H2Client.TYPE_PING, 0, 0, new byte[8]);
        reclaimed = client.awaitConnectionTeardown(400);
      }
      Assert.assertTrue(reclaimed,
          "a stream past maxReqTime must be reclaimed even while the peer keeps the connection active (stream " + stream
              + " is still parked)");
    } finally {
      release.countDown();
      server.close();
    }
  }

}
