/*
 * Copyright (c) 2005, 2023, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.beeico.bixi;

import com.beeico.bixi.api.AbstractFilter;
import com.beeico.bixi.api.AbstractHttpContext;
import com.beeico.bixi.api.HttpHandler;
import com.beeico.bixi.api.AbstractHttpServer;
import com.beeico.bixi.api.HttpsConfigurator;
import com.beeico.bixi.api.PreRenderedResponse;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.ServerListener;
import com.beeico.bixi.api.ServerOptions;
import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.internal.Http2Stream;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.channels.ServerSocketChannel;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * Provides implementation for both HTTP and HTTPS
 */
class ServerImpl {

  /** protocol. */
  private final String protocol;

  /** https. */
  private final boolean https;

  /** written under start()'s lock, polled by dispatcher and connection threads: volatile for the readers */
  private volatile Executor executor;

  /**
   * Dedicated platform-thread executor for HTTP/2 connection readers, created
   * only when {@link ServerConfig#getHttp2PlatformReaderEnabled()} is enabled. Reader
   * tasks block on socket reads for the connection's whole lifetime, so this
   * must be a thread-per-task (cached) pool, never a bounded pool or the FJP
   * common pool. Request handlers stay on {@link #executor} (virtual threads).
   */
  private java.util.concurrent.ExecutorService h2ReaderExecutor;

  /** httpsConfig. */
  private HttpsConfigurator httpsConfig;

  /** contexts. */
  private final ContextRegistry contexts;

  /**
   * Immutable responses registered via {@link #createPreRendered}. Kept
   * separately from the ordinary {@link #contexts} so the h2 reader can find
   * one by request path and serve it inline on its thread (no VT submit).
   * A pre-rendered path is ALSO registered as an ordinary context (via the
   * default handler in {@code AbstractHttpServer.createPreRendered}) so h1 and the
   * h2 fallback path (e.g. insufficient flow-control credit) still work.
   */
  private final java.util.concurrent.ConcurrentHashMap<String, PreRenderedResponse> preRendered =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** socket. */
  private final ServerSocket socket;

  /** newSetFromMap. */
  private final Set<HttpConnection> allConnections = Collections.newSetFromMap(new ConcurrentHashMap<>());

  // per-instance (was static): a JVM-global registry made every server's
  // ping task ping every OTHER server's connections (N x amplification),
  // let one server's ping failure close another server's live connection,
  // and leaked one server's connection registry into another
  /** newSetFromMap. */
  private final Set<Http2ConnectionRunner> allHttp2Connections = Collections.newSetFromMap(new ConcurrentHashMap<>());

  /**
   * O(1) live connection count: deriving it from allConnections.size()
   * walks the whole backing map on every accept
   */
  private final java.util.concurrent.atomic.AtomicInteger connectionCount = new java.util.concurrent.atomic.AtomicInteger();

  /**
   * pairs a registration with stop()'s decision to stop accepting: a socket that
   * was set up while the server was going down must be refused before it is counted,
   * not added after the sweep passed and then decremented against a registry that
   * no longer tracks it, which is how the count went negative
   */
  private final Object registrationLock = new Object();

  // in-flight exchanges (h1 + h2 doFilter sections): lets stop(delay) return
  // as soon as the server goes idle instead of sleeping the full delay
  /** AtomicInteger. */
  private final java.util.concurrent.atomic.AtomicInteger activeExchanges = new java.util.concurrent.atomic.AtomicInteger();

  // exchanges that have switched into a long-lived tunnel (101 AbstractWebSocket /
  // CONNECT). their doFilter call stays blocked until the tunnel closes, so
  // activeExchanges alone never reaches 0 while a quiet WS is open. tracked
  // separately so fullyIdle() can subtract them without changing stop(delay)'s
  // semantics (a tunnel still counts as in-flight for shutdown draining).
  /** activeTunnelExchanges. */
  private final java.util.concurrent.atomic.AtomicInteger activeTunnelExchanges =
      new java.util.concurrent.atomic.AtomicInteger();

  /** finished. */
  private volatile boolean finished;

  // volatile: isRunning() and the executor bind/start guards answer from
  // any caller thread (monitoring, shutdown hooks) while start()/stop()
  // run on another - a plain boolean carries no happens-before there
  /** bound. */
  private volatile boolean bound;

  /** started. */
  private volatile boolean started;

  /** wrapper. */
  private final AbstractHttpServer wrapper;

  /** options. */
  private final ServerOptions options;

  /** config. */
  private final ServerConfig config;

  /** listener. */
  private final ServerListener listener;

  /** CountDownLatch. */
  private final CountDownLatch terminated = new CountDownLatch(1);

  // lifecycle intervals snapshotted from this server's config
  /** cleanerIntervalMillis. */
  private final long cleanerIntervalMillis;

  /** {@code http2.pingInterval}: -1 (UNLIMITED) means probing is off */
  private final long h2PingIntervalMillis;

  /**
   * the beeico-bixi-cleaner timer. created lazily by
   * connectionRegistered(): java.util.Timer starts its thread in the
   * constructor, so a server that never accepts a connection pays
   * nothing for it
   */
  private Timer cleanerTimer;

  /**
   * the scheduled beeico-bixi-cleaner task, or null while this server
   * has no open connections. guarded by cleanerTaskLock
   */
  private TimerTask cleanerTask;

  /** Object. */
  private final Object cleanerTaskLock = new Object();

  /**
   * how long this server must be quiet before the one-shot reclaim pass runs,
   * snapshotted from its config; {@code beeico.bixi.idleReclaim.enabled} is what switches it off
   */
  private final long idleReclaimQuietMillis;

  /** {@code beeico.bixi.idleReclaim.enabled}: the switch, not a magic quiet-interval value */
  private final boolean idleReclaimEnabled;

  /**
   * the queued deep-idle pass, or null. shares cleanerTaskLock with the cleaner:
   * the arming sites are the ones that already take that monitor
   */
  private TimerTask idleTask;

  /**
   * whether a pass is queued. a plain volatile flag, not an atomic: it only
   * dedupes scheduling, and the two ways a racer can lose (cancelling an already
   * cancelled task, queueing a pass whose own check no-ops it) are both harmless
   */
  private volatile boolean idleArmed;

  /** wall-clock of the last dispatched request, which the quiet window is measured from */
  private volatile long lastActivityAt;

  /**
   * separate from the cleaner timer: ping writes can block on a stalled
   * peer's connection lock and must not freeze connection management.
   * created lazily by h2ConnectionRegistered(): java.util.Timer starts
   * its thread in the constructor, so a server that never sees an h2
   * connection pays nothing for it
   */
  private Timer pingTimer;

  /**
   * the scheduled keepalive ping task, or null while this server has no
   * h2 connections. guarded by pingTaskLock
   */
  private TimerTask pingTask;

  /** Object. */
  private final Object pingTaskLock = new Object();

  /** logger. */
  private final Logger logger;

  /** monotonic id for the per-instance log prefix (never part of the logger name) */
  private static final java.util.concurrent.atomic.AtomicInteger SERVER_INSTANCE_SEQ =
      new java.util.concurrent.atomic.AtomicInteger();

  /** dispatcherThread. */
  private Thread dispatcherThread;

  /**
   * how many OS-chosen ports to try before keeping one regardless. the
   * allocator hands out consecutive numbers, so each attempt steps past one
   * shadowed port rather than hopping away from it
   */
  private static final int LOOPBACK_SHADOW_ATTEMPTS = 10;

  /**
   * whether an IPv4-loopback probe says anything about a wildcard bind on this
   * platform at all. null until a refused probe has been re-checked with our own
   * bind released: if the port comes free then the refusal came from our own
   * socket, meaning this kernel counts a wildcard bind as covering the v4
   * address, and every port would look taken - so probing stops for the JVM
   */
  private static volatile Boolean loopbackProbeValid;

  /** dispatcher. */
  ConnectionAcceptor dispatcher;

  /** package-visible for the regression test: is a loopback probe meaningful here? */
  static boolean shadowProbeValid() {
    return !Boolean.FALSE.equals(loopbackProbeValid);
  }

  /**
   * can 127.0.0.1:port still be claimed? asked while a wildcard bind of the same
   * port is open, a refusal means either another process listens on the loopback
   * address and is what receives loopback connections, or this kernel folds the
   * two together - the caller releases its own bind and asks again to tell them
   * apart
   */
  static boolean loopbackIsUnclaimed(final int port) {
    try {
      final InetAddress loopback = InetAddress.getByAddress("loopback", new byte[] {127, 0, 0, 1});
      try (ServerSocket probe = new ServerSocket()) {
        probe.bind(new InetSocketAddress(loopback, port));
        return true;
      }
    } catch (IOException e) {
      return false;
    }
  }

  ServerImpl(final AbstractHttpServer wrapper, final String protocol, final InetSocketAddress addr, final int backlog)
      throws IOException {
    this(wrapper, protocol, addr, backlog, ServerOptions.defaults(), ServerConfig.defaults(), null);
  }

  ServerImpl(final AbstractHttpServer wrapper, final String protocol, final InetSocketAddress addr, final int backlog,
      final ServerOptions options) throws IOException {
    this(wrapper, protocol, addr, backlog, options, ServerConfig.defaults(), null);
  }

  ServerImpl(final AbstractHttpServer wrapper, final String protocol, final InetSocketAddress addr, final int backlog,
      final ServerOptions options, final ServerConfig config) throws IOException {
    this(wrapper, protocol, addr, backlog, options, config, null);
  }

  ServerImpl(final AbstractHttpServer wrapper, final String protocol, final InetSocketAddress addr, final int backlog,
      final ServerOptions options, final ServerConfig config, final ServerListener listener) throws IOException {

    config.validate();
    this.protocol = protocol;
    this.wrapper = wrapper;
    this.options = Objects.requireNonNull(options, "null options");
    this.config = Objects.requireNonNull(config, "null config");
    this.listener = listener;
    this.cleanerIntervalMillis = config.getConnectionCleanerInterval();
    this.h2PingIntervalMillis = config.getHttp2PingInterval();
    this.idleReclaimQuietMillis = config.getIdleReclaimQuietDuration();
    this.idleReclaimEnabled = config.getIdleReclaimEnabled();
    this.lastActivityAt = System.currentTimeMillis();

    // a single shared base logger: per-instance logger names (identityHashCode)
    // accumulate in the LogManager forever when servers are created and
    // stopped repeatedly. messages still carry the server's protocol/address
    // and instance id through a prefixing wrapper, without registering new
    // logger names
    final Logger baseLogger = System.getLogger("com.beeico.bixi");

    https = protocol.equalsIgnoreCase("https");
    contexts = new ContextRegistry();
    socket = openListeningSocket(addr, backlog, baseLogger);
    final int instanceId = SERVER_INSTANCE_SEQ.incrementAndGet();
    this.logger = new InstanceLogger(baseLogger, () -> "[" + protocol + " "
        + (socket.isBound() ? socket.getLocalSocketAddress() : "unbound") + " #" + instanceId + "] ");
    if (addr != null) {
      bound = true;
      logger.log(Level.INFO, "server bound to " + socket.getLocalSocketAddress() + " with backlog " + backlog);
    }
    dispatcher = new ConnectionAcceptor(this);
    // the beeico-bixi-cleaner task is NOT scheduled here: it is attached
    // lazily to its own timer on the first accepted connection and
    // detached when the last one closes (see connectionRegistered), so
    // an idle server has no cleaner timer thread at all
    // note: the shared DateHeaderCache Date cache is refreshed on demand
    // from the response path (see DateHeaderCache) and has no timer or
    // per-instance lifecycle at all
    // the h2 keepalive ping task is NOT scheduled here: it is attached
    // lazily to its own timer on the first h2 connection and detached
    // on the last disconnect (see h2ConnectionRegistered)
    logger.log(Level.DEBUG, "AbstractHttpServer created " + protocol + " " + addr);
  }

  /**
   * open and bind the listening socket, keeping an OS-chosen port only if the
   * wildcard bind actually receives loopback traffic
   * channel-backed on purpose: accepted sockets must expose a SocketChannel
   * (the sendfile fast path needs it for FileChannel.transferTo) while all
   * stream IO keeps plain blocking semantics
   * on the dual-stack socket stack a wildcard bind succeeds even when another
   * process already listens on 127.0.0.1 with the same port number, and the
   * more specific binding is the one that answers - bind() reports no error
   * and the server quietly never accepts a loopback request. the ports that
   * land there come from the ephemeral range, which is exactly where the
   * resident dev-tool listeners sit, so a caller that asked for any port at
   * all just takes the next one. a caller that named a port has nothing to
   * move to and keeps it
   * package-visible, not private, so the regression test can drive the bind
   * directly instead of hoping the allocator hands out a shadowed port
   */
  static ServerSocket openListeningSocket(final InetSocketAddress addr, final int backlog, final Logger logger)
      throws IOException {
    if (addr == null) {
      return ServerSocketChannel.open().socket();
    }
    boolean shadowable = addr.getPort() == 0 && (addr.getAddress() == null || addr.getAddress().isAnyLocalAddress())
        && shadowProbeValid() && !Boolean.getBoolean("java.net.preferIPv4Stack");
    for (int attempt = 1;; attempt++) {
      final ServerSocket bound = bindChannel(addr, backlog);
      if (!shadowable) {
        return bound;
      }
      final int port = bound.getLocalPort();
      if (loopbackIsUnclaimed(port)) {
        loopbackProbeValid = Boolean.TRUE;
        return bound;
      }
      bound.close();
      if (loopbackIsUnclaimed(port)) {
        // releasing our own bind freed the port, so the bind was the conflict and
        // the probe cannot see a shadow on this platform: stop asking
        loopbackProbeValid = Boolean.FALSE;
        shadowable = false;
        continue;
      }
      if (attempt >= LOOPBACK_SHADOW_ATTEMPTS) {
        logger.log(Level.WARNING, "every ephemeral port offered is already served on the loopback address "
            + "by another listener, taking " + port + " anyway");
        return bindChannel(addr, backlog);
      }
    }
  }

  /** one bind, with the channel released if the bind itself fails */
  private static ServerSocket bindChannel(final InetSocketAddress addr, final int backlog) throws IOException {
    final ServerSocketChannel channel = ServerSocketChannel.open();
    try {
      channel.socket().bind(addr, backlog);
      return channel.socket();
    } catch (IOException e) {
      // without this the failed bind leaks the channel's fd: the constructor
      // never reaches the assignment that would hand its caller a socket to close
      channel.close();
      throw e;
    }
  }

  // same monitor as start(): the bound check-then-act must not interleave with
  // a concurrent start reading the flag between socket.bind and bound = true
  /** bind. */
  public synchronized void bind(final InetSocketAddress addr, final int backlog) throws IOException {
    if (bound) {
      throw new BindException("AbstractHttpServer already bound");
    }
    Objects.requireNonNull(addr, "null address");
    socket.bind(addr, backlog);
    if (shadowProbeValid() && !loopbackIsUnclaimed(socket.getLocalPort())) {
      logger.log(Level.WARNING, socket.getLocalSocketAddress() + " is also bound on the loopback "
          + "address by another process, which is what will answer loopback requests");
    }
    logger.log(Level.INFO, "server bound to " + socket.getLocalSocketAddress() + " with backlog " + backlog);
    bound = true;
  }

  /**
   * synchronized because the bound/started check-then-act is not otherwise
   * atomic: two racing starts would each build a ServerExecutor and a
   * dispatcher thread, and only the last one recorded can ever be joined
   */
  public synchronized void start() {
    if (!bound || started || finished) {
      throw new IllegalStateException("server in wrong state");
    }
    if (https && httpsConfig == null) {
      throw new IllegalStateException("no HttpsConfigurator set on AbstractHttpsServer");
    }
    if (executor == null) {
      executor = new ServerExecutor(config);
    }
    if (config.getHttp2PlatformReaderEnabled()) {
      h2ReaderExecutor = java.util.concurrent.Executors
          .newThreadPerTaskExecutor(Thread.ofPlatform().daemon(true).name("beeico-bixi-h2-reader-", 0).factory());
      logger.log(Level.INFO, "h2 readers use dedicated platform threads");
    }
    logger.log(Level.INFO, "using " + executor + " as executor");
    dispatcherThread = new Thread(null, dispatcher, "beeico-bixi-dispatch", 0, false);
    started = true;
    dispatcherThread.start();
  }

  public void setExecutor(final Executor executor) {
    synchronized (this) {
      if (started) {
        throw new IllegalStateException("server already started");
      }
      this.executor = executor;
    }
  }

  // volatile read on the per-stream dispatch hot path; writes happen once
  // before start() under the setter's lock and the field is volatile, so the
  // publication edge does not need a monitor here
  public synchronized Executor getExecutor() { return executor; }

  ServerConfig config() {
    return config;
  }

  void fireConnectionOpened(final InetSocketAddress remote) {
    if (listener == null) {
      return;
    }
    try {
      listener.connectionOpened(remote);
    } catch (Throwable e) {
      logger.log(Level.WARNING, () -> "connectionOpened listener failed: " + e);
    }
  }

  void fireConnectionClosed(final InetSocketAddress remote) {
    if (listener == null) {
      return;
    }
    try {
      listener.connectionClosed(remote);
    } catch (Throwable e) {
      logger.log(Level.WARNING, () -> "connectionClosed listener failed: " + e);
    }
  }

  /**
   * rejected requests never reach the filter chain, but are still observable:
   * the event shape matches dispatched requests (method, path) so a listener
   * sees the same fields everywhere - h1 passes the parsed request line, h2
   * the pseudo-header values, "-" when nothing parsable exists
   */
  void fireRejected(final String method, final String path, final String protocol, final int status) {
    if (listener == null) {
      return;
    }
    try {
      listener.requestStarted(method, path, protocol);
      listener.requestCompleted(method, path, status, 0L);
    } catch (Throwable e) {
      logger.log(Level.WARNING, () -> "rejection listener failed: " + e);
    }
  }

  Executor h2ReaderExecutor() {
    return h2ReaderExecutor;
  }

  /** setHttpsConfigurator. */
  public synchronized void setHttpsConfigurator(final HttpsConfigurator config) {
    Objects.requireNonNull(config, "null HttpsConfigurator");
    if (started) {
      throw new IllegalStateException("server already started");
    }
    this.httpsConfig = config;
  }

  /** getHttpsConfigurator. */
  public synchronized HttpsConfigurator getHttpsConfigurator() { return httpsConfig; }

  /** isFinishing. */
  public final boolean isFinishing() { return finished; }

  /** stop. */
  public void stop(final int delay) {
    if (delay < 0) {
      throw new IllegalArgumentException("negative delay parameter");
    }
    stopMillis(delay * 1000L);
  }

  /** stop. */
  public void stop() {
    stopMillis(options.gracefulStopDelay().toMillis());
  }

  /** stop. */
  public void stop(final Duration delay) {
    Objects.requireNonNull(delay, "null delay");
    if (delay.isNegative()) {
      throw new IllegalArgumentException("negative delay parameter");
    }
    stopMillis(delay.toMillis());
  }

  /** isRunning. */
  public boolean isRunning() { return started && !finished; }

  /** awaitTermination. */
  public void awaitTermination() throws InterruptedException {
    terminated.await();
  }

  private void stopMillis(final long delayMillis) {
    try {
      logger.log(Level.INFO, "server shutting down: " + protocol);
      // published under the lock registerConnection checks it under: set outside,
      // an accept that had already read finished==false could still add itself
      // AFTER the sweep below snapshots the registry, leaving a socket this
      // server stopped tracking and never closes
      synchronized (registrationLock) {
        finished = true;
      }
      try {
        socket.close();
      } catch (IOException e) {
        // socket close is best-effort during shutdown; log so the failure is
        // not silently swallowed
        logger.log(Level.DEBUG, "socket close failed during shutdown: " + protocol, e);
      }
      if (h2ReaderExecutor != null) {
        // Closing the socket above wakes blocked readers with EOF or a socket
        // error, and shutting down the executor lets reader tasks finish and
        // frees their platform threads
        h2ReaderExecutor.shutdown();
      }
      // the ServerExecutor stays LIVE across the drain window below: h1
      // keep-alive handling runs on the connection thread, but every h2
      // stream is dispatched through it, so shutting it down first made each
      // new stream throw RejectedExecutionException into the reader loop and
      // tear the whole connection down instead of draining it
      awaitDrainWindow(delayMillis);
      // graceful h2 shutdown (RFC 7540 6.8 SHOULD): tell live h2 peers
      // which streams were processed so they can retry safely on a new
      // connection instead of guessing at a bare TCP close
      // best-effort GOAWAY on a helper thread with a HARD bound: the
      // GOAWAY write itself can block on a stalled peer's full kernel
      // send buffer (verified: stop(0) hung until the peer's socket was
      // force-closed) - the operator's stop() must never be hostage to a
      // remote client. a skipped GOAWAY only loses the graceful-drain hint
      sendGoAwayBestEffort();
      // the snapshot is taken under the lock registerConnection uses, so a
      // registration that was allowed (it saw finished still false) is
      // necessarily in this list; each close then releases its own slot
      // through closeConnection. wiping the registry and the count here
      // instead discarded reservations that were still outstanding, and the
      // connection that finally closed one drove the count below zero for the
      // life of the server
      final java.util.List<HttpConnection> sweep;
      synchronized (registrationLock) {
        sweep = new java.util.ArrayList<>(allConnections);
      }
      for (final HttpConnection c : sweep) {
        closeConnection(c, false);
      }
      if (executor instanceof ServerExecutor de) {
        // shut down only after the drain window and the connection sweep: the
        // private executor must not outlive a stopped server, but stopping it
        // EARLIER made every h2 stream that arrived during the drain throw
        // RejectedExecutionException into its connection's reader loop
        de.shutdown();
      }
      // under cleanerTaskLock: connectionRegistered() re-checks finished
      // inside the same lock, so an accept racing this cancel either sees
      // finished (and skips) or its timer is covered by this cancel - a
      // bare racy null-check could strand a live cleaner timer past stop.
      // cancelling the timer also drops a queued deep-idle pass: it shares it
      cancelTimers();

      if (dispatcherThread != null && dispatcherThread != Thread.currentThread()) {
        try {
          dispatcherThread.join();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          logger.log(Level.TRACE, "ServerImpl.stop: ", e);
        }
      }
    } finally {
      terminated.countDown();
    }
  }

  private void awaitDrainWindow(final long delayMillis) {
    final long latest = System.currentTimeMillis() + delayMillis;
    while (true) {
      final long remaining = latest - System.currentTimeMillis();
      // all in-flight exchanges completed, no connection is
      // parsing or handling a request, and no new ones can start
      // (finished is already set): return early instead of
      // sleeping out the full delay. the busy check is required:
      // activeExchanges only increments at doFilter entry, so a
      // request mid-parse (or an h2 stream mid-flight) is invisible
      // to the counter alone and the sweep would abandon it
      if (remaining <= 0 || (activeExchanges.get() == 0 && noConnectionBusy())) {
        return;
      }
      // sleep the remaining interval (in coarse steps) instead of a
      // fixed yield+sleep that overshoots the deadline
      try {
        Thread.sleep(Math.min(remaining, 200));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private void sendGoAwayBestEffort() {
    // graceful h2 shutdown (RFC 7540 6.8 SHOULD): tell live h2 peers
    // which streams were processed so they can retry safely on a new
    // connection instead of guessing at a bare TCP close
    // best-effort GOAWAY on a helper thread with a HARD bound: the
    // GOAWAY write itself can block on a stalled peer's full kernel
    // send buffer (verified: stop(0) hung until the peer's socket was
    // force-closed) - the operator's stop() must never be hostage to a
    // remote client. a skipped GOAWAY only loses the graceful-drain hint
    final var goawayExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
      final var t = new Thread(r, "beeico-bixi-h2-goaway");
      t.setDaemon(true);
      return t;
    });
    try {
      for (final HttpConnection c : allConnections) {
        final var h2 = c.lifecycle().http2();
        if (h2 != null) {
          goawayExecutor.execute(() -> {
            try {
              h2.sendGoAwayIfIdle(Http2ErrorCode.NO_ERROR);
            } catch (IOException e) {
              // best-effort GOAWAY; failure only loses the graceful-drain hint
              logger.log(Level.DEBUG, "best-effort GOAWAY failed: " + e);
            }
          });
        }
      }
      goawayExecutor.shutdown();
      goawayExecutor.awaitTermination(500, java.util.concurrent.TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      goawayExecutor.shutdownNow();
    }
  }

  private void cancelTimers() {
    // under cleanerTaskLock: connectionRegistered() re-checks finished
    // inside the same lock, so an accept racing this cancel either sees
    // finished (and skips) or its timer is covered by this cancel - a
    // bare racy null-check could strand a live cleaner timer past stop.
    // cancelling the timer also drops a queued deep-idle pass: it shares it
    synchronized (cleanerTaskLock) {
      if (cleanerTimer != null) {
        cleanerTimer.cancel();
      }
      idleTask = null;
      idleArmed = false;
    }
    // under pingTaskLock: h2ConnectionRegistered() re-checks finished
    // inside the same lock, so a registration racing this cancel either
    // sees finished (and skips) or its timer is covered by this cancel -
    // a bare racy null-check could strand a live ping timer past stop
    synchronized (pingTaskLock) {
      if (pingTimer != null) {
        pingTimer.cancel();
      }
    }
  }

  /** createContext. */
  public HttpContextImpl createContext(final String path, final HttpHandler handler) {
    Objects.requireNonNull(handler, "null handler, or path parameter");
    Objects.requireNonNull(path, "null handler, or path parameter");
    final HttpContextImpl context = new HttpContextImpl(protocol, path, handler, this);
    contexts.add(context);
    logger.log(Level.DEBUG, "context created: " + path);
    return context;
  }

  /** createContext. */
  public HttpContextImpl createContext(final String path) {
    Objects.requireNonNull(path, "null path parameter");
    final HttpContextImpl context = new HttpContextImpl(protocol, path, null, this);
    contexts.add(context);
    logger.log(Level.DEBUG, "context created: " + path);
    return context;
  }

  /**
   * Register an immutable response. The ordinary context is created by the
   * caller ({@link AbstractHttpServer#createPreRendered}) so h1 and the h2 fallback
   * behave identically; here we ALSO index the response for the h2 reader
   * inline path.
   */
  public HttpContextImpl createPreRendered(final String path, final PreRenderedResponse response, final HttpHandler handler) {
    Objects.requireNonNull(path, "null path or response parameter");
    Objects.requireNonNull(response, "null path or response parameter");
    final HttpContextImpl context = new HttpContextImpl(protocol, path, handler, this);
    contexts.add(context);
    preRendered.put(path, response);
    logger.log(Level.DEBUG, "pre-rendered context created: " + path);
    return context;
  }

  /** h2 reader fast path: the immutable response registered for {@code path}, or null. */
  PreRenderedResponse preRenderedFor(final String path) {
    if (path == null) {
      return null;
    }
    final PreRenderedResponse response = preRendered.get(path);
    if (response == null) {
      return null;
    }
    // the inline path runs the chain on the connection reader thread: only
    // safe for the framework pre-rendered handler itself. A user filter or
    // authenticator on the context must still run on the executor (filters
    // block, and may rewrite/reject the response with a different length
    // than the pre-reserved credit); routing must also still resolve to this
    // exact context (a broader "/" context may shadow it)
    final HttpContextImpl context = contexts.findContext(protocol, path);
    if (context == null || !context.getPath().equals(path) || context.hasUserFilters() || context.hasAuthenticator()) {
      return null;
    }
    return response;
  }

  /** removeContext. */
  public void removeContext(final String path) {
    Objects.requireNonNull(path, "null path parameter");
    contexts.remove(protocol, path);
    preRendered.remove(path);
    logger.log(Level.DEBUG, "context removed: " + path);
  }

  /** removeContext. */
  public void removeContext(final AbstractHttpContext context) {
    if (!(context instanceof HttpContextImpl)) {
      throw new IllegalArgumentException("wrong AbstractHttpContext type");
    }
    contexts.remove((HttpContextImpl) context);
    preRendered.remove(context.getPath());
    logger.log(Level.DEBUG, "context removed: " + context.getPath());
  }

  /** getAddress. */
  public InetSocketAddress getAddress() {
    // no AccessController.doPrivileged: the socket is owned by this
    // instance and reading its local address needs no privileges
    return (InetSocketAddress) socket.getLocalSocketAddress();
  }

  /**
   * prefixes every message with the server identity while delegating to the
   * shared base logger; the logger NAME stays constant so repeated server
   * creation does not grow the JUL LogManager's logger registry
   */
  private record InstanceLogger(Logger delegate, Supplier<String> prefix) implements Logger {

    private String withPrefix(final Object message) {
      return message == null ? prefix.get() : prefix.get() + message;
    }

    @Override
    public String getName() { return delegate.getName(); }

    @Override
    public boolean isLoggable(final Level level) {
      return delegate.isLoggable(level);
    }

    @Override
    public void log(final Level level, final String msg) {
      delegate.log(level, withPrefix(msg));
    }

    @Override
    public void log(final Level level, final Supplier<String> msgSupplier) {
      delegate.log(level, () -> withPrefix(msgSupplier.get()));
    }

    @Override
    public void log(final Level level, final String msg, final Throwable thrown) {
      delegate.log(level, withPrefix(msg), thrown);
    }

    @Override
    public void log(final Level level, final Supplier<String> msgSupplier, final Throwable thrown) {
      delegate.log(level, () -> withPrefix(msgSupplier.get()), thrown);
    }

    @Override
    public void log(final Level level, final ResourceBundle bundle, final String msg, final Object... params) {
      delegate.log(level, bundle, withPrefix(msg), params);
    }

    @Override
    public void log(final Level level, final ResourceBundle bundle, final String msg, final Throwable thrown) {
      delegate.log(level, bundle, withPrefix(msg), thrown);
    }

  }

  Logger getLogger() { return logger; }

  /**
   * true when no connection is parsing or handling a request (h1
   * inRequest, or h2 streams in progress) - used by stop(delay)'s
   * early-exit so mid-flight requests are not abandoned, and by the
   * deep-idle pass which must never run against a busy registry
   */
  boolean noConnectionBusy() {
    for (final var c : allConnections) {
      // hasPartialLine: the h1 request-line read window between endRequest()
      // and beginRequest() is in-flight parse work stop() must wait for -
      // before the signal it looked idle and the sweep abandoned the
      // half-received request immediately
      // a handed-off tunnel (AbstractWebSocket/CONNECT) keeps inRequest=true for
      // its whole life but is idle by traffic; ConnectionCleanerTask
      // already exempts it via !streamsHandedOff. without the same
      // exemption here a single quiet WS connection makes fullyIdle()
      // permanently false: HPACK case caches, Reclaimable.reclaimIdle()
      // (ProxyHandler upstream pool) and the idle GC never run, and the
      // cleaner re-arms a zero-delay task every tick that fails its gate.
      final ConnectionLifecycle.Snapshot state = c.lifecycle().snapshot();
      if ((state.inRequest() && !state.streamsHandedOff()) || c.hasPartialLine()
          || (state.hasHttp2() && state.http2().requestsInProgress.get() > 0)) {
        return false;
      }
    }
    return true;
  }

  /**
   * called when an h2 connection registers: attaches the keepalive ping
   * task on the first registration, creating the timer if needed. the
   * task is detached by h2ConnectionClosed() on the last disconnect, so
   * a server with no h2 connections pays no per-second ping wakeups
   * (a task scheduled at server start would ping an empty registry
   * every second).
   * the timer is SEPARATE from the beeico-bixi-cleaner's because the ping
   * write takes the connection lock, which a stalled h2 download can
   * hold in a blocking socket write for the TCP retransmission timeout;
   * sharing the cleaner's single thread would let that freeze
   * idle-close, request.timeout and connection.maxIdleCount enforcement
   * server-wide.
   * both this and the removal path synchronize fully on pingTaskLock and
   * mutate the registry BEFORE taking the lock: whichever side wins the
   * lock either observes the other's registry change or leaves pingTask
   * null for the latecomer to (re)schedule, so the registry can never be
   * left non-empty with no task attached
   */
  void h2ConnectionRegistered() {
    synchronized (pingTaskLock) {
      if (finished || h2PingIntervalMillis <= 0) {
        return;
      }
      if (pingTask == null) {
        if (pingTimer == null) {
          pingTimer = new Timer("beeico-bixi-h2-ping", true);
        }
        pingTask = createH2PingTask();
        pingTimer.schedule(pingTask, h2PingIntervalMillis, h2PingIntervalMillis);
      }
    }
  }

  /**
   * called when an h2 connection deregisters: detaches the keepalive ping
   * task once the LAST h2 connection is gone, so no timer fire happens
   * while the registry is empty. the timer itself survives (its thread
   * parks at zero CPU on the empty queue) and is reused by the next h2
   * connection; it dies only with stop()'s pingTimer.cancel()
   */
  void h2ConnectionClosed() {
    if (allHttp2Connections.isEmpty()) {
      synchronized (pingTaskLock) {
        if (allHttp2Connections.isEmpty() && pingTask != null) {
          pingTask.cancel();
          pingTimer.purge();
          pingTask = null;
        }
      }
    }
  }

  /**
   * the h2 keepalive ping task: iterates THIS server's h2 connections
   * (the registry is per-instance - a JVM-global one made every server
   * ping every other server's connections and let one server's ping
   * failure close another's live connection)
   */
  private TimerTask createH2PingTask() {
    return new TimerTask() {

      @Override
      public void run() {
        // isolation for the shared ping timer thread: its loop absorbs only
        // InterruptedException, so a throwable escaping here would cancel this
        // server's keepalive schedule permanently, silently letting every h2
        // connection rely on the peer alone to notice a dead line
        try {
          final long now = System.currentTimeMillis();
          // an unanswered keepalive probe is reaped after two ping intervals:
          // the peer is half-open even if its socket still accepts writes
          final long pingAckTimeoutMillis = h2PingIntervalMillis * 2;
          for (final var exchange : allHttp2Connections) {
            if (exchange.http2.keepalivePingTimedOut(pingAckTimeoutMillis)) {
              logger.log(Level.DEBUG, () -> "closing h2 connection after unanswered keepalive ping");
              exchange.connection.close(false);
              continue;
            }
            pingH2ConnectionIfIdle(exchange, now);
          }
        } catch (Throwable t) {
          logger.log(Level.WARNING, () -> "h2 keepalive ping pass failed: " + t);
        }
      }

    };
  }

  private void pingH2ConnectionIfIdle(final Http2ConnectionRunner exchange, final long now) {
    if (exchange.connection.lastActivityTime + h2PingIntervalMillis >= now) {
      return;
    }
    try {
      // the ping write refreshes lastActivityTime via
      // the activity timer stream; restore it afterwards
      // so a dead connection still appears idle to the
      // cleaner. NOTE: a real activity landing inside the
      // microsecond window of the ping write is clobbered
      // by the restore; any live request generates
      // further socket activity that re-updates the
      // timestamp, so this micro-race is accepted
      final var before = exchange.connection.lastActivityTime;
      // non-blocking on purpose: this loop is ONE Timer thread for
      // every h2 connection the server owns, so a connection whose
      // write lock is held by a stalled frame write must be skipped
      // rather than queue the whole keepalive round behind it
      if (exchange.http2.sendKeepalivePing()) {
        exchange.connection.lastActivityTime = before;
      }
    } catch (IOException ex) {
      // ping failed - the connection is dead. closing
      // the socket unblocks the reader thread, whose
      // finally block performs the full cleanup
      // management thread: no flush (a stalled peer
      // must not stall keepalive detection)
      exchange.connection.close(false);
    }
  }

  // package-private accessors for the extracted ConnectionCleanerTask
  Set<HttpConnection> allConnections() {
    return allConnections;
  }

  /**
   * in-flight exchanges right now: the value stop(delay) drains against, exposed
   * so ActiveExchangeDrainTest can assert the counting directly instead of
   * inferring it from how long stop() happened to take
   */
  long activeExchangeCount() {
    return activeExchanges.get();
  }

  // package-private accessors for the extracted Http2ConnectionRunner
  Set<Http2ConnectionRunner> allHttp2Connections() {
    return allHttp2Connections;
  }

  Logger logger() {
    return logger;
  }

  /** the observability fan-out, for the extracted idle pass */
  ServerListener listener() {
    return listener;
  }

  void closeConnection(final HttpConnection conn) {
    // the connection's own thread: deliver any pending coalesced response
    closeConnection(conn, true);
  }

  /** the protocol token ("http"/"https") for context matching. */
  boolean isHttps() { return https; }

  /** the h2c preface hands the connection to this handler (extracted top-level). */
  Http2ConnectionRunner newHttp2Handler(final HttpConnection connection) {
    return new Http2ConnectionRunner(this, protocol, connection);
  }

  ContextRegistry contexts() {
    return contexts;
  }

  String protocolToken() {
    return protocol;
  }

  java.util.concurrent.atomic.AtomicInteger connectionCount() {
    return connectionCount;
  }

  synchronized HttpsConfigurator httpsConfig() {
    return httpsConfig;
  }

  /** the accepting ServerSocket (the dispatcher owns its accept loop). */
  java.net.ServerSocket serverSocket() {
    return socket;
  }

  /**
   * add a freshly accepted connection to the registry, unless the server is already stopping.
   * The caller holds the slot reservation either way: a {@code false} answer means the registry
   * never saw the connection, so the caller releases the reservation and closes the socket itself.
   */
  boolean registerConnection(final HttpConnection conn) {
    synchronized (registrationLock) {
      if (finished) {
        return false;
      }
      allConnections.add(conn);
      return true;
    }
  }

  /**
   * @param flushResponse false from the cleaner/stop threads: the flush
   *          can block on a stalled peer's full kernel send buffer, and those
   *          threads must never be held hostage by a remote client
   */
  // package-private: the extracted cleaner closes through this seam
  void closeConnection(final HttpConnection conn, final boolean flushResponse) {
    if (logger.isLoggable(Level.TRACE)) {
      logger.log(Level.TRACE, () -> "closing connection: " + conn.toString());
    }
    conn.close(flushResponse);
    if (allConnections.remove(conn)) {
      connectionCount.decrementAndGet();
    }
    connectionClosed();
  }

  /**
   * Shared by the HTTP/1 and HTTP/2 request paths: the context owns one
   * configuration-time immutable middleware chain, so no per-request
   * system/user chain stitching is needed.
   */
  AbstractFilter.Chain buildChain(final HttpContextImpl ctx) {
    return ctx.getFilterChain();
  }

  void logReply(final int code, final String requestStr, final String text) {
    if (!logger.isLoggable(Level.DEBUG)) {
      return;
    }
    final CharSequence r;
    if (requestStr.length() > 80) {
      r = requestStr.substring(0, 80) + "<TRUNCATED>";
    } else {
      r = requestStr;
    }
    if (logger.isLoggable(Level.DEBUG)) {
      logger.log(Level.DEBUG,
          () -> "reply " + r + " [" + code + HttpStatusCode.msg(code) + "] (" + (text != null ? text : "") + ")");
    }
  }

  AbstractHttpServer getWrapper() { return wrapper; }

  /**
   * called when a connection is accepted: attaches the
   * beeico-bixi-cleaner task on the first registration, creating the
   * timer if needed. the task is detached by connectionClosed() when the
   * last connection closes, so a server with no open connections pays no
   * periodic wakeups at all (a task scheduled at server start would sweep
   * an empty registry every 10s).
   * the timer is SEPARATE from the h2 keepalive ping's because the
   * cleaner's closeConnection write path must stay independent of a
   * stalled peer (and vice versa: one shared timer would let a
   * stalled h2 download freeze idle-close server-wide).
   * both this and the removal path synchronize fully on cleanerTaskLock
   * and mutate the registry BEFORE taking the lock: whichever side wins
   * the lock either observes the other's registry change or leaves
   * cleanerTask null for the latecomer to (re)schedule, so the registry
   * can never be left non-empty with no task attached
   */
  void connectionRegistered() {
    synchronized (cleanerTaskLock) {
      if (finished) {
        return;
      }
      if (cleanerTask == null) {
        if (cleanerTimer == null) {
          cleanerTimer = new Timer("beeico-bixi-cleaner", true);
        }
        cleanerTask = new ConnectionCleanerTask(this);
        cleanerTimer.schedule(cleanerTask, cleanerIntervalMillis, cleanerIntervalMillis);
      }
    }
  }

  /**
   * called when a connection closes: detaches the beeico-bixi-cleaner
   * task once the LAST connection is gone, so no timer fire happens
   * while the registry is empty. the timer itself survives (its thread
   * parks at zero CPU on the empty queue) and is reused by the next
   * accepted connection; it dies only with stop()'s cancel. cancelling
   * the running task from inside the cleaner itself (it just closed the
   * last connection) is legal: cancel() only prevents future runs
   */
  private void connectionClosed() {
    if (allConnections.isEmpty()) {
      synchronized (cleanerTaskLock) {
        if (allConnections.isEmpty() && cleanerTask != null) {
          cleanerTask.cancel();
          cleanerTimer.purge();
          cleanerTask = null;
        }
      }
      // this is also the moment the server stops being able to clean anything
      // up on its own: with the cleaner detached, no periodic code touches this
      // server again, so the reclaim pass is queued here rather than left to
      // a timer that no longer exists
      armIdleReclaim();
    }
  }

  /**
   * queue the single deep-idle reclaim pass. rides the beeico-bixi-cleaner timer
   * because that thread already exists on any server that has accepted a
   * connection, so a reclaim costs no new thread, and it is one-shot: an idle
   * server runs it once and never again until traffic returns. callers are the
   * two places that observe the server going quiet - the last connection closing
   * and a cleaner pass that found nothing in flight
   */
  void armIdleReclaim() {
    if (finished || !idleReclaimEnabled || idleArmed) {
      return;
    }
    // measured from the last request, not from this call: a keep-alive that went
    // quiet before the cleaner noticed must not extend the window by a schedule
    final long quiet = idleReclaimQuietMillis;
    final long delay = Math.max(quiet - quietMillis(), 0);
    synchronized (cleanerTaskLock) {
      if (finished || idleArmed || cleanerTimer == null) {
        return;
      }
      final IdleReclaimTask task = new IdleReclaimTask(this);
      cleanerTimer.schedule(task, delay);
      idleTask = task;
      idleArmed = true;
    }
    if (listener != null) {
      try {
        listener.idleQueued(quiet);
      } catch (Throwable e) {
        logger.log(Level.WARNING, () -> "idleQueued listener failed: " + e);
      }
    }
  }

  /**
   * a request landed, so the idle window restarted and the queued pass is void.
   * kept off the lock on purpose: this runs on the request path, and a stale pass
   * that slips through the race re-checks the quiet clock when it fires
   */
  private void disarmIdleReclaim() {
    if (!idleArmed) {
      return;
    }
    idleArmed = false;
    final TimerTask task = idleTask;
    idleTask = null;
    if (task != null) {
      task.cancel();
    }
  }

  /**
   * a reclaim pass that skipped its own fire-time gate ran nothing, so it must
   * not keep the latch that blocks both quiescence observers from re-arming.
   * compared under the lock: only this exact task's arming is being released,
   * never a newer one that replaced it
   */
  void idlePassAbandoned(final TimerTask task) {
    synchronized (cleanerTaskLock) {
      if (idleTask == task) {
        idleTask = null;
        idleArmed = false;
      }
    }
  }

  /** whether a deep-idle pass is currently queued (test seam) */
  boolean idlePassQueued() {
    return idleArmed;
  }

  /** the armed pass itself, so a test can fire it without waiting out the window (test seam) */
  TimerTask idleQueuedTask() {
    return idleTask;
  }

  /** millis this server has been free of dispatched requests */
  long quietMillis() {
    return System.currentTimeMillis() - lastActivityAt;
  }

  /** the reclaim pass may only run with nothing in flight and no connection parsing */
  boolean fullyIdle() {
    // subtract tunnel exchanges: their doFilter stays blocked for the
    // whole WS/CONNECT lifetime, so they would otherwise pin this at 0
    // forever even though the tunnel is idle by traffic
    return activeExchanges.get() - activeTunnelExchanges.get() <= 0 && noConnectionBusy();
  }

  /** an exchange switched into a 101/CONNECT tunnel: exclude it from idle accounting */
  void exchangeEnteredTunnel() {
    activeTunnelExchanges.incrementAndGet();
  }

  /** the tunnel's doFilter is unwinding: drop the tunnel-exclusion */
  void exchangeLeftTunnel() {
    activeTunnelExchanges.decrementAndGet();
  }

  long idleReclaimQuietMillis() {
    return idleReclaimQuietMillis;
  }

  List<HttpHandler> registeredHandlers() {
    return contexts.handlers();
  }

  /**
   * run the filter chain with the in-flight exchange counter maintained:
   * shared by the h1 and h2 request paths so the counting cannot drift
   */
  void doFilterTracked(final AbstractFilter.Chain chain, final com.beeico.bixi.api.HttpExchange exchange) throws IOException {
    final String reqProtocol = exchange.getProtocol();
    // the listener-facing values are only needed when a listener is
    // installed. in the (default) no-listener case skip the nanoTime and
    // rawTarget() calls - the latter can synthesize a URI from components
    // on h2, a per-request allocation on the hottest path.
    final boolean hasListener = listener != null;
    final long startNanos = hasListener ? System.nanoTime() : 0;
    final String method = hasListener ? exchange.getRequestMethod() : null;
    final String path = hasListener ? exchange.target().rawTarget() : null;
    if (hasListener) {
      callListener("requestStarted", () -> listener.requestStarted(method, path, reqProtocol));
    }
    lastActivityAt = System.currentTimeMillis();
    disarmIdleReclaim();
    activeExchanges.incrementAndGet();
    try {
      chain.doFilter(exchange);
      // h2 has no ExchangeImpl logging hook: the shared request entry point
      // is the only place both protocols can emit an access-log record. the
      // level check is done HERE because logReply's own guard runs only after
      // the call site has already paid for the "METHOD target" concatenation
      if (reqProtocol.contains("2") && logger.isLoggable(Level.DEBUG)) {
        logReply(exchange.getResponseCode(), exchange.getRequestMethod() + " " + exchange.target().rawTarget(), "");
      }
      if (hasListener) {
        callListener("requestCompleted",
            () -> listener.requestCompleted(method, path, exchange.getResponseCode(), System.nanoTime() - startNanos));
      }
    } catch (IOException | RuntimeException | Error e) {
      if (hasListener) {
        callListener("requestFailed", () -> listener.requestFailed(method, path, e));
      }
      throw e;
    } finally {
      activeExchanges.decrementAndGet();
      // a tunnel exchange (101 AbstractWebSocket / CONNECT) incremented the
      // tunnel counter at handoff; its doFilter only unwinds now, when
      // the tunnel closes. drop the exclusion in lockstep.
      if (exchange instanceof TunnelAwareExchange tunnel && tunnel.isTunnelHandedOff()) {
        exchangeLeftTunnel();
      }
    }
  }

  private void callListener(final String label, final Runnable call) {
    try {
      call.run();
    } catch (Throwable e) {
      logger.log(Level.WARNING, () -> label + " listener failed: " + e);
    }
  }

  /**
   * reject an h2 stream with a bare status response: the h2 counterpart of
   * {@link Http1ConnectionRunner#reject(int, String, String)} (h1/h2 error paths must not drift apart)
   */
  void rejectStream(final Http2Stream stream, final OutputStream out, final String status) throws IOException {
    stream.getResponseHeaders().setNormalized(":status", status);
    final byte[] body = ErrorHtmlBuilder.html(Integer.parseInt(status), null);
    stream.getResponseHeaders().setNormalized("Content-length", Integer.toString(body.length));
    stream.getResponseHeaders().setNormalized("Content-type", "text/html; charset=utf-8");
    // RFC 9110 9.3.2: a HEAD response carries the same headers as the GET
    // would, but MUST NOT carry content. the Content-length stays
    // truthful; the body bytes are suppressed and END_STREAM rides on the
    // HEADERS frame (the h1 Http1ConnectionRunner.sendReply(..., true) counterpart)
    final boolean head = stream.isHeadRequest();
    stream.writeResponseHeaders(head);
    if (!head) {
      out.write(body);
      out.close();
    }
    final String path = stream.getRequestHeaders().getFirstNormalized(":path");
    final String method = stream.getRequestHeaders().getFirstNormalized(":method");
    fireRejected(method != null ? method : "-", path != null ? path : "-", "HTTP/2", Integer.parseInt(status));
  }

}
