package com.beeico.bixi;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.HttpHandler;
import com.beeico.bixi.api.IdleReclaimReport;
import com.beeico.bixi.api.Reclaimable;
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerListener;
import com.beeico.bixi.api.ServerOptions;
import org.junit.jupiter.api.Assertions;
import org.opentest4j.TestAbortedException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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

  /** enough dead heap to clear the pass's own floor on a default-sized test JVM */
  private static final int GATE_MILLIONS = 120;

  /** stands in for ProxyHandler: reports how many times the idle pass reached it */
  private static final class Pool implements HttpHandler, Reclaimable {

    final AtomicInteger sweeps = new AtomicInteger();

    @Override
    public int reclaimIdle(ServerConfig config) {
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

  private static ServerConfig config(String quiet) {
    Properties props = new Properties();
    props.setProperty("idleReclaim.quietDuration", quiet);
    return ServerConfig.from(props);
  }

  private static ServerConfig configWithoutGc(String quiet) {
    Properties props = new Properties();
    props.setProperty("idleReclaim.quietDuration", quiet);
    props.setProperty("idleReclaim.gcEnabled", "false");
    return ServerConfig.from(props);
  }

  /** a deep-idle pass that is allowed to spend a pause buying committed heap back */
  private static ServerConfig budgeted(String quiet, String pause) {
    Properties props = new Properties();
    props.setProperty("idleReclaim.quietDuration", quiet);
    props.setProperty("idleReclaim.gcEnabled", "true");
    props.setProperty("idleReclaim.gcPauseDuration", pause);
    return ServerConfig.from(props);
  }

  /**
   * the same, with the growth floor lowered to nothing: the question these tests ask is
   * whether the pass was quiet, and a size gate in the way would answer a different one
   */
  private static ServerConfig floorless(String quiet, String pause) {
    Properties props = new Properties();
    props.setProperty("idleReclaim.quietDuration", quiet);
    props.setProperty("idleReclaim.gcEnabled", "true");
    props.setProperty("idleReclaim.gcPauseDuration", pause);
    props.setProperty("idleReclaim.minReturnSize", "0b");
    return ServerConfig.from(props);
  }

  /**
   * runs first: the give-up latch is process-wide, so the assertion that a server with the heap
   * step explicitly switched off never collects is only worth anything before another test has
   * measured anything
   */
  @Test
  public void quietWindowRunsOnePassThatSweepsReclaimableHandlers() throws Exception {
    strandHeap();
    Pool pool = new Pool();
    Probe probe = new Probe();
    var server = ServerBuilder.http().port(0).config(configWithoutGc("1s")).listener(probe).context("/", pool).build();
    server.start();
    try {
      get(server, "/");
      Assertions.assertTrue(probe.reclaimed.await(15, TimeUnit.SECONDS), "the idle pass never ran once the server went quiet");
      Assertions.assertEquals(probe.queued.get(), 1, "arming queued more than one pass for a single idle entry");
      Assertions.assertEquals(pool.sweeps.get(), 1, "the pass did not reach the registered Reclaimable handler");
      IdleReclaimReport report = probe.report.get();
      Assertions.assertTrue(report.quietMillis() >= 1000, "the pass ran before the window elapsed: " + report.quietMillis());
      Assertions.assertEquals(report.handlersSwept(), 1);
      Assertions.assertEquals(report.handlerResources(), SWEPT, "the report dropped what the handler returned");
      Assertions.assertEquals(report.connectionsQuiet(), 0, "the closed client connection is still counted");
      Assertions.assertNull(report.heap(),
          "a server with the heap step switched off must never be able to make the JVM collect");
      // the whole point of one-shot: another window of silence reclaims nothing new
      Thread.sleep(3000);
      Assertions.assertEquals(probe.queued.get(), 1, "a dormant server keeps re-arming the pass");
      Assertions.assertEquals(pool.sweeps.get(), 1, "the reclaim pass runs periodically instead of once");
    } finally {
      server.stop();
    }
  }

  /**
   * the wiring between a configured budget and the report: a server that never names a
   * pause ceiling must never make the JVM collect, and one that does must reach the heap
   * step after the sweeps, so the collection sees what this pass made unreachable
   */
  @Test
  public void abudgetedPassReachesTheHeapStep() throws Exception {
    if (!heapStepIsDrivenHere()) {
      throw new TestAbortedException("this JVM runs no G1 or ignores explicit collections: the heap step gives up by design");
    }
    strandHeap();
    Pool pool = new Pool();
    Probe probe = new Probe();
    var server = ServerBuilder.http().port(0).config(budgeted("1s", "60s")).listener(probe).context("/", pool).build();
    server.start();
    try {
      get(server, "/");
      Assertions.assertTrue(probe.reclaimed.await(15, TimeUnit.SECONDS), "the idle pass never ran once the server went quiet");
      IdleReclaimReport report = probe.report.get();
      Assertions.assertEquals(report.handlersSwept(), 1, "the heap step displaced the handler sweep");
      Assertions.assertEquals(report.handlerResources(), SWEPT);
      IdleReclaimReport.Heap heap = report.heap();
      Assertions.assertNotNull(heap, "a stranded committed heap and a pause budget on file, yet the pass reported no heap");
      Assertions.assertTrue(heap.pauseMillis() >= 0);
      Assertions.assertTrue(heap.committedBeforeMb() >= heap.committedAfterMb(),
          "a collection cannot commit more heap than it started with: " + heap);
    } finally {
      server.stop();
    }
  }

  /**
   * the switch owns the feature, and the configuration layer is where that is settled: a pause
   * ceiling written behind a gc switch that is explicitly off is refused rather than built and then
   * quietly never consulted. The runtime half - a server with that switch off never reaches the heap
   * step - is what {@link #quietWindowRunsOnePassThatSweepsReclaimableHandlers()} asserts.
   */
  @Test
  public void aCeilingWithoutTheSwitchIsRefused() {
    Properties props = new Properties();
    props.setProperty("idleReclaim.quietDuration", "1s");
    props.setProperty("idleReclaim.gcEnabled", "false");
    props.setProperty("idleReclaim.gcPauseDuration", "60s");
    List<String> bad = ServerConfig.from(props).violations();
    Assertions.assertEquals(bad.size(), 1, "only the gate should be refused: " + bad);
    Assertions.assertTrue(bad.getFirst().startsWith("beeico.bixi.idleReclaim.gcPauseDuration"), bad.getFirst());
    Assertions.assertTrue(bad.getFirst().contains("beeico.bixi.idleReclaim.gcEnabled"), bad.getFirst());
  }

  /** {@code idleReclaim.enabled=false} removes the whole pass: no arm, no sweep, no report */
  @Test
  public void disablingTheReclaimQueuesNothing() throws Exception {
    Properties props = new Properties();
    props.setProperty("idleReclaim.enabled", "false");
    Pool pool = new Pool();
    Probe probe = new Probe();
    var server = ServerBuilder.http().port(0).config(ServerConfig.from(props)).listener(probe).context("/", pool).build();
    server.start();
    try {
      get(server, "/");
      Thread.sleep(4000);
      Assertions.assertEquals(probe.queued.get(), 0, "a disabled reclaim still queued a pass");
      Assertions.assertEquals(pool.sweeps.get(), 0, "a disabled reclaim still swept the handler");
    } finally {
      server.stop();
    }
  }

  /** stands in for a handler whose sweep is slow enough for traffic to arrive inside it */
  private static final class BusySweep implements HttpHandler, Reclaimable {

    final AtomicInteger sweeps = new AtomicInteger();

    final CountDownLatch entered = new CountDownLatch(1);

    final CountDownLatch release = new CountDownLatch(1);

    volatile ServerFacadeImpl impl;

    volatile int port;

    volatile boolean idleAtSweepEnd = true;

    @Override
    public int reclaimIdle(ServerConfig config) {
      sweeps.incrementAndGet();
      Thread requester = new Thread(() -> {
        try {
          get(port, "/slow");
        } catch (IOException e) {
          // the response is not what this test reads: the exchange being in flight is
        }
      });
      requester.setDaemon(true);
      requester.start();
      try {
        entered.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      idleAtSweepEnd = impl.server.fullyIdle();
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

    void slow(HttpExchange exchange) throws IOException {
      entered.countDown();
      try {
        release.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      byte[] body = "done".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, body.length);
      try (var out = exchange.getResponseBody()) {
        out.write(body);
      }
    }

  }

  /**
   * the entry gate cannot be carried down to the heap step: the memo clear and every handler
   * sweep run in between, and a request that lands inside them must not be paused by a
   * collection whose premise is that the server stopped working. The control half is what
   * keeps the negative half honest - the same configuration and the same lowered floor, with a
   * sweep that stays quiet, does collect, so a null heap below is the re-check rather than a
   * gate that never opened
   */
  @Test
  public void trafficLandingInsideTheSweepCancelsTheCollection() throws Exception {
    if (!heapStepIsDrivenHere()) {
      throw new TestAbortedException("this JVM runs no G1 or ignores explicit collections: the heap step gives up by design");
    }
    strandHeap();
    Probe control = new Probe();
    var idle = ServerBuilder.http().port(0).config(floorless("1s", "60s")).listener(control).context("/", new Pool()).build();
    idle.start();
    try {
      get(idle, "/");
      Assertions.assertTrue(control.reclaimed.await(15, TimeUnit.SECONDS), "the control pass never ran");
      Assertions.assertNotNull(control.report.get().heap(),
          "the control pass declined to collect, so nothing the next half reports can be attributed to the re-check");
    } finally {
      idle.stop();
    }
    strandHeap();
    BusySweep busy = new BusySweep();
    Probe probe = new Probe();
    ServerFacadeImpl server =
        new ServerFacadeImpl(new InetSocketAddress("127.0.0.1", 0), 0, ServerOptions.defaults(), floorless("1s", "60s"), probe);
    server.createContext("/", busy);
    server.createContext("/slow", busy::slow);
    server.start();
    busy.impl = server;
    busy.port = server.getAddress().getPort();
    try {
      get(busy.port, "/");
      Assertions.assertTrue(probe.reclaimed.await(15, TimeUnit.SECONDS), "the idle pass never ran once the server went quiet");
      IdleReclaimReport report = probe.report.get();
      Assertions.assertEquals(report.handlersSwept(), 1, "the heap step displaced the handler sweep");
      Assertions.assertEquals(report.handlerResources(), SWEPT);
      Assertions.assertFalse(busy.idleAtSweepEnd,
          "no request was in flight when the sweep ended, so this ran the plain idle path");
      Assertions.assertNull(report.heap(),
          "a request in flight at the heap step was paused by a collection meant for an idle server");
    } finally {
      busy.release.countDown();
      server.stop(0);
    }
  }

  /** the two JVM facts that make the heap step a no-op by design rather than by bug */
  private static boolean heapStepIsDrivenHere() {
    boolean g1 = false;
    for (String option : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
      if (option.equals("-XX:+DisableExplicitGC")) {
        return false;
      }
    }
    for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
      g1 |= bean.getName().startsWith("G1");
    }
    return g1;
  }

  /** grow committed by allocating, then let it die: the shape a server has after traffic stops */
  private static void strandHeap() {
    List<byte[]> chunks = new ArrayList<>();
    for (int i = 0; i < GATE_MILLIONS; i++) {
      byte[] chunk = new byte[1 << 20];
      Arrays.fill(chunk, (byte) i);
      chunks.add(chunk);
    }
    Assertions.assertEquals(chunks.size(), GATE_MILLIONS, "heap pressure chunks allocated");
    chunks.clear();
    for (int round = 0; round < 3; round++) {
      List<byte[]> churn = new ArrayList<>();
      for (int i = 0; i < 24; i++) {
        churn.add(new byte[1 << 20]);
      }
      Assertions.assertEquals(churn.size(), 24);
    }
  }

  /**
   * the arm has to key on traffic rather than on "nothing is being handled at this exact
   * instant": a parked keep-alive connection serving short responses has an empty in-flight
   * set at most sampled ticks, which queued the pass over and over on a loaded server - a
   * scheduled task and a wake-up per tick, for a server that is anything but idle
   */
  @Test
  public void parkedKeepAliveTrafficDoesNotQueueThePass() throws Exception {
    Properties props = new Properties();
    props.setProperty("idleReclaim.quietDuration", "300s"); // out of reach on purpose: only the arm is observable here
    props.setProperty("connection.cleanerInterval", "200ms");
    props.setProperty("connection.idleDuration", "4s"); // the cleaner reads quiescence against a quarter of this
    Pool pool = new Pool();
    Probe probe = new Probe();
    var server = ServerBuilder.http().port(0).config(ServerConfig.from(props)).listener(probe).context("/", pool).build();
    server.start();
    int port = server.address().getPort();
    try (Socket client = new Socket("127.0.0.1", port)) {
      client.setSoTimeout(10_000);
      InputStream in = client.getInputStream();
      byte[] request = "GET / HTTP/1.1\r\nHost: a.b\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
      long burstUntil = System.currentTimeMillis() + 1500;
      while (System.currentTimeMillis() < burstUntil) {
        client.getOutputStream().write(request);
        client.getOutputStream().flush();
        readKeepAliveResponse(in);
        Assertions.assertEquals(probe.queued.get(), 0,
            "the pass was queued while requests were landing on the parked connection");
      }
      // the same server, with real silence: once no byte has moved for the quiescence window,
      // a tick must arm the pass
      long quietDeadline = System.currentTimeMillis() + 4000;
      while (System.currentTimeMillis() < quietDeadline && probe.queued.get() == 0) {
        Thread.sleep(50);
      }
      Assertions.assertEquals(probe.queued.get(), 1, "silence on a parked keep-alive connection queued nothing");
      Assertions.assertEquals(pool.sweeps.get(), 0, "a pass ran although its quiet window is 300s");
    } finally {
      server.stop();
    }
  }

  /** the 2-byte "ok" body Pool sends arrives with its headers, so this stays keep-alive clean */
  private static void readKeepAliveResponse(InputStream in) throws IOException {
    int lineBreaks = 0;
    while (lineBreaks < 4) {
      int b = in.read();
      Assertions.assertTrue(b >= 0, "the server closed the keep-alive connection mid-burst");
      lineBreaks = b == '\r' || b == '\n' ? lineBreaks + 1 : 0;
    }
    Assertions.assertTrue(in.read() >= 0);
    Assertions.assertTrue(in.read() >= 0);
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
    var server = ServerBuilder.http().port(0).config(config("3s")).listener(probe).context("/", pool).build();
    server.start();
    try {
      long burstUntil = System.currentTimeMillis() + 2000;
      while (System.currentTimeMillis() < burstUntil) {
        get(server, "/");
        Thread.sleep(150);
      }
      Assertions.assertEquals(pool.sweeps.get(), 0, "the reclaim pass ran while requests were still arriving");
      Assertions.assertTrue(probe.reclaimed.await(15, TimeUnit.SECONDS), "the pass never ran once the traffic stopped");
      Assertions.assertEquals(pool.sweeps.get(), 1);
      Assertions.assertTrue(probe.report.get().quietMillis() >= 3000,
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
    ServerFacadeImpl server =
        new ServerFacadeImpl(new InetSocketAddress("127.0.0.1", 0), 0, ServerOptions.defaults(), config("30s"), probe);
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
      Assertions.assertTrue(awaitTrue(server.server::idlePassQueued, 5000), "the last connection closing queued no pass");
      server.stop(0);
      Assertions.assertFalse(server.server.idlePassQueued(), "stop left a reclaim pass queued on a stopped server");
      Assertions.assertEquals(pool.sweeps.get(), 0, "a stopped server ran its reclaim pass");
    } finally {
      server.stop(0);
    }
  }

  /**
   * a pass that fires and returns at its own quiet gate ran nothing, so it must
   * release the one-shot latch: with the latch still set, both re-arm observers -
   * the last connection closing and a cleaner pass finding nothing in flight -
   * skip, and no deep pass ever runs again on a server that stays quiet
   */
  @Test
  public void aGateSkippedPassReleasesTheArmedLatch() throws Exception {
    Pool pool = new Pool();
    ServerFacadeImpl server = new ServerFacadeImpl(new InetSocketAddress("127.0.0.1", 0), 0, ServerOptions.defaults(),
        config("30s"), (ServerListener) null);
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
      Assertions.assertTrue(awaitTrue(server.server::idlePassQueued, 5000), "the last connection closing queued no pass");
      var queued = server.server.idleQueuedTask();
      Assertions.assertNotNull(queued, "the armed pass itself is missing");
      queued.run();
      Assertions.assertEquals(pool.sweeps.get(), 0, "a pass inside the quiet window must not sweep");
      Assertions.assertFalse(server.server.idlePassQueued(), "the gate-skipped pass kept the latch armed");
      server.server.armIdleReclaim();
      Assertions.assertTrue(server.server.idlePassQueued(), "the server refused to re-arm after a skipped pass");
    } finally {
      server.stop(0);
    }
  }

  /**
   * A quiet AbstractWebSocket tunnel keeps its connection inRequest=true for its
   * whole life (handOffStreams only sets streamsHandedOff). ConnectionCleanerTask
   * exempts such tunnels with !streamsHandedOff; noConnectionBusy() must do
   * the same. Otherwise the cleaner sees a permanently busy registry and
   * re-arms a zero-delay reclaim pass every tick that fails its gate.
   */
  @Test
  public void quietWebSocketTunnelDoesNotBlockDeepIdle() throws Exception {
    ServerFacadeImpl server = new ServerFacadeImpl(new InetSocketAddress("127.0.0.1", 0), 0, ServerOptions.defaults(),
        floorless("1s", "60s"), new Probe());
    server.createContext("/ws", new com.beeico.bixi.websockets.EchoWebSocketHandler());
    server.start();
    try (Socket ws = new Socket("127.0.0.1", server.getAddress().getPort())) {
      ws.setSoTimeout(5000);
      // RFC 6455 handshake: a 101 response hands the streams off to the
      // websocket, leaving inRequest=true + streamsHandedOff=true
      ws.getOutputStream()
          .write(("GET /ws HTTP/1.1\r\nHost: x\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n"
              + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
                  .getBytes(StandardCharsets.ISO_8859_1));
      ws.getOutputStream().flush();
      // read just the 101 status line + headers, not to EOF (the tunnel stays open)
      byte[] head = new byte[512];
      int n = ws.getInputStream().read(head);
      Assertions.assertTrue(n > 0 && new String(head, 0, n, StandardCharsets.ISO_8859_1).startsWith("HTTP/1.1 101"),
          "websocket handshake must succeed");
      Assertions.assertTrue(awaitTrue(server.server::fullyIdle, 3000),
          "a quiet websocket tunnel must not pin the server out of deep-idle " + "(activeExchanges="
              + server.server.activeExchangeCount() + ", noBusy=" + server.server.noConnectionBusy() + ")");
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

  private static void get(com.beeico.bixi.api.ServerLifecycle server, String path) throws IOException {
    get(server.address().getPort(), path);
  }

  private static void get(int port, String path) throws IOException {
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
