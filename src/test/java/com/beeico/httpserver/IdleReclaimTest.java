package com.beeico.httpserver;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.testng.Assert;
import org.testng.annotations.Test;
import com.beeico.httpserver.api.HttpExchange;
import com.beeico.httpserver.api.HttpHandler;
import com.beeico.httpserver.api.IdleReclaimReport;
import com.beeico.httpserver.api.Reclaimable;
import com.beeico.httpserver.api.ServerBuilder;
import com.beeico.httpserver.api.ServerConfig;
import com.beeico.httpserver.api.ServerListener;
import com.beeico.httpserver.api.ServerOptions;

/**
 * the deep-idle pass is a one-shot, not a timer: it is queued when a server goes
 * quiet, runs once at the end of the window, and stays gone until traffic returns
 * and leaves again. the contract this pins down is the arm/disarm pair - a pass that
 * never fires on a busy server (otherwise the reclaim becomes a periodic stall
 * source) and a pass that fires exactly once on an idle one (otherwise it is a timer
 * that outlives its purpose) - plus the report a listener is handed.
 */
public class IdleReclaimTest {

  private static final int SWEPT = 3;

  /** stands in for ProxyHandler: reports how many times the idle pass reached it */
  private static final class Pool implements HttpHandler, Reclaimable {

    final AtomicInteger sweeps = new AtomicInteger();

    @Override
    public int reclaimIdle() {
      sweeps.incrementAndGet();
      return SWEPT;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, body.length);
      try (var out = exchange.getResponseBody()) {
        out.write(body);
      }
    }

  }

  private static final class Probe implements ServerListener {

    final AtomicInteger queued = new AtomicInteger();

    final CountDownLatch queuedOnce = new CountDownLatch(1);

    final CountDownLatch reclaimed = new CountDownLatch(1);

    final AtomicReference<IdleReclaimReport> report = new AtomicReference<>();

    @Override
    public void idleQueued(long quietMillis) {
      queued.incrementAndGet();
      queuedOnce.countDown();
    }

    @Override
    public void idleReclaimed(IdleReclaimReport idleReport) {
      report.set(idleReport);
      reclaimed.countDown();
    }

  }

  private static ServerConfig config(String quietSecs) {
    Properties props = new Properties();
    props.setProperty("idleReclaimQuiet", quietSecs);
    return ServerConfig.from(props);
  }

  @Test
  public void quietWindowRunsOnePassThatSweepsReclaimableHandlers() throws Exception {
    Pool pool = new Pool();
    Probe probe = new Probe();
    var server = ServerBuilder.http().port(0).config(config("1")).listener(probe).context("/", pool).build();
    server.start();
    try {
      get(server, "/");
      Assert.assertTrue(probe.reclaimed.await(15, TimeUnit.SECONDS), "the idle pass never ran once the server went quiet");
      Assert.assertEquals(probe.queued.get(), 1, "arming queued more than one pass for a single idle entry");
      Assert.assertEquals(pool.sweeps.get(), 1, "the pass did not reach the registered Reclaimable handler");
      IdleReclaimReport report = probe.report.get();
      Assert.assertTrue(report.quietMillis() >= 1000, "the pass ran before the window elapsed: " + report.quietMillis());
      Assert.assertEquals(report.handlersSwept(), 1);
      Assert.assertEquals(report.handlerResources(), SWEPT, "the report dropped what the handler returned");
      Assert.assertEquals(report.connectionsQuiet(), 0, "the closed client connection is still counted");
      // the whole point of one-shot: another window of silence reclaims nothing new
      Thread.sleep(3000);
      Assert.assertEquals(probe.queued.get(), 1, "a dormant server keeps re-arming the pass");
      Assert.assertEquals(pool.sweeps.get(), 1, "the reclaim pass runs periodically instead of once");
    } finally {
      server.stop();
    }
  }

  /**
   * the negative half, with its own positive control: traffic that keeps arriving
   * inside the window must never let the pass through, and the same server must
   * still run it once the traffic actually stops
   */
  @Test
  public void steadyTrafficPostponesThePassUntilItStops() throws Exception {
    Pool pool = new Pool();
    Probe probe = new Probe();
    var server = ServerBuilder.http().port(0).config(config("3")).listener(probe).context("/", pool).build();
    server.start();
    try {
      long burstUntil = System.currentTimeMillis() + 2000;
      while (System.currentTimeMillis() < burstUntil) {
        get(server, "/");
        Thread.sleep(150);
      }
      Assert.assertEquals(pool.sweeps.get(), 0, "the reclaim pass ran while requests were still arriving");
      Assert.assertTrue(probe.reclaimed.await(15, TimeUnit.SECONDS), "the pass never ran once the traffic stopped");
      Assert.assertEquals(pool.sweeps.get(), 1);
      Assert.assertTrue(probe.report.get().quietMillis() >= 3000,
          "the window restarts at the last request, not at the first arm");
    } finally {
      server.stop();
    }
  }

  /** a pass queued against a server that is stopping must not outlive it */
  @Test
  public void stoppingDropsThePendingPass() throws Exception {
    Pool pool = new Pool();
    Probe probe = new Probe();
    HttpServerImpl server =
        new HttpServerImpl(new InetSocketAddress("127.0.0.1", 0), 0, ServerOptions.defaults(), config("30"), probe);
    server.createContext("/", pool);
    server.start();
    int port = server.getAddress().getPort();
    try {
      try (Socket client = new Socket("127.0.0.1", port)) {
        client.setSoTimeout(10_000);
        client.getOutputStream()
            .write("GET / HTTP/1.1\r\nHost: a.b\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        client.getOutputStream().flush();
        readAll(client.getInputStream());
      }
      Assert.assertTrue(awaitTrue(() -> server.server.idlePassQueued(), 5000), "the last connection closing queued no pass");
      server.stop(0);
      Assert.assertFalse(server.server.idlePassQueued(), "stop left a reclaim pass queued on a stopped server");
      Assert.assertEquals(pool.sweeps.get(), 0, "a stopped server ran its reclaim pass");
    } finally {
      server.stop(0);
    }
  }

  /** the arm happens on the server's own close path, after the client already saw EOF */
  private static boolean awaitTrue(java.util.function.BooleanSupplier probe, long millis) throws InterruptedException {
    long deadline = System.currentTimeMillis() + millis;
    while (System.currentTimeMillis() < deadline) {
      if (probe.getAsBoolean()) {
        return true;
      }
      Thread.sleep(20);
    }
    return probe.getAsBoolean();
  }

  private static void get(com.beeico.httpserver.api.ServerRuntime server, String path) throws IOException {
    int port = ((InetSocketAddress) server.address()).getPort();
    try (Socket client = new Socket("127.0.0.1", port)) {
      client.setSoTimeout(10_000);
      client.getOutputStream()
          .write(("GET " + path + " HTTP/1.1\r\nHost: a.b\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
      client.getOutputStream().flush();
      readAll(client.getInputStream());
    }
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
