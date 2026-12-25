package com.beeico.bixi;

import com.beeico.bixi.api.ServerConfig;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.TimerTask;

/**
 * The idle-connection sweeper, extracted from ServerImpl (the God-class
 * diet): one Timer pass over the server's connections that (a) closes
 * draining/idle/timed-out connections, (b) shrinks the buffers of
 * quiet-but-alive keep-alive connections, and (c) enforces the idle-count
 * cap by closing the OLDEST idle connections beyond the limit.
 * All policy constants live on {@link ServerImpl} (static, config-sourced)
 * and every action routes back through the context methods — the task
 * owns no state and mutates nothing but the connections it sweeps.
 */
class ConnectionCleanerTask extends TimerTask {

  /** server. */
  private final ServerImpl server;

  // reused across timer passes: a bounded min-heap of the NEWEST idle
  // connections to keep, plus the overflow to close. avoids rebuilding a
  // full ArrayList and sorting it on every sweep
  /** idleKeep. */
  private final PriorityQueue<IdleCandidate> idleKeep =
      new PriorityQueue<>(Comparator.comparingLong(IdleCandidate::lastActivityTime));

  /** idleOverflow. */
  private final List<HttpConnection> idleOverflow = new ArrayList<>();

  /**
   * an idle-connection heap entry: the activity time is a SNAPSHOT taken at
   * offer time, not the live field. request threads bump
   * {@code lastActivityTime} concurrently, and a PriorityQueue keyed on a
   * mutable field loses its invariant when entries mutate in place - peek()
   * can then return a newer connection as the "oldest" and the idle cap
   * closes the wrong connections
   */
  record IdleCandidate(HttpConnection connection, long lastActivityTime) {}

  /**
   * age of the OLDEST in-progress h2 stream, 0 when the connection has none.
   * the h1 request.timeout check reads the connection's activity clock, and for h1
   * that is the request; an h2 connection refreshes that clock with every frame,
   * so a peer that trickles PING / WINDOW_UPDATE / small DATA keeps one stalled
   * stream alive past request.timeout forever. the stream's own age is the only
   * clock a multiplexed request can be judged against
   */
  private static long oldestStreamAge(final ConnectionLifecycle.Snapshot state, final long now) {
    return state.http2() == null ? 0 : state.http2().oldestStreamAge(now);
  }

  ConnectionCleanerTask(final ServerImpl server) {
    super();
    this.server = server;
  }

  @Override
  public void run() {
    // isolation for the shared java.util.Timer thread: its loop absorbs only
    // InterruptedException, so a throwable escaping one pass would permanently
    // stop this server's idle closing, request timeouts and idle-cap trimming
    try {
      pass();
    } catch (Throwable t) {
      server.logger().log(java.lang.System.Logger.Level.WARNING, () -> "connection cleaner pass failed: " + t);
    }
  }

  private void pass() {
    // System.currentTimeMillis, not the DateHeaderCache snapshot: the
    // cleaner compares this against lastActivityTime/drainingAt,
    // which are plain wall-clock writes (see HttpConnection) - both
    // sides of the comparison must use the same source
    final long now = System.currentTimeMillis();
    final int maxIdleConnectionCount = server.config().getConnectionMaxIdleCount();
    final long idleDurationMillis = server.config().getConnectionIdleDuration();
    final long requestTimeoutMillis = server.config().getRequestTimeout();
    final long writeTimeoutMillis = server.config().getConnectionWriteTimeout();
    idleKeep.clear();
    idleOverflow.clear();
    boolean anyBusy = false;

    for (final HttpConnection c : server.allConnections()) {
      final ConnectionLifecycle.Snapshot state = c.lifecycle().snapshot();
      // an h2c connection's inRequest is only true during the upgrade window
      // (cleared at the Http2ConnectionRunner handoff); ALPN h2 never sets it.
      // busy state is requestsInProgress: streams in progress must not be
      // idle-closed mid-flight
      final boolean busy = state.busy();
      // a handed-off tunnel (websocket/CONNECT) is busy by flag but not by
      // traffic, and the idle-cap logic already treats it as idle once quiet,
      // so it must not pin the server in a permanently non-idle state
      //
      // "in flight right now" is not the same as "this server is busy": a
      // keep-alive fleet serving short requests has an empty in-flight set at
      // most sampled instants, so the pass was being queued on every cleaner
      // tick of a fully loaded server. a connection that moved bytes inside
      // the recent-activity window is traffic even between requests
      anyBusy |= !state.streamsHandedOff() && (busy || now - c.lastActivityTime() < idleDurationMillis / 4);
      if (closeIfTimedOut(c, state, now, busy, idleDurationMillis, requestTimeoutMillis, writeTimeoutMillis)) {
        continue;
      }
      handleIdleCandidate(c, state, now, busy, idleDurationMillis, maxIdleConnectionCount);
    }
    // enforce the idle connection count limit: close the OLDEST idle
    // connections beyond MAX_IDLE_CONNECTIONS. the enforcement existed
    // only as a comment before, so idle keep-alive connections (and
    // their buffers) were unbounded despite the config
    for (final HttpConnection c : idleOverflow) {
      server.logger().log(java.lang.System.Logger.Level.DEBUG, "closing idle connection (over max idle limit)");
      // for a handed-off tunnel (websocket/CONNECT) this close is an
      // abnormal shutdown from the peer's perspective: the tunnel's
      // read blocks in the socket read and surfaces the close as EOF,
      // which the websocket close chain handles (its close path is
      // hardened by WebSocketDoubleCloseTest)
      server.closeConnection(c, false);
    }
    // a registry of quiet connections is the only observable form of "this server
    // has gone idle": keep-alive sockets stay open, so connectionClosed() may
    // never fire and the reclaim would otherwise never be queued
    if (!anyBusy) {
      server.armIdleReclaim();
    }
  }

  /** returns true when the connection was closed by a timeout check */
  private boolean closeIfTimedOut(final HttpConnection c, final ConnectionLifecycle.Snapshot state, final long now,
      final boolean busy, final long idleDurationMillis, final long requestTimeoutMillis, final long writeTimeoutMillis) {
    // a single socket write blocked in the kernel has no OS timeout: a peer
    // that stopped reading parks the writer until this bound (or
    // request.timeout for a request exchange) closes the socket underneath it.
    // closing unblocks the writer; nothing else can
    if (writeTimeoutMillis != ServerConfig.UNLIMITED && c.writeAgeMillis(now) >= writeTimeoutMillis) {
      server.logger().log(java.lang.System.Logger.Level.WARNING, "closing connection due to stalled write");
      server.closeConnection(c, false);
      return true;
    }
    if (state.drainingAt() != 0 && now - state.drainingAt() >= idleDurationMillis / 2) {
      server.closeConnection(c, false);
      return true;
    }
    if (now - c.lastActivityTime >= idleDurationMillis && !busy) {
      server.logger().log(java.lang.System.Logger.Level.DEBUG, "closing idle connection");
      server.closeConnection(c, false);
      return true;
    }
    // streamsHandedOff (websocket/CONNECT tunnels) is NOT a "request": a quiet
    // websocket session is legal (app-level keepalive), but inRequest=true made
    // it look stalled and the cleaner killed it at request.timeout
    if (requestTimeoutMillis != ServerConfig.UNLIMITED && busy && !state.streamsHandedOff()
        && (now - c.lastActivityTime >= requestTimeoutMillis || oldestStreamAge(state, now) >= requestTimeoutMillis
            || c.requestAgeMillis(now) >= requestTimeoutMillis)) {
      server.logger().log(java.lang.System.Logger.Level.WARNING, "closing connection due to request processing time");
      server.closeConnection(c, false);
      return true;
    }
    return false;
  }

  private void handleIdleCandidate(final HttpConnection c, final ConnectionLifecycle.Snapshot state, final long now,
      final boolean busy, final long idleDurationMillis, final int maxIdleConnectionCount) {
    // idle but not yet closeable. h2 releases every buffer directly
    // under its own lock. h1 output staging shrinks at the
    // request boundary instead: a parked h1 connection is blocked
    // in read() and has no safe point here. a shrink flagged at idle
    // time only lands on the next fill, which never arrives during
    // the idle window, and swapping the buffer out from under a live
    // virtual thread races its writes. the h1
    // reader still shrinks its own input/line buffers at that same
    // request boundary
    if (!busy && now - c.lastActivityTime >= idleDurationMillis / 4 && state.hasHttp2()) {
      c.shrinkBuffers();
    }
    if (maxIdleConnectionCount != ServerConfig.UNLIMITED && (!busy || state.streamsHandedOff())
        && now - c.lastActivityTime() >= idleDurationMillis / 2) {
      // candidate for the idle-count cap. recency of
      // lastActivityTime is the additional signal that an h2
      // connection is still serving: without it the cap would
      // count - and eventually close - ACTIVE h2 connections.
      // the busy check matches the main idle-close branch:
      // without it the cap sweep killed quiet-but-busy h2
      // streams (a handler mid-DB-query sorted as the "oldest
      // idle" and was closed preferentially once the cap was
      // exceeded)
      //
      // handed-off connections (websocket 101 / CONNECT tunnels)
      // are ALWAYS busy - inRequest stays true for the tunnel's
      // whole lifetime - yet they are deliberately exempt from
      // the idle-close above (a quiet websocket session is
      // legal). the idle CAP is different: without counting
      // quiet tunnels, connection.maxIdleCount was unbounded for
      // websockets (N quiet sessions = N retained buffers and
      // stacks, forever). their activity clock still runs (WS
      // reads/writes flow through the activity-tracking stream
      // chain), so a tunnel counts toward the cap only after
      // IDLE_INTERVAL/2 with no traffic in either direction -
      // an actively-pushing or chattering websocket never counts
      offerIdle(idleKeep, idleOverflow, c, maxIdleConnectionCount);
    }
  }

  /**
   * static so the snapshot-vs-live-key regression test can drive the cap
   * logic directly: the candidate's activity time is read ONCE into the
   * heap entry, and every comparison uses heap snapshots
   */
  static void offerIdle(final PriorityQueue<IdleCandidate> idleKeep, final List<HttpConnection> idleOverflow,
      final HttpConnection candidate, final int maxIdleConnectionCount) {
    final IdleCandidate entry = new IdleCandidate(candidate, candidate.lastActivityTime);
    if (idleKeep.size() < maxIdleConnectionCount) {
      idleKeep.add(entry);
      return;
    }
    final IdleCandidate oldestKept = idleKeep.peek();
    if (oldestKept != null && entry.lastActivityTime > oldestKept.lastActivityTime) {
      final IdleCandidate evicted = idleKeep.poll();
      if (evicted != null) {
        idleOverflow.add(evicted.connection);
      }
      idleKeep.add(entry);
    } else {
      idleOverflow.add(candidate);
    }
  }

}
