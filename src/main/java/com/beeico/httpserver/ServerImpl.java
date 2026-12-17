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
package com.beeico.httpserver;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.channels.ServerSocketChannel;
import java.time.Duration;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import com.beeico.httpserver.api.Filter;
import com.beeico.httpserver.api.HttpContext;
import com.beeico.httpserver.api.HttpHandler;
import com.beeico.httpserver.api.HttpServer;
import com.beeico.httpserver.api.HttpsConfigurator;
import com.beeico.httpserver.api.PreRendered;
import com.beeico.httpserver.api.RequestTarget;
import com.beeico.httpserver.api.ServerConfig;
import com.beeico.httpserver.api.ServerListener;
import com.beeico.httpserver.api.ServerOptions;
import com.beeico.httpserver.http2.Http2ErrorCode;
import com.beeico.httpserver.http2.Http2Exception;
import com.beeico.httpserver.http2.internal.Http2Connection;
import com.beeico.httpserver.http2.internal.Http2Stream;

/**
 * Provides implementation for both HTTP and HTTPS
 */
class ServerImpl {

  private final String protocol;

  private final boolean https;

  private Executor executor;

  /**
   * Dedicated platform-thread executor for HTTP/2 connection readers, created
   * only when {@link ServerConfig#http2PlatformReader()} is enabled. Reader
   * tasks block on socket reads for the connection's whole lifetime, so this
   * must be a thread-per-task (cached) pool, never a bounded pool or the FJP
   * common pool. Request handlers stay on {@link #executor} (virtual threads).
   */
  private java.util.concurrent.ExecutorService h2ReaderExecutor;

  private HttpsConfigurator httpsConfig;

  private final ContextList contexts;

  /**
   * Immutable responses registered via {@link #createPreRendered}. Kept
   * separately from the ordinary {@link #contexts} so the h2 reader can find
   * one by request path and serve it inline on its thread (no VT submit).
   * A pre-rendered path is ALSO registered as an ordinary context (via the
   * default handler in {@code HttpServer.createPreRendered}) so h1 and the
   * h2 fallback path (e.g. insufficient flow-control credit) still work.
   */
  private final java.util.concurrent.ConcurrentHashMap<String, PreRendered> preRendered =
      new java.util.concurrent.ConcurrentHashMap<>();

  private final ServerSocket socket;

  private final Set<HttpConnection> allConnections = Collections.newSetFromMap(new ConcurrentHashMap<>());

  // per-instance (was static): a JVM-global registry made every server's
  // ping task ping every OTHER server's connections (N x amplification),
  // let one server's ping failure close another server's live connection,
  // and leaked one server's connection registry into another
  private final Set<Http2ConnectionHandler> allHttp2Connections = Collections.newSetFromMap(new ConcurrentHashMap<>());

  /**
   * O(1) live connection count: deriving it from allConnections.size()
   * walks the whole backing map on every accept
   */
  private final java.util.concurrent.atomic.AtomicInteger connectionCount = new java.util.concurrent.atomic.AtomicInteger();

  // in-flight exchanges (h1 + h2 doFilter sections): lets stop(delay) return
  // as soon as the server goes idle instead of sleeping the full delay
  private final java.util.concurrent.atomic.AtomicInteger activeExchanges = new java.util.concurrent.atomic.AtomicInteger();

  private volatile boolean finished = false;

  private boolean bound = false;

  private boolean started = false;

  private final HttpServer wrapper;

  private final ServerOptions options;

  private final ServerConfig config;

  private final ServerListener listener;

  private final CountDownLatch terminated = new CountDownLatch(1);

  // lifecycle intervals snapshotted from the process-wide config
  private final long idleTimerTaskSchedule;

  private final long h2PingIntervalMillis;

  /**
   * the connection-cleaner timer. created lazily by
   * connectionRegistered(): java.util.Timer starts its thread in the
   * constructor, so a server that never accepts a connection pays
   * nothing for it
   */
  private Timer cleanerTimer;

  /**
   * the scheduled connection-cleaner task, or null while this server
   * has no open connections. guarded by cleanerTaskLock
   */
  private TimerTask cleanerTask;

  private final Object cleanerTaskLock = new Object();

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

  private final Object pingTaskLock = new Object();

  private final Logger logger;

  private Thread dispatcherThread;

  ServerImpl(HttpServer wrapper, String protocol, InetSocketAddress addr, int backlog) throws IOException {
    this(wrapper, protocol, addr, backlog, ServerOptions.defaults(), ServerConfig.defaults(), null);
  }

  ServerImpl(HttpServer wrapper, String protocol, InetSocketAddress addr, int backlog, ServerOptions options)
      throws IOException {
    this(wrapper, protocol, addr, backlog, options, ServerConfig.defaults(), null);
  }

  ServerImpl(HttpServer wrapper, String protocol, InetSocketAddress addr, int backlog, ServerOptions options,
      ServerConfig config) throws IOException {
    this(wrapper, protocol, addr, backlog, options, config, null);
  }

  ServerImpl(HttpServer wrapper, String protocol, InetSocketAddress addr, int backlog, ServerOptions options,
      ServerConfig config, ServerListener listener) throws IOException {

    this.protocol = protocol;
    this.wrapper = wrapper;
    this.options = Objects.requireNonNull(options, "null options");
    this.config = Objects.requireNonNull(config, "null config");
    this.listener = listener;
    this.idleTimerTaskSchedule = config.getIdleTimerScheduleMillis();
    this.h2PingIntervalMillis = config.getHttp2PingIntervalMillis();

    // channel-backed so accepted sockets expose a SocketChannel (the
    // sendfile fast path needs it for FileChannel.transferTo). all
    // stream IO is unchanged - blocking semantics and the accept loop
    // behave exactly as with a plain ServerSocket
    socket = ServerSocketChannel.open().socket();

    // a single shared logger: per-instance logger names (identityHashCode)
    // accumulate in the LogManager forever when servers are created and
    // stopped repeatedly
    this.logger = System.getLogger("com.beeico.httpserver");

    https = protocol.equalsIgnoreCase("https");
    contexts = new ContextList();
    if (addr != null) {
      socket.bind(addr, backlog);
      bound = true;
      logger.log(Level.INFO, "server bound to " + socket.getLocalSocketAddress() + " with backlog " + backlog);
    }
    dispatcher = new Dispatcher(this);
    // the connection-cleaner task is NOT scheduled here: it is attached
    // lazily to its own timer on the first accepted connection and
    // detached when the last one closes (see connectionRegistered), so
    // an idle server has no cleaner timer thread at all
    // note: the shared CachedClock Date cache is refreshed on demand
    // from the response path (see CachedClock) and has no timer or
    // per-instance lifecycle at all
    // the h2 keepalive ping task is NOT scheduled here: it is attached
    // lazily to its own timer on the first h2 connection and detached
    // on the last disconnect (see h2ConnectionRegistered)
    logger.log(Level.DEBUG, "HttpServer created " + protocol + " " + addr);
  }

  public void bind(InetSocketAddress addr, int backlog) throws IOException {
    if (bound) {
      throw new BindException("HttpServer already bound");
    }
    if (addr == null) {
      throw new NullPointerException("null address");
    }
    socket.bind(addr, backlog);
    logger.log(Level.INFO, "server bound to " + socket.getLocalSocketAddress() + " with backlog " + backlog);
    bound = true;
  }

  public void start() {
    if (!bound || started || finished) {
      throw new IllegalStateException("server in wrong state");
    }
    if (https && httpsConfig == null) {
      throw new IllegalStateException("no HttpsConfigurator set on HttpsServer");
    }
    if (executor == null) {
      executor = new DefaultExecutor(config);
    }
    if (config.getHttp2PlatformReader()) {
      h2ReaderExecutor = java.util.concurrent.Executors
          .newThreadPerTaskExecutor(Thread.ofPlatform().daemon(true).name("httpserver-h2-reader-", 0).factory());
      logger.log(Level.INFO, "h2 readers use dedicated platform threads");
    }
    logger.log(Level.INFO, "using " + executor + " as executor");
    dispatcherThread = new Thread(null, dispatcher, "HTTP-Dispatcher", 0, false);
    started = true;
    dispatcherThread.start();
  }

  public void setExecutor(Executor executor) {
    if (started) {
      throw new IllegalStateException("server already started");
    }
    this.executor = executor;
  }

  public Executor getExecutor() { return executor; }

  ServerConfig config() {
    return config;
  }

  void fireConnectionOpened(InetSocketAddress remote) {
    if (listener == null) {
      return;
    }
    try {
      listener.connectionOpened(remote);
    } catch (Throwable e) {
      logger.log(Level.WARNING, () -> "connectionOpened listener failed: " + e);
    }
  }

  void fireConnectionClosed(InetSocketAddress remote) {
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
  void fireRejected(String method, String path, String protocol, int status) {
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

  public void setHttpsConfigurator(HttpsConfigurator config) {
    if (config == null) {
      throw new NullPointerException("null HttpsConfigurator");
    }
    if (started) {
      throw new IllegalStateException("server already started");
    }
    this.httpsConfig = config;
  }

  public HttpsConfigurator getHttpsConfigurator() { return httpsConfig; }

  public final boolean isFinishing() { return finished; }

  public void stop(int delay) {
    if (delay < 0) {
      throw new IllegalArgumentException("negative delay parameter");
    }
    stopMillis(delay * 1000L);
  }

  public void stop() {
    stopMillis(options.gracefulStopDelay().toMillis());
  }

  public void stop(Duration delay) {
    Objects.requireNonNull(delay, "null delay");
    if (delay.isNegative()) {
      throw new IllegalArgumentException("negative delay parameter");
    }
    stopMillis(delay.toMillis());
  }

  public boolean isRunning() { return started && !finished; }

  public void awaitTermination() throws InterruptedException {
    terminated.await();
  }

  private void stopMillis(long delayMillis) {
    try {
      logger.log(Level.INFO, "server shutting down: " + protocol);
      finished = true;
      try {
        socket.close();
      } catch (IOException e) {}
      if (h2ReaderExecutor != null) {
        // socket.close() above wakes blocked readers with EOF/SocketException;
        // shutdown lets reader tasks finish and frees their platform threads
        h2ReaderExecutor.shutdown();
      }
      // the DefaultExecutor stays LIVE across the drain window below: h1
      // keep-alive handling runs on the connection thread, but every h2
      // stream is dispatched through it, so shutting it down first made each
      // new stream throw RejectedExecutionException into the reader loop and
      // tear the whole connection down instead of draining it
      long latest = System.currentTimeMillis() + delayMillis;
      while (System.currentTimeMillis() < latest) {
        if (activeExchanges.get() == 0 && noConnectionBusy()) {
          // all in-flight exchanges completed, no connection is
          // parsing or handling a request, and no new ones can start
          // (finished is already set): return early instead of
          // sleeping out the full delay. the busy check is required:
          // activeExchanges only increments at doFilter entry, so a
          // request mid-parse (or an h2 stream mid-flight) was
          // invisible to the old check and was abandoned by the sweep
          break;
        }
        // sleep the remaining interval (in coarse steps) instead of a
        // fixed yield+sleep that overshoots the deadline
        long remaining = latest - System.currentTimeMillis();
        if (remaining <= 0) {
          break;
        }
        try {
          Thread.sleep(Math.min(remaining, 200));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
      // graceful h2 shutdown (RFC 7540 6.8 SHOULD): tell live h2 peers
      // which streams were processed so they can retry safely on a new
      // connection instead of guessing at a bare TCP close
      // best-effort GOAWAY on a helper thread with a HARD bound: the
      // GOAWAY write itself can block on a stalled peer's full kernel
      // send buffer (verified: stop(0) hung until the peer's socket was
      // force-closed) - the operator's stop() must never be hostage to a
      // remote client. a skipped GOAWAY only loses the graceful-drain hint
      var goawayExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        var t = new Thread(r, "h2-goaway");
        t.setDaemon(true);
        return t;
      });
      try {
        for (HttpConnection c : allConnections) {
          if (c.http2Connection != null) {
            goawayExecutor.execute(() -> {
              try {
                c.http2Connection.sendGoAwayIfIdle(Http2ErrorCode.NO_ERROR);
              } catch (IOException ignored) {}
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
      for (HttpConnection c : allConnections) {
        c.close(false);
      }
      allConnections.clear();
      connectionCount.set(0);
      if (executor instanceof DefaultExecutor de) {
        // shut down only after the drain window and the connection sweep: the
        // private executor must not outlive a stopped server, but stopping it
        // EARLIER made every h2 stream that arrived during the drain throw
        // RejectedExecutionException into its connection's reader loop
        de.shutdown();
      }
      // under cleanerTaskLock: connectionRegistered() re-checks finished
      // inside the same lock, so an accept racing this cancel either sees
      // finished (and skips) or its timer is covered by this cancel - a
      // bare racy null-check could strand a live cleaner timer past stop
      synchronized (cleanerTaskLock) {
        if (cleanerTimer != null) {
          cleanerTimer.cancel();
        }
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

  Dispatcher dispatcher;

  public HttpContextImpl createContext(String path, HttpHandler handler) {
    if (handler == null || path == null) {
      throw new NullPointerException("null handler, or path parameter");
    }
    HttpContextImpl context = new HttpContextImpl(protocol, path, handler, this);
    contexts.add(context);
    logger.log(Level.DEBUG, "context created: " + path);
    return context;
  }

  public HttpContextImpl createContext(String path) {
    if (path == null) {
      throw new NullPointerException("null path parameter");
    }
    HttpContextImpl context = new HttpContextImpl(protocol, path, null, this);
    contexts.add(context);
    logger.log(Level.DEBUG, "context created: " + path);
    return context;
  }

  /**
   * Register an immutable response. The ordinary context is created by the
   * caller ({@link HttpServer#createPreRendered}) so h1 and the h2 fallback
   * behave identically; here we ALSO index the response for the h2 reader
   * inline path.
   */
  public HttpContextImpl createPreRendered(String path, PreRendered response, HttpHandler handler) {
    if (path == null || response == null) {
      throw new NullPointerException("null path or response parameter");
    }
    HttpContextImpl context = new HttpContextImpl(protocol, path, handler, this);
    contexts.add(context);
    preRendered.put(path, response);
    logger.log(Level.DEBUG, "pre-rendered context created: " + path);
    return context;
  }

  /** h2 reader fast path: the immutable response registered for {@code path}, or null. */
  PreRendered preRenderedFor(String path) {
    return path == null ? null : preRendered.get(path);
  }

  public void removeContext(String path) throws IllegalArgumentException {
    if (path == null) {
      throw new NullPointerException("null path parameter");
    }
    contexts.remove(protocol, path);
    preRendered.remove(path);
    logger.log(Level.DEBUG, "context removed: " + path);
  }

  public void removeContext(HttpContext context) throws IllegalArgumentException {
    if (!(context instanceof HttpContextImpl)) {
      throw new IllegalArgumentException("wrong HttpContext type");
    }
    contexts.remove((HttpContextImpl) context);
    preRendered.remove(context.getPath());
    logger.log(Level.DEBUG, "context removed: " + context.getPath());
  }

  public InetSocketAddress getAddress() {
    // no AccessController.doPrivileged: the socket is owned by this
    // instance and reading its local address needs no privileges
    return (InetSocketAddress) socket.getLocalSocketAddress();
  }

  Logger getLogger() { return logger; }

  /**
   * true when no connection is parsing or handling a request (h1
   * inRequest, or h2 streams in progress) - used by stop(delay)'s
   * early-exit so mid-flight requests are not abandoned
   */
  private boolean noConnectionBusy() {
    for (var c : allConnections) {
      // hasPartialLine: the h1 request-line read window between endRequest()
      // and beginRequest() is in-flight parse work stop() must wait for -
      // before the signal it looked idle and the sweep abandoned the
      // half-received request immediately
      if (c.inRequest || c.hasPartialLine() || (c.http2Connection != null && c.http2Connection.requestsInProgress.get() > 0)) {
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
   * (previously the task fired forever from server start, pinging an
   * empty registry every second).
   * the timer is SEPARATE from the connection-cleaner's because the ping
   * write takes the connection lock, which a stalled h2 download can
   * hold in a blocking socket write for the TCP retransmission timeout;
   * sharing the single-threaded cleaner timer let that freeze
   * idle-close, maxReqTime and maxIdleConnections enforcement
   * server-wide.
   * both this and the removal path synchronize fully on pingTaskLock and
   * mutate the registry BEFORE taking the lock: whichever side wins the
   * lock either observes the other's registry change or leaves pingTask
   * null for the latecomer to (re)schedule, so the registry can never be
   * left non-empty with no task attached
   */
  private void h2ConnectionRegistered() {
    synchronized (pingTaskLock) {
      if (finished || h2PingIntervalMillis <= 0) {
        return;
      }
      if (pingTask == null) {
        if (pingTimer == null) {
          pingTimer = new Timer("h2-keepalive-ping", true);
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
  private void h2ConnectionClosed() {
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
        long now = System.currentTimeMillis();
        for (var exchange : allHttp2Connections) {
          if (exchange.connection.lastActivityTime + h2PingIntervalMillis < now) {
            try {
              // the ping write refreshes lastActivityTime via
              // the activity timer stream; restore it afterwards
              // so a dead connection still appears idle to the
              // cleaner. NOTE: a real activity landing inside the
              // microsecond window of the ping write is clobbered
              // by the restore; any live request generates
              // further socket activity that re-updates the
              // timestamp, so this micro-race is accepted
              var before = exchange.connection.lastActivityTime;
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
        }
      }

    };
  }

  // package-private accessors for the extracted ConnectionCleanerTask
  Set<HttpConnection> allConnections() {
    return allConnections;
  }

  Logger logger() {
    return logger;
  }

  void closeConnection(HttpConnection conn) {
    // the connection's own thread: deliver any pending coalesced response
    closeConnection(conn, true);
  }

  /** the protocol token ("http"/"https") for context matching. */
  boolean isHttps() { return https; }

  /** the h2c preface hands the connection to this handler (step-4 inner). */
  Http2ConnectionHandler newHttp2Handler(HttpConnection connection) throws IOException {
    return new Http2ConnectionHandler(protocol, connection);
  }

  ContextList contexts() {
    return contexts;
  }

  String protocolToken() {
    return protocol;
  }

  java.util.concurrent.atomic.AtomicInteger connectionCount() {
    return connectionCount;
  }

  HttpsConfigurator httpsConfig() {
    return httpsConfig;
  }

  /** the accepting ServerSocket (the dispatcher owns its accept loop). */
  java.net.ServerSocket serverSocket() {
    return socket;
  }

  /**
   * @param flushResponse false from the cleaner/stop threads: the flush
   *          can block on a stalled peer's full kernel send buffer, and those
   *          threads must never be held hostage by a remote client
   */
  // package-private: the extracted cleaner closes through this seam
  void closeConnection(HttpConnection conn, boolean flushResponse) {
    if (logger.isLoggable(Level.TRACE)) {
      logger.log(Level.TRACE, () -> "closing connection: " + conn.toString());
    }
    conn.close(flushResponse);
    if (allConnections.remove(conn)) {
      connectionCount.decrementAndGet();
    }
    connectionClosed();
  }

  /* used to link to 2 or more Filter.Chains together */
  class Http2ConnectionHandler implements Runnable, Http2Connection.StreamHandler {

    final HttpConnection connection;

    final Http2Connection http2;

    final String protocol;

    /**
     * one-entry request-target memo. h2 workloads overwhelmingly repeat the
     * same :path; caching the immutable RequestTarget avoids one allocation
     * per stream while keeping URI construction lazy. concurrent handlers may
     * race a miss, but each published target matches its components.
     */
    private volatile TargetMemo targetMemo;

    private record TargetMemo(String scheme, String authority, String rawPath, String rawQueryHeader, RequestTarget target) {}

    /**
     * The memo keys on the raw :path (before query split) and raw :query
     * header. Splitting is done only on a miss, so a memo hit allocates
     * nothing - previously a query-bearing :path allocated two substrings
     * on EVERY stream even when the target was reused.
     */
    private RequestTarget internTarget(String scheme, String authority, String rawPath, String queryHeader) {
      TargetMemo m = targetMemo;
      if (m != null && scheme.equals(m.scheme()) && authority.equals(m.authority()) && rawPath.equals(m.rawPath())
          && java.util.Objects.equals(queryHeader, m.rawQueryHeader())) {
        return m.target();
      }
      // :path always carries the query inline per RFC 7540; strip it even
      // if a (non-standard) :query header is also present, otherwise the
      // '?' would leak into target.path() and break context routing.
      String path = rawPath;
      String query = null;
      int q = path.indexOf('?');
      if (q >= 0) {
        query = path.substring(q + 1);
        path = path.substring(0, q);
      }
      if (queryHeader != null) {
        query = queryHeader;
      }
      RequestTarget target = RequestTarget.ofComponents(scheme, authority, path, query);
      targetMemo = new TargetMemo(scheme, authority, rawPath, queryHeader, target);
      return target;
    }

    void debug() {
      // the CALLER already iterates allHttp2Connections: the loop here
      // made the dump quadratic (N connections x N dumps) after the
      // static-to-instance registry conversion
      http2.debug();
    }

    Http2ConnectionHandler(String protocol, HttpConnection conn) throws IOException {
      this.connection = conn;
      this.protocol = protocol;

      http2 = new Http2Connection(conn, connection.getInputStream(), connection.getOutputStream(), this);
      // let the idle cleaner reach the h2 stream buffer pool for shrinking
      conn.attachHttp2(http2);
    }

    @Override
    public void run() {
      if (config.getHttp2PlatformReader() && h2ReaderExecutor != null) {
        // hand the connection-reader lifetime to a dedicated platform thread;
        // return WITHOUT joining so the current VT is not parked (joining
        // would reintroduce the FJP park/unpark churn this removes).
        h2ReaderExecutor.execute(this::runCore);
        return;
      }
      runCore();
    }

    private void runCore() {
      allHttp2Connections.add(this);
      h2ConnectionRegistered();

      try {
        if (!http2.hasProperPreface()) {
          http2.sendGoAway(Http2ErrorCode.PROTOCOL_ERROR);
          logger.log(Level.WARNING, "ServerImpl HTTP2 preface failed");
          return;
        }
        http2.sendMySettings();
        http2.handle();
      } catch (Http2Exception ex) {
        logger.log(Level.WARNING, "ServerImpl http2 protocol exception " + http2, ex);
      } catch (IOException ex) {
        logger.log(Level.DEBUG, "end of stream " + http2);
      } catch (Exception ex) {
        logger.log(Level.WARNING, "ServerImpl unexpected exception handling http2 connection " + http2, ex);
      } finally {
        try {
          logger.log(Level.DEBUG, "closing HTTP2 connection and streams " + http2);
          closeConnection(connection);
          http2.close();
        } catch (Throwable t) {
          logger.log(Level.WARNING, "error closing http2 connection " + http2, t);
        }
        allHttp2Connections.remove(this);
        h2ConnectionClosed();
      }
    }

    @Override
    public Executor getExecutor() { return ServerImpl.this.executor; }

    @Override
    public PreRendered preRenderedFor(String path) {
      return ServerImpl.this.preRenderedFor(path);
    }

    @Override
    public void handleStream(Http2Stream stream, InputStream in, OutputStream out) throws IOException {
      // the connection's requestCount was already counted once at HEADERS
      var request = stream.getRequestHeaders();
      var response = stream.getResponseHeaders();

      String scheme = https ? "https" : "http";
      String authority = request.getFirstNormalized(":authority");
      String path = request.getFirstNormalized(":path");
      String query = request.getFirstNormalized(":query");

      if (logger.isLoggable(Level.TRACE)) {
        // gate: the TRACE supplier captures the per-request `stream`
        // local, so the lambda instance allocates even with TRACE off
        // (R1 JFR: the top remaining per-request allocation)
        logger.log(Level.TRACE, "http2 stream started " + stream);
      }

      // RFC 9113 8.3.1: a request lacking a required pseudo-header is
      // malformed - reject the stream cleanly with 400 (the old IOException
      // surfaced as an INTERNAL_ERROR stream reset, hiding the client's
      // actual mistake)
      if (authority == null || path == null) {
        logger.log(Level.DEBUG, "http2 stream missing :authority or :path, rejecting as bad request");
        rejectStream(stream, out, "400");
        return;
      }
      // RFC 9113 8.3.1: :authority is the only authority. a Host header
      // that disagrees with it is a malformed request - a CL/TE-style
      // differential for proxies that trust Host over :authority
      String hostHeader = request.getFirstNormalized("Host");
      if (hostHeader != null && !hostHeader.equals(authority)) {
        logger.log(Level.DEBUG, "http2 stream Host header disagrees with :authority, rejecting as bad request");
        rejectStream(stream, out, "400");
        return;
      }

      // :path carries the query inline (RFC 7540 8.1.2.3); the split into
      // path/query now happens inside internTarget's memo-miss branch so a
      // memo hit does not allocate two substrings per stream
      request.setNormalized("Host", authority);

      RequestTarget target = internTarget(scheme, authority, path, query);

      String method = request.getFirstNormalized(":method");
      if (method == null) {
        throw new IOException("Invalid HTTP/2 headers: missing :method");
      }

      // Validate Transfer-Encoding headers for HTTP/2: it is a
      // connection-specific header in h2 (RFC 9113 8.1.2.1 - the framing
      // is the transport's own, a hop-by-hop TE is a CL/TE parsing
      // differential against strict front proxies). a lone 'TE: chunked'
      // must not reach the handler
      if (request.containsNormalized("Transfer-encoding")) {
        throw new IOException("Transfer-Encoding is prohibited in HTTP/2");
      }

      // opt-in request body cap: reject a declared Content-Length up
      // front (bodies without a declared length are bounded
      // incrementally in the stream's DATA path)
      long bodySizeLimit = config.getMaxRequestBodySize();
      if (bodySizeLimit > 0) {
        // normalized-form literal: a lowercase key would fold (allocate)
        // on every capped-request lookup, unlike the other lookups here
        String contentLength = request.getFirstNormalized("Content-length");
        if (contentLength != null) {
          try {
            if (Long.parseLong(contentLength) > bodySizeLimit) {
              rejectStream(stream, out, "413");
              return;
            }
          } catch (NumberFormatException ignored) {
            // malformed content-length: the stream-level
            // expectedSize check rejects it on END_STREAM
          }
        }
      }

      // null-check, not Optional.ofNullable: a fresh Optional per request is
      // pure allocation on the dispatch hot path
      String uriPath = target.path();
      if (uriPath == null) {
        uriPath = "/";
      }
      HttpContextImpl ctx = contexts.findContext(protocol, uriPath);
      if (ctx == null) {
        logger.log(Level.DEBUG, "No context found for request " + uriPath + ", rejecting as not found");
        rejectStream(stream, out, "404");
        return;
      }
      if (ctx.getHandler() == null) {
        // h1 parity: a context without a handler gets a 500 there
        // (ServerImpl's h1 path checks this); h2 NPE'd inside the
        // filter chain instead, resetting the stream with
        // INTERNAL_ERROR and logging a WARNING
        logger.log(Level.WARNING, "no handler configured for context " + uriPath);
        rejectStream(stream, out, "500");
        return;
      }

      if (logger.isLoggable(Level.TRACE)) {
        logger.log(Level.TRACE, "http2 request on " + connection + " " + method + " for " + target.rawTarget());
      }

      try {
        // doFilterTracked is the SINGLE counting site for the
        // in-flight exchange counter (h1 counts there too) - the old
        // outer increment/finally here double-counted every h2 request
        doFilterTracked(buildChain(ctx), new Http2ExchangeImpl(stream, target, method, ctx, request, response, in, out));
      } catch (IOException e) {
        // common with clients breaking connections; the stream is
        // closed by the performRequest finally block
        logger.log(Level.DEBUG, "io exception on stream " + stream, e);
      } catch (Exception e) {
        logger.log(Level.WARNING, "Dispatcher Exception on " + stream, e);
      }
    }

  }

  /**
   * Shared by the HTTP/1 and HTTP/2 request paths: the context owns one
   * configuration-time immutable middleware chain, so no per-request
   * system/user chain stitching is needed.
   */
  Filter.Chain buildChain(HttpContextImpl ctx) {
    return ctx.getFilterChain();
  }

  void logReply(int code, String requestStr, String text) {
    if (!logger.isLoggable(Level.DEBUG)) {
      return;
    }
    CharSequence r;
    if (requestStr.length() > 80) {
      r = requestStr.substring(0, 80) + "<TRUNCATED>";
    } else {
      r = requestStr;
    }
    if (logger.isLoggable(Level.DEBUG)) {
      logger.log(Level.DEBUG,
          () -> "reply " + r + " [" + code + HttpStatus.msg(code) + "] (" + (text != null ? text : "") + ")");
    }
  }

  HttpServer getWrapper() { return wrapper; }

  /**
   * called when a connection is accepted: attaches the
   * connection-cleaner task on the first registration, creating the
   * timer if needed. the task is detached by connectionClosed() when the
   * last connection closes, so a server with no open connections pays no
   * periodic wakeups at all (previously the task fired forever from
   * server start, sweeping an empty registry every 10s).
   * the timer is SEPARATE from the h2 keepalive ping's because the
   * cleaner's closeConnection write path must stay independent of a
   * stalled peer (and vice versa: the original single shared timer let a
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
          cleanerTimer = new Timer("connection-cleaner", true);
        }
        cleanerTask = new ConnectionCleanerTask(this);
        cleanerTimer.schedule(cleanerTask, idleTimerTaskSchedule, idleTimerTaskSchedule);
      }
    }
  }

  /**
   * called when a connection closes: detaches the connection-cleaner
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
    }
  }

  /**
   * run the filter chain with the in-flight exchange counter maintained:
   * shared by the h1 and h2 request paths so the counting cannot drift
   */
  void doFilterTracked(Filter.Chain chain, com.beeico.httpserver.api.HttpExchange exchange) throws IOException {
    long started = System.nanoTime();
    String method = exchange.getRequestMethod();
    String path = exchange.target().rawTarget();
    String protocol = exchange.getProtocol();
    if (listener != null) {
      try {
        listener.requestStarted(method, path, protocol);
      } catch (Throwable e) {
        logger.log(Level.WARNING, () -> "requestStarted listener failed: " + e);
      }
    }
    activeExchanges.incrementAndGet();
    try {
      chain.doFilter(exchange);
      // h2 has no ExchangeImpl logging hook: the shared request entry point
      // is the only place both protocols can emit an access-log record. the
      // level check is done HERE because logReply's own guard runs only after
      // the call site has already paid for the "METHOD target" concatenation
      if (protocol.contains("2") && logger.isLoggable(Level.DEBUG)) {
        logReply(exchange.getResponseCode(), exchange.getRequestMethod() + " " + exchange.target().rawTarget(), "");
      }
      if (listener != null) {
        try {
          listener.requestCompleted(method, path, exchange.getResponseCode(), System.nanoTime() - started);
        } catch (Throwable e) {
          logger.log(Level.WARNING, () -> "requestCompleted listener failed: " + e);
        }
      }
    } catch (IOException | RuntimeException | Error e) {
      if (listener != null) {
        try {
          listener.requestFailed(method, path, e);
        } catch (Throwable le) {
          logger.log(Level.WARNING, () -> "requestFailed listener failed: " + le);
        }
      }
      throw e;
    } finally {
      activeExchanges.decrementAndGet();
    }
  }

  /**
   * reject an h2 stream with a bare status response: the h2 counterpart of
   * the h1 reject() helper (h1/h2 error paths must not drift apart)
   */
  private void rejectStream(com.beeico.httpserver.http2.internal.Http2Stream stream, java.io.OutputStream out, String status)
      throws IOException {
    stream.getResponseHeaders().setNormalized(":status", status);
    byte[] body = ErrorPage.html(Integer.parseInt(status), null);
    stream.getResponseHeaders().setNormalized("Content-length", Integer.toString(body.length));
    stream.getResponseHeaders().setNormalized("Content-type", "text/html; charset=utf-8");
    // RFC 9110 9.3.2: a HEAD response carries the same headers as the GET
    // would, but MUST NOT carry content. the Content-length stays
    // truthful; the body bytes are suppressed and END_STREAM rides on the
    // HEADERS frame (the h1 reject() sendReply(head) counterpart)
    boolean head = stream.isHeadRequest();
    stream.writeResponseHeaders(head);
    if (!head) {
      out.write(body);
      out.close();
    }
    String path = stream.getRequestHeaders().getFirstNormalized(":path");
    String method = stream.getRequestHeaders().getFirstNormalized(":method");
    fireRejected(method != null ? method : "-", path != null ? path : "-", "HTTP/2", Integer.parseInt(status));
  }

}
