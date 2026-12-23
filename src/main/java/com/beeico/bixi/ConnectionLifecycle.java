package com.beeico.bixi;

import com.beeico.bixi.http2.internal.Http2Connection;

/**
 * Single owner of a connection's lifecycle flags. All writes go through named transitions in this
 * class; cleaner/stop readers use a consistent {@link Snapshot} or the read-only predicates instead
 * of observing several independent fields.
 */
final class ConnectionLifecycle {

  enum State {
    IDLE,
    IN_REQUEST,
    TUNNEL,
    CLOSED
  }

  /** consistent read-only view used by cleaner/stop decisions */
  record Snapshot(State state, boolean inRequest, boolean streamsHandedOff, boolean closed, long requestStartedAt,
      long drainingAt, Http2Connection http2) {

    boolean busy() {
      return inRequest || (http2 != null && http2.requestsInProgress.get() > 0);
    }

    boolean hasHttp2() {
      return http2 != null;
    }

  }

  private final Object closeLock = new Object();

  private volatile boolean closed;

  private volatile boolean inRequest;

  private volatile long requestStartedAt;

  private volatile boolean streamsHandedOff;

  private volatile long drainingAt;

  private volatile Http2Connection http2;

  boolean isClosed() { return closed; }

  /** one-shot close ownership; true for exactly one caller */
  boolean tryBeginClose() {
    synchronized (closeLock) {
      if (closed) {
        return false;
      }
      closed = true;
      return true;
    }
  }

  boolean isInRequest() { return inRequest; }

  void beginRequest() {
    inRequest = true;
    requestStartedAt = System.currentTimeMillis();
  }

  void endRequest() {
    inRequest = false;
    requestStartedAt = 0;
  }

  void beginRequestClock() {
    requestStartedAt = System.currentTimeMillis();
  }

  void endRequestClock() {
    requestStartedAt = 0;
  }

  long requestAgeMillis(long now) {
    long started = requestStartedAt;
    return started == 0 ? 0 : now - started;
  }

  boolean isStreamsHandedOff() { return streamsHandedOff; }

  void markStreamsHandedOff() {
    streamsHandedOff = true;
  }

  long drainingAt() {
    return drainingAt;
  }

  void markDraining() {
    drainingAt = System.currentTimeMillis();
  }

  void clearDraining() {
    drainingAt = 0;
  }

  Http2Connection http2() {
    return http2;
  }

  void attachHttp2(Http2Connection connection) {
    this.http2 = connection;
  }

  boolean isBusy() {
    Http2Connection h2 = http2;
    return inRequest || (h2 != null && h2.requestsInProgress.get() > 0);
  }

  State state() {
    if (closed) {
      return State.CLOSED;
    }
    if (streamsHandedOff) {
      return State.TUNNEL;
    }
    return inRequest ? State.IN_REQUEST : State.IDLE;
  }

  Snapshot snapshot() {
    return new Snapshot(state(), inRequest, streamsHandedOff, closed, requestStartedAt, drainingAt, http2);
  }

}
