package com.beeico.bixi.http2.internal;

import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.PreRenderedResponse;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;
import com.beeico.bixi.http2.frame.AbstractBaseFrame;
import com.beeico.bixi.http2.frame.DataFrame;
import com.beeico.bixi.http2.frame.DataFrameBodyPool;
import com.beeico.bixi.http2.frame.FrameFlag;
import com.beeico.bixi.http2.frame.FrameFlag.FlagSet;
import com.beeico.bixi.http2.frame.FrameHeader;
import com.beeico.bixi.http2.frame.FrameType;
import com.beeico.bixi.http2.frame.ResetStreamFrame;
import com.beeico.bixi.http2.frame.SettingEntry;
import com.beeico.bixi.http2.frame.SettingId;
import com.beeico.bixi.http2.frame.WindowUpdateFrame;
import com.beeico.bixi.http2.hpack.HpackContext;
import com.beeico.bixi.internal.UnsyncedBufferedOutputStream;

import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/** Http2Stream. */
public class Http2Stream {

  /** ON_STREAM_SUFFIX. */
  private static final String ON_STREAM_SUFFIX = " on stream ";

  /** STREAM_PREFIX. */
  private static final String STREAM_PREFIX = "stream ";

  /** reset. */
  private static final String RESET_NO_FRAMES = " was reset (no further frames allowed, RFC 7540 5.1)";

  /** streamId. */
  private final int streamId;

  /** boxed once per stream for the CHM registry remove in close() */
  private final Integer registryKey;

  // needs to be accessible for connection to adjust based on SettingsFrame
  /** AtomicLong. */
  final AtomicLong sendWindow = new AtomicLong(SettingEntry.INITIAL_WINDOW_SIZE);

  /** AtomicLong. */
  private final AtomicLong receiveWindow = new AtomicLong(SettingEntry.INITIAL_WINDOW_SIZE);

  /** initialWindowSize. */
  private final int initialWindowSize;

  /** request method is fixed after HEADERS dispatch; cache HEAD once per stream */
  private final boolean headRequest;

  /** snapshotted :path for the reader-thread pre-rendered inline lookup */
  private final String requestPath;

  /**
   * auto-tuned stream-window target: starts at the advertised initial window
   * and doubles (bounded by {@link ServerConfig#getHttp2AutoTuneMaxWindowSize()}) as
   * the client keeps sending. written only by the reader (the growth is
   * arrival-driven), but READ cross-thread by the handler's recovery path
   * (releaseBuffer's low-watermark check), hence volatile: a stale read is
   * still safe (the target only grows and is frozen while gated, so stale =
   * smaller = earlier recovery), but the race would be unbounded without
   * the happens-before edge. frozen while {@link #windowGated} is set:
   * growth driven by ARRIVAL bytes would let an unbounded slow-handler
   * queue feed its own doubling
   */
  private volatile int streamWindowTarget;

  /** cached replenish threshold; recomputed only when streamWindowTarget grows */
  private volatile int replenishThreshold;

  /** per-server auto-tune cap, read once instead of per DATA frame */
  private final int autoTuneCap;

  /** DATA payload bytes received since the last growth; reader-thread-confined */
  private long streamBytesSinceGrowth;

  /**
   * set by the reader when it withheld stream-window credit because the
   * handler was not keeping up (DataIn holding more than the gate). cleared
   * by the handler's consumption-side recovery path when it drains back
   * below the low watermark. volatile: read on the reader fast path and by
   * the handler thread, written by both
   */
  private volatile boolean windowGated;

  /** connection. */
  private final Http2Connection connection;

  /** logger. */
  private final Logger logger;

  /** package-private so internal tests can drive the inline-credit paths */
  final com.beeico.bixi.internal.UnsyncedBufferedOutputStream outputStream;

  /** dataIn. */
  private final DataIn dataIn;

  /** handler. */
  private final Http2Connection.StreamHandler handler;

  /** requestHeaders. */
  private final HeaderMap requestHeaders;

  /** HeaderMap. */
  private final HeaderMap responseHeaders = new HeaderMap(16);

  /** AtomicBoolean. */
  private final AtomicBoolean headersSent = new AtomicBoolean(false);

  /** thread. */
  private volatile Thread thread;

  /** STREAM_OPEN. */
  private static final int STREAM_OPEN = 1;

  /** HALF_CLOSED_REMOTE. */
  private static final int HALF_CLOSED_REMOTE = 2;

  /** OUTPUT_CLOSED. */
  private static final int OUTPUT_CLOSED = 4;

  /** RESET_RECEIVED. */
  private static final int RESET_RECEIVED = 8;

  /** one-shot close election: the owner tears down runs; a reset can still unblock it */
  private static final int CLOSE_CLAIMED = 16;

  /**
   * explicit stream lifecycle flags (single owner for transitions; readers get one atomic
   * snapshot). OPEN is cleared by close(); remote END_STREAM sets HALF_CLOSED_REMOTE; local
   * output close sets OUTPUT_CLOSED; peer/server RST sets RESET_RECEIVED.
   */
  private final AtomicInteger state = new AtomicInteger(STREAM_OPEN);

  /**
   * one-shot guard for the reader thread only: performRequest() is called
   * from the connection reader as it completes a HEADERS block, so a
   * plain boolean is enough - no need for an AtomicBoolean per stream.
   */
  private boolean handlingRequest;

  /**
   * the handler thread currently blocked writing (flow control); woken
   * when a WINDOW_UPDATE or a SETTINGS window growth arrives so it does
   * not have to wait out the 50ms safety-net park
   */
  private volatile Thread writerThread;

  /**
   * Reader-thread-only state for the pre-rendered inline fast path. When a
   * small immutable response is served on the reader, we atomically reserve
   * its body length from BOTH flow-control windows before dispatch. That
   * credit is recorded here and consumed by {@code Http2OutputStream.write()}
   * instead of parking: the reader is the only thread that can process the
   * WINDOW_UPDATE that would unpark a writer, so a park on the reader would
   * wedge the connection forever. -1 means "not inline" (normal VT path).
   */
  private long inlinePrepaidCredit = -1;

  /** dataInSize. */
  private long dataInSize;

  /**
   * arrival minus consumption for this stream's DataIn, the parse-side
   * credit's OOM vector: with credit returned at the parse site the client's
   * window never runs out, so a handler slower than the wire can accumulate
   * an unbounded arrived-but-unconsumed queue. this counter is that backlog
   * in bytes. RMW'd by the reader (enqueue) and the handler (release), hence
   * atomic; a transient one-frame over/under-count from the two sides'
   * independent arithmetic is harmless against the 2x-window GATE (the gate
   * is a heuristic bound, not exact accounting). reader by the gates on both
   * threads
   */
  final AtomicLong dataInBacklog = new AtomicLong();

  /**
   * the request's declared Content-Length, snapshotted ONCE at construction: a
   * per-call read races the handler
   * thread's {@code request.setNormalized("Host", authority)} (Http2ConnectionRunner.handleStream)
   * - the two touch the same HeaderMap/OpenAddressingTable from two
   * threads with no synchronization, so the END_STREAM check could see a
   * torn resize (an error tearing down the connection) or miss the entry
   * and silently skip the RFC 7540 8.1.2.6 content-length consistency check
   * (a request-smuggling gap). the constructor runs on the reader thread
   * before the stream is published, so the snapshot is race-free; the
   * framework does not read the table from the reader after dispatch
   */
  private final long expectedSize;

  /**
   * one-shot guard for the SERVER side of the same rule RFC 7540 6.4 states:
   * at most one RST_STREAM may ever go out per stream. reset paths nest
   * (a trailer content-length mismatch resets inside completeTrailer, and the
   * stale-HEADERS handling around it resets again), and a second RST on a
   * stream the peer already forgets is itself a protocol violation. the flag
   * is atomic because the two senders are the reader thread (stale frames)
   * and the handler thread (a failed header write), and a check-then-set
   * between them could still put two frames on the wire
   */
  private final java.util.concurrent.atomic.AtomicBoolean serverRstSent = new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * one-shot guard releasing this stream's requestsInProgress accounting: the release must happen
   * exactly once, whether it
   * goes through the output-stream close path (handler thread) or the RST
   * early-return path (reader thread) - a RST path that skipped the
   * release would leave requestsInProgress above 0 forever, disabling the
   * connection-level final flush for the connection's
   * remaining lifetime
   */
  private final java.util.concurrent.atomic.AtomicBoolean counted = new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * wall-clock time this stream began occupying the connection, read by the
   * cleaner for the h2 request.timeout bound (see Http2Connection.oldestStreamAge). the same
   * source as HttpConnection.lastActivityTime, never updated afterwards
   */
  final long createdAt = System.currentTimeMillis();

  private int replenishThresholdFor(final int target) {
    return Http2Connection.replenishThresholdFor(target, connection.config.getHttp2MaxFrameSize());
  }

  private boolean hasState(final int bit) {
    return (state.get() & bit) != 0;
  }

  private void addState(final int bit) {
    state.getAndUpdate(s -> s | bit);
  }

  private void clearState(final int bit) {
    state.getAndUpdate(s -> s & ~bit);
  }

  private boolean isOpenState() { return hasState(STREAM_OPEN); }

  private boolean isHalfClosedRemote() { return hasState(HALF_CLOSED_REMOTE); }

  private boolean isResetReceived() { return hasState(RESET_RECEIVED); }

  private void setHalfClosed(final boolean halfClosed) {
    if (halfClosed) {
      addState(HALF_CLOSED_REMOTE);
    } else {
      clearState(HALF_CLOSED_REMOTE);
    }
  }

  /** Http2Stream. */
  public Http2Stream(final int streamId, final Http2Connection connection, final HeaderMap requestHeaders,
      final Http2Connection.StreamHandler handler) {
    this.streamId = streamId;
    this.registryKey = streamId;
    this.connection = connection;
    this.autoTuneCap = connection.config.getHttp2AutoTuneMaxWindowSize();
    this.logger = connection.logger;
    this.requestHeaders = requestHeaders;
    this.handler = handler;
    this.dataIn = new DataIn();
    // snapshot before the stream is published: see the field comment - the
    // handler thread mutates requestHeaders ("Host"), the reader must not
    // read it after dispatch
    this.expectedSize = parseExpectedSize(requestHeaders);
    this.headRequest = "HEAD".equals(requestHeaders.getFirstNormalized(":method"));
    // snapshot the path for the reader-thread pre-rendered lookup: the
    // handler thread mutates requestHeaders after dispatch
    this.requestPath = requestHeaders.getFirstNormalized(":path");
    // the stream level buffer bounds the DATA frame size: use 16KB (the
    // default max frame size) so small writes coalesce into full frames
    // instead of 1KB frames with per frame header overhead
    this.outputStream = new UnsyncedBufferedOutputStream(new Http2OutputStream(), connection.pollStreamBuffer());
    var setting = connection.getRemoteSettings().get(SettingId.SETTINGS_INITIAL_WINDOW_SIZE);
    if (setting != null) {
      sendWindow.set((int) setting.value);
    }
    setting = connection.getLocalSettings().get(SettingId.SETTINGS_INITIAL_WINDOW_SIZE);
    if (setting != null) {
      receiveWindow.set((int) setting.value);
      initialWindowSize = (int) setting.value;
    } else {
      initialWindowSize = (int) SettingEntry.INITIAL_WINDOW_SIZE;
    }
    streamWindowTarget = initialWindowSize;
    replenishThreshold = replenishThresholdFor(streamWindowTarget);
    if (logger.isLoggable(Level.TRACE)) {
      logger.log(Level.TRACE, () -> "new stream, send window size " + sendWindow.get() + ", receive window size "
          + receiveWindow.get() + ON_STREAM_SUFFIX + streamId);
    }
  }

  /** serverConfig. */
  public ServerConfig serverConfig() {
    return connection.config;
  }

  public HeaderMap getRequestHeaders() { return requestHeaders; }

  public HeaderMap getResponseHeaders() { return responseHeaders; }

  @Override
  public String toString() {
    return connection.httpConnection.toString() + " stream " + streamId;
  }

  /** isOpen. */
  public boolean isOpen() { return isOpenState(); }

  /** isHalfClosed. */
  public boolean isHalfClosed() { return isHalfClosedRemote(); }

  /** getSSLSession. */
  public SSLSession getSSLSession() { return connection.httpConnection.getSSLSession(); }

  /** API view: unknown lengths are -1; invalid internal -2 is not leaked. */
  public long expectedContentLength() {
    return expectedSize < 0 ? -1 : expectedSize;
  }

  /** -1 = none declared, -2 = unparsable (forces a mismatch on END_STREAM) */
  private static long parseExpectedSize(final HeaderMap headers) {
    final String value = headers.getFirstNormalized("Content-length");
    if (value != null) {
      // single ASCII digit is by far the common case (content-length: 0/1)
      // and avoids Long.parseLong's validation + possible exception path
      final int n = value.length();
      if (n == 1) {
        final char c = value.charAt(0);
        if (c >= '0' && c <= '9') {
          return (long) c - '0';
        }
      }
      try {
        return Long.parseLong(value);
      } catch (NumberFormatException e) {
        // an invalid length forces a mismatch on END_STREAM so the stream
        // is reset, instead of an uncaught NumberFormatException
        return -2;
      }
    }
    return -1;
  }

  private boolean claimClose() {
    for (;;) {
      final int s = state.get();
      if ((s & CLOSE_CLAIMED) != 0) {
        return false;
      }
      if (state.compareAndSet(s, s | CLOSE_CLAIMED)) {
        return true;
      }
    }
  }

  /**
   * remove the stream from the connection registry and remember its terminal
   * state for late frames. recordClosedStream runs before the registry removal
   * so a reader that misses the map entry still finds the tombstone.
   */
  private void unregisterStream() {
    final boolean serverRst = serverRstSent.get();
    connection.recordClosedStream(streamId, serverRst, !serverRst && isResetReceived(), isHalfClosedRemote());
    // remove() returns the removed stream (null when already removed)
    if (connection.http2Streams.remove(registryKey) != null) {
      // this stream's DataIn backlog just left the connection total: when
      // the connection window is gated, re-check the recovery condition now
      // (a closed/reset stream never runs the consumption-side release)
      onUnregister();
    }
  }

  private void releaseResetCountersAndFlush() {
    if (releaseCounters() && connection.requestsInProgress.get() == 0) {
      // this release emptied the connection: flush now (the normal path's
      // lastRequest flush never runs for a stream torn down by RST, so
      // earlier streams' buffered responses sat in the connection buffer
      // until the 1s idle ping - or forever with pings disabled)
      try {
        connection.lock();
        try {
          connection.outputStream.flush();
        } finally {
          connection.unlock();
        }
      } catch (IOException e) {
        logger.log(Level.DEBUG, () -> "final flush after RST failed on stream " + streamId);
      }
    }
  }

  /** close. */
  public void close() {
    if (!claimClose()) {
      // another closer owns the output teardown (typically the handler blocked
      // in outputStream.close waiting for flow control). a reset must still
      // tear the stream down promptly and wake that writer: otherwise the
      // stream stays counted in the registry and the writer stays parked.
      if (isResetReceived()) {
        abortOnResetWithoutClaim();
      }
      return;
    }
    if (isResetReceived()) {
      closeOnReset();
      return;
    }
    closeNormally();
  }

  private void interruptHandler(final Thread handlerThread) {
    if (handlerThread != null && handlerThread != Thread.currentThread()) {
      handlerThread.interrupt();
    }
  }

  private void abortOnResetWithoutClaim() {
    clearState(STREAM_OPEN);
    unregisterStream();
    releaseResetCountersAndFlush();
    wakeupWriter();
    interruptHandler(thread);
  }

  private void closeOnReset() {
    clearState(STREAM_OPEN);
    unregisterStream();
    // the stream was reset - by the peer or by a server failure path,
    // both set this flag: do NOT flush the stream buffer.
    // flushing would route the buffered bytes through write(), whose
    // rstReceived guard throws - and the catch below escalated that
    // into a whole-connection close. the reset cancelled the exchange:
    // the bytes are unwanted (RFC 7540 5.1).
    try {
      dataIn.close();
    } catch (IOException e) {
      logger.log(Level.DEBUG, () -> "error closing dataIn on reset stream " + streamId);
    }
    releaseResetCountersAndFlush();
    interruptHandler(thread);
  }

  private void closeNormally() {
    if (logger.isLoggable(Level.TRACE)) {
      logger.log(Level.TRACE, () -> "closing stream " + streamId);
    }
    try {
      dataIn.close();
      // outputStream.close writes any buffered body and the END_STREAM frame.
      // the stream stays registered while that write blocks on flow control:
      // SETTINGS/WINDOW_UPDATE must still find it in the registry, and its
      // slot must count against maxConcurrentStreams until the response is
      // actually finished.
      outputStream.close();
      interruptHandler(thread);
    } catch (IOException e) {
      if (!connection.isClosed() && !isResetReceived()) {
        connection.close();
        logger.log(connection.httpConnection.requestCount() > 0 ? Level.WARNING : Level.DEBUG,
            "IOException closing http2 stream", e);
      }
    } finally {
      clearState(STREAM_OPEN);
      unregisterStream();
      // return the stream buffer to the connection pool: sequential
      // streams on a connection reuse it instead of allocating 16KB
      // per stream (at high h2 RPS this dominates young-gen allocation).
      // only the stream's own writer may detach it (or an inline response
      // running on this very thread): a reader-thread close races a
      // handler still appending, and the recycled array would carry that
      // handler's late bytes into the next stream that borrows it - the
      // same hazard the rstReceived branch documents
      final Thread handlerThread = thread;
      if (handlerThread == null || Thread.currentThread() == handlerThread) {
        connection.offerStreamBuffer(outputStream.detachBuffer());
      }
    }
  }

  /**
   * a trailer HEADERS block was received on this open stream: its contents
   * are discarded by the connection; if it carried END_STREAM the stream
   * is half closed
   */
  void receiveTrailer(final boolean endStream) {
    if (endStream) {
      final long expected = expectedSize;
      if (expected != -1 && dataInSize != expected) {
        // RFC 7540 8.1.2.6: a content-length mismatch is a stream
        // error regardless of which frame carries END_STREAM - the
        // DATA path enforces this, the trailer path must too, or a
        // short body is silently treated as the complete request
        try {
          resetAndClose(Http2ErrorCode.PROTOCOL_ERROR);
        } catch (IOException e) {
          logger.log(Level.DEBUG, () -> "error resetting stream " + streamId + " on content-length mismatch", e);
        }
        return;
      }
      addState(HALF_CLOSED_REMOTE);
      dataIn.wakeupReader();
    }
  }

  /**
   * reset the stream and close it. ordering invariants: rstReceived must
   * be set before close() - close() flushes the stream buffer and must not
   * emit frames for a stream the server just reset (RFC 7540 5.1 closed
   * state); halfClosed must be set before close() so the data input does
   * not block waiting for more data on a reset stream
   */
  void resetAndClose(final Http2ErrorCode code) throws IOException {
    try {
      sendResetOnce(code);
    } finally {
      // a failed RST socket write must not skip the local teardown: that
      // is the same leak this path exists to plug (registered stream and
      // its in-progress slot), and the write failing means the connection
      // is going down with or without it
      closedAfterReset();
    }
  }

  /**
   * finish a server-initiated reset locally: the RST frame itself belongs to
   * the caller (the stale-HEADERS path sends it at DETECTION time, before the
   * block has even been decoded). without this the stream stays registered,
   * keeps its requestsInProgress slot while the handler writes DATA into a
   * stream the peer already forgets, and - with request.timeout set - ages
   * the whole connection into a cleaner teardown
   */
  void closedAfterReset() {
    serverRstSent.set(true);
    addState(RESET_RECEIVED);
    addState(HALF_CLOSED_REMOTE);
    close();
  }

  /**
   * send the stream's one allowed RST_STREAM; false when one already went out.
   * does NOT close the stream locally - the caller decides when the teardown
   * runs (the stale-HEADERS path must decode the pending HPACK block first)
   */
  boolean sendResetOnce(final Http2ErrorCode code) throws IOException {
    if (!serverRstSent.compareAndSet(false, true)) {
      return false;
    }
    connection.sendResetStream(code, streamId);
    return true;
  }

  /**
   * release this stream's in-progress accounting; true when this call was
   * the one that released it
   */
  boolean releaseCounters() {
    if (!counted.compareAndSet(false, true)) {
      return false;
    }
    connection.requestsInProgress.decrementAndGet();
    return true;
  }

  /**
   * true while this stream still holds one of the connection's
   * requestsInProgress slots. the cleaner judges request processing time
   * against these only: a registered stream whose handler already finished
   * (waiting on a slow client to read) is not a request in progress
   */
  boolean holdsRequestSlot() {
    return !counted.get();
  }

  /** processFrame. */
  public void processFrame(final AbstractBaseFrame frame) throws Http2Exception, IOException {
    switch (frame.getHeader().type()) {
      case HEADERS, CONTINUATION:
        onHeadersFrame(frame);
        break;
      case DATA:
        onDataFrame((DataFrame) frame);
        break;
      case RST_STREAM:
        onResetFrame((ResetStreamFrame) frame);
        break;
      case WINDOW_UPDATE:
        onWindowUpdateFrame((WindowUpdateFrame) frame);
        break;
      default:
        break;
    }
  }

  private void onHeadersFrame(final AbstractBaseFrame frame) throws Http2Exception, IOException {
    if (isHalfClosedRemote()) {
      // stream error (RFC 7540 5.1): reset the stream, not the
      // connection - and close it locally too. a bare reset left the
      // stream registered: every later frame on it sent another RST
      // (RFC 7540 6.4 allows one), and the handler kept holding its
      // requestsInProgress slot for work on a stream the peer forgets
      resetAndClose(Http2ErrorCode.STREAM_CLOSED);
      return;
    }
    // END_STREAM is only defined on HEADERS (RFC 7540 6.10: a
    // CONTINUATION frame carries only END_HEADERS). bit 0x1 on a
    // CONTINUATION is an undefined flag that MUST be ignored (4.1) -
    // honoring it truncated the request body to EOF. the legitimate
    // END_STREAM of a split block is preserved via pendingEndStream
    // in the connection's block assembly
    setHalfClosed(frame.getHeader().type() == FrameType.HEADERS && frame.getHeader().flags().contains(FrameFlag.END_STREAM));
    if (isHalfClosedRemote()) {
      // RFC 7540 8.1.2.6: a HEADERS frame carrying END_STREAM IS the
      // end of the request - a declared Content-length with no DATA
      // frames is a mismatch (request-smuggling differential), same
      // check the DATA and trailer paths run
      final long expected = expectedSize;
      if (expected != -1 && dataInSize != expected) {
        resetAndClose(Http2ErrorCode.PROTOCOL_ERROR);
        return;
      }
    }
    performRequest();
  }

  /** returns true when the DATA frame passed admission and may be enqueued */
  private boolean checkDataFrameAdmission(final DataFrame dataFrame) throws IOException {
    if (isHalfClosedRemote()) {
      // DATA after the request was complete: stream error, reset once
      // and close locally (see the HEADERS branch above for why a bare
      // reset is not enough)
      resetAndClose(Http2ErrorCode.STREAM_CLOSED);
      return false;
    }
    if (!isOpenState()) {
      sendResetOnce(Http2ErrorCode.PROTOCOL_ERROR);
      return false;
    }
    // stream level flow control accounting happens on receipt and uses
    // the full frame payload length (including PADDED bytes, RFC 7540 6.9);
    // the window is re-opened as the handler consumes the data
    if (receiveWindow.addAndGet(-dataFrame.getHeader().length()) < 0) {
      // the peer sent beyond the stream flow control window
      resetAndClose(Http2ErrorCode.FLOW_CONTROL_ERROR);
      return false;
    }
    return true;
  }

  private void tuneStreamWindow(final int frameLength) {
    // activity-driven auto-tune (same policy as the connection window):
    // a full window's worth received since the last growth doubles the
    // target. with parse-side credit the growth flows to the client in
    // the SAME replenishment (the target bump IS the credit), so a
    // window-cycling client's bursts stop paying a round trip per window.
    // frozen while gated: arrival-driven growth would let a slow
    // handler's backlog feed its own doubling
    streamBytesSinceGrowth += frameLength;
    final int currentWindowTarget = streamWindowTarget;
    if (autoTuneCap > 0 && !windowGated && currentWindowTarget < autoTuneCap && streamBytesSinceGrowth >= currentWindowTarget) {
      streamWindowTarget = (int) Math.min(currentWindowTarget * 2L, autoTuneCap);
      replenishThreshold = replenishThresholdFor(streamWindowTarget);
      streamBytesSinceGrowth = 0;
    }
  }

  private void onDataFrame(final DataFrame dataFrame) throws IOException {
    // RFC 9113 8.1.2.6: DATA beyond the declared Content-Length is a
    // stream error, checked on every frame rather than deferred to
    // END_STREAM. Deferring hands the excess bytes to the handler and
    // never fires at all when the peer omits END_STREAM - exactly the
    // length-interpretation differential a front proxy smuggling
    // attack depends on.
    if (logger.isLoggable(Level.TRACE)) {
      logger.log(Level.TRACE, "received data frame, length " + dataFrame.body.length + ON_STREAM_SUFFIX + streamId);
    }
    if (!checkDataFrameAdmission(dataFrame)) {
      return;
    }
    tuneStreamWindow(dataFrame.getHeader().length());
    final long declared = expectedSize;
    if (declared >= 0 && dataInSize + dataFrame.body.length > declared) {
      resetAndClose(Http2ErrorCode.PROTOCOL_ERROR);
      return;
    }
    dataIn.enqueue(dataFrame.body);
    dataInSize += dataFrame.body.length;
    // opt-in request body cap, enforced incrementally for bodies
    // without a declared Content-Length (a declared length is
    // rejected up front at dispatch with a 413)
    final long bodySizeLimit = connection.config.getRequestMaxBodySize();
    if (bodySizeLimit != ServerConfig.UNLIMITED && dataInSize > bodySizeLimit) {
      resetAndClose(Http2ErrorCode.ENHANCE_YOUR_CALM);
      return;
    }
    // arrival-side stream credit: mirrors the connection window's
    // reader-thread policy (Http2Connection DATA case). credit granted
    // on consumption makes every window boundary a park/wake
    // round-trip chain: the client exhausts its stream window and
    // stops, the handler consumes and only then sends WINDOW_UPDATE,
    // and the resumed client pays another reader park/wake - inside
    // containers a JDK-poller wake costs ~1.4ms, which throttles a
    // 256KB single-stream upload to ~22ms. replenishing from the parse
    // site keeps the client's window open while the reader is hot, so
    // uploads pipeline like h1 bulk bodies.
    // memory bound: the queue is NOT bounded by "exactly that window" -
    // returning credit at ARRIVAL
    // means the client's window never runs out, so a handler slower
    // than the wire accumulates arrived-minus-consumed without limit.
    // the gate below withholds replenishment while the backlog is
    // above 2x the window target; the handler's recovery path
    // (DataIn.releaseBuffer) returns the window once it drains below
    // half the target, so a fast handler never touches the slow path
    // while a slow handler's queue is bounded at the gate
    replenishStreamWindow();
    if (dataFrame.getHeader().flags().contains(FrameFlag.END_STREAM)) {
      final long expected = expectedSize;
      if (expected != -1 && dataInSize != expected) {
        resetAndClose(Http2ErrorCode.PROTOCOL_ERROR);
        return;
      }
      addState(HALF_CLOSED_REMOTE);
      dataIn.wakeupReader();
    }
  }

  private void onResetFrame(final ResetStreamFrame resetFrame) {
    if (logger.isLoggable(Level.DEBUG)) {
      logger.log(Level.DEBUG, () -> "received reset stream " + resetFrame.errorCode + ", on stream " + streamId);
    }
    addState(HALF_CLOSED_REMOTE);
    addState(RESET_RECEIVED);
    close();
  }

  private void onWindowUpdateFrame(final WindowUpdateFrame frame) throws IOException {
    final int windowSizeIncrement = frame.getWindowSizeIncrement();
    if (windowSizeIncrement == 0) {
      // RFC 7540 6.9: a zero increment on a stream is a STREAM error -
      // resetting this stream only (throwing in the parse phase instead
      // escalates it to a connection GOAWAY, killing every concurrent
      // stream)
      resetAndClose(Http2ErrorCode.PROTOCOL_ERROR);
      return;
    }
    if (sendWindow.addAndGet(windowSizeIncrement) > Integer.MAX_VALUE) {
      // resetAndClose (not sendResetStream+close): rstReceived must
      // be set BEFORE close() so the reader-thread close neither
      // emits frames after the RST (RFC 7540 5.1 closed state),
      // parks in the flow-control wait (the reader is the only
      // thread that can process the WINDOW_UPDATE that would
      // unpark it - a permanent connection wedge), nor detaches a
      // buffer a handler thread may still be writing into
      resetAndClose(Http2ErrorCode.FLOW_CONTROL_ERROR);
      return;
    }
    // wake a writer blocked on the send window immediately
    wakeupWriter();
    if (logger.isLoggable(Level.DEBUG)) {
      logger.log(Level.DEBUG,
          () -> "received window update " + windowSizeIncrement + ", new size " + sendWindow.get() + ", on stream " + streamId);
    }
  }

  /**
   * reader-thread stream window replenishment, structurally identical to the
   * connection-level policy ({@link Http2Connection#sendWindowUpdate()}):
   * top the window back up to {@code streamWindowTarget} once it drops below
   * the threshold (half the target, floored at maxFrameSize, clamped to the
   * target so a maxFrameSize above the target can't produce a negative
   * increment). the flush after the frame write is load-bearing: the peer
   * may be parked with an exhausted window waiting for exactly this update.
   * padding credit folds in for free: the increment is target-relative, so
   * discarded padding octets need no accounting of their own.
   * <p>
   * the watermark gate is the memory bound for slow handlers: when DataIn
   * holds more than 2x the target the replenishment is WITHHELD and
   * {@link #windowGated} is set - the client's stream window then runs dry
   * on its own and the backlog stops growing at the gate (plus one in-flight
   * window). consumption-side recovery (DataIn buffer release) clears the
   * gate and returns the window once the backlog drains below half the
   * target. fast handlers keep 1-2 frames buffered and never trip the gate,
   * so their replenishment timing and increments are byte-identical to the
   * un-gated policy.
   * <p>
   * the lock-free pre-check (threshold + backlog gate) keeps the reader's
   * per-frame cost unchanged when no replenishment is due - taking the
   * connection lock on EVERY DATA frame would tax the fast path the parse-
   * side credit exists to keep hot. the accounting (the addAndGet + WU
   * frame write) then runs under the connection lock with a re-check: the
   * handler-side recovery can race this method, and a double credit would
   * over-authorize the client beyond the target
   */
  private void replenishStreamWindow() throws IOException {
    final int threshold = replenishThreshold;
    int current = (int) receiveWindow.get(); // bounded: window values fit int
    if (current >= threshold) {
      // nothing to replenish - the common per-frame case, lock-free
      return;
    }
    if (dataInBacklog.get() > 2L * streamWindowTarget) {
      // the handler is not keeping up: withhold the credit and let the
      // client's window drain. the recovery path re-opens it. no lock
      // needed to SET the flag - it is a hint, and the recovery re-checks
      // everything under the lock
      windowGated = true;
      if (logger.isLoggable(Level.TRACE)) {
        logger.log(Level.TRACE, STREAM_PREFIX + streamId + " gated: backlog " + dataInBacklog.get() + " vs 2x target "
            + (2L * streamWindowTarget) + ", receive window " + receiveWindow.get());
      }
      return;
    }
    connection.lock();
    try {
      // re-check under the lock: the recovery path may have already topped
      // the window up, or a concurrent growth may have changed the target
      current = (int) receiveWindow.get();
      final int increment = streamWindowTarget - current;
      if (increment <= 0) {
        // the configured window may also be below the RFC 7540 initial the
        // counter started from (a zero/negative increment is a protocol
        // error for the peer)
        return;
      }
      receiveWindow.addAndGet(increment);
      final WindowUpdateFrame frame = new WindowUpdateFrame(streamId, increment);
      frame.writeTo(connection.outputStream);
      connection.outputStream.flush();
      if (logger.isLoggable(Level.TRACE)) {
        logger.log(Level.TRACE, () -> "sent stream window update " + increment + ", receive window " + receiveWindow.get()
            + ON_STREAM_SUFFIX + streamId);
      }
    } finally {
      connection.unlock();
    }
  }

  /**
   * consumption-side recovery for the connection window: called by DataIn's
   * release path when the connection gate is set (any stream's handler
   * released a buffer - the connection total, not this stream's share,
   * decides). re-checks the combined backlog under the connection lock and
   * tops the connection window back up when the total is back below the
   * gate. also the re-check point when a stream CLOSES: a gated stream that
   * is unregistered takes its backlog out of the sum, and without this hook
   * the remaining parked senders would wait for a recovery that no running
   * handler ever triggers
   */
  void recoverConnectionWindow() throws IOException {
    connection.lock();
    try {
      if (!connection.connectionWindowGated) {
        return;
      }
      if (connection.totalDataInBacklog() > 2L * connection.windowTarget) {
        return;
      }
      connection.replenishGatedConnectionWindow();
      connection.connectionWindowGated = false;
    } finally {
      connection.unlock();
    }
  }

  /**
   * unregister hook: the stream is leaving the registry, so its DataIn
   * backlog leaves the connection total. when the connection window is
   * gated, re-check the total now - a reset/closed stream never runs the
   * consumption-side recovery, and without this re-check the client could
   * sit on a drained connection window while every remaining handler is
   * already parked (their next release would recover it, but a stream whose
   * handler finished without reading the body has no releases left)
   */
  void onUnregister() {
    try {
      if (connection.connectionWindowGated) {
        recoverConnectionWindow();
      }
    } catch (IOException e) {
      logger.log(Level.DEBUG, () -> "connection window recovery on unregister failed for stream " + streamId, e);
    }
  }

  /**
   * wake the handler thread if it is parked waiting for a flow-control
   * window. three callers: this stream's own WINDOW_UPDATE (processFrame),
   * connection-level WINDOW_UPDATE credit (a writer parked on the
   * connection window never sees its own stream's update, because its data
   * cannot be sent and so never generates client credit), and a
   * SETTINGS_INITIAL_WINDOW_SIZE growth
   */
  void wakeupWriter() {
    LockSupport.unpark(writerThread);
  }

  private void performRequest() throws IOException, Http2Exception {
    if (handlingRequest) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "already received headers for stream " + streamId);
    }
    handlingRequest = true;
    connection.httpConnection.incrementRequestCount();
    connection.requestsInProgress.incrementAndGet();

    final InputStream in = isHalfClosedRemote() ? InputStream.nullInputStream() : dataIn;

    // h2 reader fast path: a small immutable response registered via
    // createPreRendered can be served on THIS thread (no VT submit/park,
    // JFR's largest cost). Safe only because, before running any handler
    // code, we atomically reserve the full body length from BOTH flow-control
    // windows: write() then consumes that credit and never parks (the reader
    // is the sole WINDOW_UPDATE consumer and could not unpark itself), and
    // `thread` stays null so close()/RST cannot interrupt the reader. Any
    // reservation failure or a body-less request that still needs the VT
    // semantics falls through to the ordinary executor path unchanged.
    final PreRenderedResponse pre = isHalfClosedRemote() && connection.config.getHttp2PreRenderedInlineEnabled()
        ? handler.preRenderedFor(requestPath) : null;
    if (pre != null && tryReserveInline(pre.bodyLength())) {
      try {
        runRequest(in, true);
      } finally {
        refundInlineCredit();
      }
      return;
    }

    try {
      handler.getExecutor().execute(() -> runRequest(in, false));
    } catch (RejectedExecutionException shuttingDown) {
      // a stopped server's executor must end THIS stream, not the connection:
      // letting the exception escape into the reader loop turns it
      // into a connection teardown and drops every other in-flight stream.
      // resetAndClose, not a bare sendResetStream: the RST frame alone leaves
      // the stream registered with its requestsInProgress slot held, so the
      // stop drain's "0 in flight" gate never fires, the slot ages
      // oldestStreamAge forever, and (with request.timeout set) the cleaner
      // tears down the whole connection over one refused dispatch
      logger.log(Level.DEBUG, "http2 stream " + streamId + " refused, executor is shutting down");
      resetAndClose(Http2ErrorCode.REFUSED_STREAM);
    }
  }

  /**
   * Atomically reserve {@code bodyLen} bytes from both the stream and the
   * connection send windows for an inline pre-rendered write. Returns false
   * (having reserved nothing) if either window currently has too little
   * credit, or if the stream was reset/closed. Reservation is a CAS loop so
   * concurrent writers cannot steal the credit between check and claim; a
   * SETTINGS shrink that lands afterwards only reduces OTHER streams' credit
   * (ours is already deducted). Zero-length bodies need no credit.
   */
  boolean tryReserveInline(final int bodyLen) {
    if (isResetReceived() || !isOpenState() || connection.isClosed()) {
      return false;
    }
    if (bodyLen == 0) {
      // HEADERS-only response: no DATA, no window needed. still mark inline
      // so write()/close() know this stream is reader-owned.
      inlinePrepaidCredit = 0;
      return true;
    }
    while (true) {
      final long s = sendWindow.get();
      final long c = connection.sendWindow.get();
      if (s < bodyLen || c < bodyLen || isResetReceived() || !isOpenState() || connection.isClosed()) {
        return false;
      }
      if (sendWindow.compareAndSet(s, s - bodyLen)) {
        if (connection.sendWindow.compareAndSet(c, c - bodyLen)) {
          inlinePrepaidCredit = bodyLen;
          return true;
        }
        // stream credit claimed but connection claim lost: refund it
        sendWindow.addAndGet(bodyLen);
      }
    }
  }

  /** Return any prepaid credit the inline handler did not consume. */
  void refundInlineCredit() {
    final long left = inlinePrepaidCredit;
    inlinePrepaidCredit = -1;
    if (left > 0) {
      sendWindow.addAndGet(left);
      connection.sendWindow.addAndGet(left);
    }
  }

  private void runRequest(final InputStream in, final boolean inline) {
    if (!inline) {
      thread = Thread.currentThread();
    }
    try {
      handler.handleStream(this, in, outputStream);
    } catch (IOException ex) {
      logger.log(Level.DEBUG, "io exception on stream " + streamId, ex);
    } catch (Exception ex) {
      logger.log(Level.WARNING, "unexpected exception on stream " + streamId, ex);
    } finally {
      // close the stream even if the handler threw or forgot to
      // close the exchange, so counters are decremented and the
      // peer is not left waiting for END_STREAM
      close();
    }
  }

  /**
   * an interim (1xx) response: encoded and sent WITHOUT consuming the
   * headersSent latch and WITHOUT END_STREAM - the final response still
   * goes through writeResponseHeaders afterwards
   */
  public void writeInterimResponseHeaders() throws IOException {
    final var block = HpackContext.encodeHeaderBlock(responseHeaders, connection.headerBlockPool);
    connection.lock();
    try {
      block.writeFrames(connection.outputStream, connection.frameHeaderScratch, streamId, false,
          connection.remoteMaxFrameSize());
      connection.outputStream.flush();
    } finally {
      connection.unlock();
      // release only touches this block's own buffer/flag, so keep it
      // outside the connection critical section
      block.release();
    }
  }

  /** true when the request method was HEAD (body must be suppressed) */
  public boolean isHeadRequest() { return headRequest; }

  /**
   * @param closeStream if true, END_STREAM is set on the HEADERS frame and
   *          any later write to the stream fails - saves the trailing empty DATA
   *          frame
   */
  public void writeResponseHeaders(final boolean closeStream) throws IOException {
    if (headersSent.compareAndSet(false, true)) {
      try {
        // encode OUTSIDE the connection lock: the encoding is
        // stream-local, only the frame writes need mutual exclusion.
        // this shrinks the per-response critical section ~10x so
        // concurrent streams scale with cores
        final var block = HpackContext.encodeHeaderBlock(responseHeaders, connection.headerBlockPool);
        connection.lock();
        try {
          block.writeFrames(connection.outputStream, connection.frameHeaderScratch, streamId, closeStream,
              connection.remoteMaxFrameSize());
          if (closeStream) {
            addState(OUTPUT_CLOSED);
          }
        } finally {
          connection.unlock();
          // release only touches this block's own buffer/flag; doing it
          // after unlocking shortens the connection write critical section
          block.release();
        }
      } catch (IOException e) {
        // the response could not be encoded (e.g. missing :status):
        // fail this stream rather than leaving the request hanging.
        // the RST also closes the stream locally: without the flags the
        // caller's next write would emit DATA on a stream the peer
        // already forgets (RFC 7540 5.1), and the close path would
        // attempt a second header block. the teardown itself runs when
        // the caller chains into close(), which sees rstReceived and
        // releases the in-progress count
        addState(RESET_RECEIVED);
        addState(OUTPUT_CLOSED);
        try {
          sendResetOnce(Http2ErrorCode.INTERNAL_ERROR);
        } catch (IOException reset) {
          // the reset write failing on the same broken socket must not
          // displace the primary cause; the flags above already hold the
          // stream closed locally and the caller's close path releases it
          e.addSuppressed(reset);
        }
        throw e;
      }
    }
  }

  /** getLocalAddress. */
  public InetSocketAddress getLocalAddress() { return connection.httpConnection.getLocalAddress(); }

  /** getRemoteAddress. */
  public InetSocketAddress getRemoteAddress() { return connection.httpConnection.getRemoteAddress(); }

  /** Http2OutputStream. */
  class Http2OutputStream extends OutputStream {

    /** of. */
    private static final FlagSet END_STREAM = FlagSet.of(FrameFlag.END_STREAM);

    /**
     * CAS-guarded: the handler thread and the reader thread (RST_STREAM)
     * race into close(); only the winner may run the close body and
     * decrement requestsInProgress
     */
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * scratch for the single-byte write: avoids a byte[1] allocation
     * per call on the SSE-style handler path
     */
    private final byte[] single = new byte[1];

    private boolean isOutputClosed() { return hasState(OUTPUT_CLOSED); }

    /** flush the connection buffer under the connection lock */
    private void flushConnection() throws IOException {
      connection.lock();
      try {
        connection.outputStream.flush();
      } finally {
        connection.unlock();
      }
    }

    @Override
    public void write(final int b) throws IOException {
      single[0] = (byte) b;
      write(single, 0, 1);
    }

    @Override
    public void write(final byte[] b) throws IOException {
      write(b, 0, b.length);
    }

    @Override
    public void write(final byte[] b, int off, int len) throws IOException {
      // an inline pre-rendered response runs on the reader thread: its full
      // body credit was reserved before dispatch, so it must NEVER park (the
      // reader is the only thread that can process the WINDOW_UPDATE that
      // would wake it). normal VT writers keep the original park logic.
      final boolean inline = inlinePrepaidCredit >= 0;
      if (!inline) {
        awaitSendWindow();
      }
      if (isResetReceived()) {
        throw new IOException(STREAM_PREFIX + streamId + RESET_NO_FRAMES);
      }
      if (!headersSent.get()) {
        writeResponseHeaders(false);
      }
      if (isOutputClosed()) {
        handleOutputClosed();
        return;
      }
      while (len > 0) {
        // inline responses draw only on credit reserved up front; normal
        // writers draw on the live shared windows. a pre-rendered handler
        // writes exactly its declared body, so prepaid credit suffices.
        final int frameLen = computeFrameLength(len, inline);
        if (frameLen <= 0) {
          handleNoCredit(inline);
          continue;
        }
        if (!inline && !reserveConnectionCredit(frameLen)) {
          continue;
        }
        checkResetAfterReserve(frameLen, inline);
        writeDataFrame(b, off, frameLen, inline);
        off += frameLen;
        len -= frameLen;
        if (inline) {
          inlinePrepaidCredit -= frameLen;
        } else {
          sendWindow.addAndGet(-frameLen);
        }
        if (logger.isLoggable(Level.TRACE)) {
          logger.log(Level.TRACE, () -> "sent data frame, length " + frameLen + ", new send window " + sendWindow.get()
              + ON_STREAM_SUFFIX + streamId);
        }
      }
    }

    // test outside of lock so other streams can progress. the park is
    // bounded only as a safety net: a WINDOW_UPDATE (or stream close)
    // unparks the writer immediately. writerThread is recorded only
    // when parking: a volatile store on EVERY write() call was pure
    // overhead. the re-check after recording closes the
    // check-then-record race - a WINDOW_UPDATE landing between the
    // loop condition and the assignment unparks a stale writerThread
    // and would otherwise cost a full park despite the open window.
    // the 50ms bound is pure insurance for unknown races: both park
    // sites are woken by WINDOW_UPDATE (stream-level unparks this
    // writer, connection-level unparks every writer)
    private void awaitSendWindow() {
      // test outside of lock so other streams can progress. the park is
      // bounded only as a safety net: a WINDOW_UPDATE (or stream close)
      // unparks the writer immediately. writerThread is recorded only
      // when parking: a volatile store on EVERY write() call was pure
      // overhead. the re-check after recording closes the
      // check-then-record race - a WINDOW_UPDATE landing between the
      // loop condition and the assignment unparks a stale writerThread
      // and would otherwise cost a full park despite the open window.
      // the 50ms bound is pure insurance for unknown races: both park
      // sites are woken by WINDOW_UPDATE (stream-level unparks this
      // writer, connection-level unparks every writer)
      while (sendWindow.get() <= 0 && !connection.isClosed() && !isResetReceived()) {
        writerThread = Thread.currentThread();
        if (sendWindow.get() > 0) {
          break;
        }
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
      }
    }

    private void handleOutputClosed() throws IOException {
      if (headRequest) {
        // body suppressed for HEAD: the response already ended on the
        // HEADERS frame, and h1 discards such writes silently too. throwing
        // here made the output close flush throw inside Http2Stream.close()
        // and escalate to a whole-connection close (WARNING), killing every
        // multiplexed stream over a body the protocol says is absent
        return;
      }
      throw new IOException("output stream was closed during headers send");
    }

    private int computeFrameLength(final int len, final boolean inline) {
      // inline responses draw only on credit reserved up front; normal
      // writers draw on the live shared windows. a pre-rendered handler
      // writes exactly its declared body, so prepaid credit suffices.
      long available = inline ? inlinePrepaidCredit : Math.min(connection.sendWindow.get(), sendWindow.get());
      if (available > Integer.MAX_VALUE) {
        // a window at or above 2^31 is an overflow state pending
        // connection teardown: clamp instead of letting the int
        // cast wrap negative (a negative _len with a positive
        // long re-check hot-spins this loop without ever parking)
        available = Integer.MAX_VALUE;
      }
      return (int) Math.min(Math.min(len, connection.remoteMaxFrameSize()), available);
    }

    private void handleNoCredit(final boolean inline) throws IOException {
      if (inline) {
        // would only happen if a pre-rendered handler wrote MORE than its
        // declared body length. never park the reader: fail this stream
        // (caught by runRequest -> close) and keep serving the connection.
        throw new IOException("pre-rendered body exceeds its reserved length on stream " + streamId);
      }
      if (isResetReceived()) {
        // the pre-loop check cannot see a reset that lands
        // mid-write: without this check the interrupt from
        // close() makes the 50ms park return immediately
        // (sticky interrupt) and the writer spins hot, then
        // writes DATA to a reset stream once credit arrives
        throw new IOException(STREAM_PREFIX + streamId + RESET_NO_FRAMES);
      }
      // record before parking: the pre-loop record only runs
      // when the STREAM window is exhausted, but a writer can
      // park here on the CONNECTION window (exhausted by other
      // streams) with a healthy stream window - without this
      // record neither the stream-level nor the connection-level
      // WINDOW_UPDATE can find this thread to unpark it
      parkForConnectionCredit();
    }

    /** records the writer before parking on connection-level credit */
    private void parkForConnectionCredit() throws IOException {
      writerThread = Thread.currentThread();
      // counted BEFORE the re-check: a connection WINDOW_UPDATE
      // processed after this point sees the count and wakes this
      // writer; one processed before it is caught by the
      // re-check. the count gates the connection WU handler's
      // wake-all loop
      connection.parkedWriters.incrementAndGet();
      try {
        // re-check with AND (the exact negation of the _len<=0
        // condition): with OR, a writer whose stream window is
        // healthy but whose connection window is exhausted would
        // spin hot - continue recomputes _len to 0 and re-enters
        // this branch without ever parking
        if (isResetReceived()) {
          throw new IOException(STREAM_PREFIX + streamId + RESET_NO_FRAMES);
        }
        if (connection.sendWindow.get() > 0 && sendWindow.get() > 0) {
          // credit landed between the _len computation and the
          // record: retry immediately instead of parking
          return;
        }
        flushConnection();
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        if (connection.isClosed()) {
          throw new IOException("connection closed");
        }
      } finally {
        connection.parkedWriters.decrementAndGet();
      }
    }

    /** returns false when the window raced and the frame length must be recomputed */
    private boolean reserveConnectionCredit(final int frameLen) throws IOException {
      // normal writer: apply writer backpressure OUTSIDE the connection
      // lock before reserving credit, then reserve the connection window
      // per frame. an inline response already debited it in full at
      // dispatch and must never park the reader thread.
      connection.awaitWriteCapacity((long) frameLen + FrameHeader.LENGTH);
      if (connection.sendWindow.addAndGet(-frameLen) < 0) {
        connection.sendWindow.addAndGet(frameLen);
        return false;
      }
      return true;
    }

    private void checkResetAfterReserve(final int frameLen, final boolean inline) throws IOException {
      if (!isResetReceived()) {
        return;
      }
      // a reset can land mid-write while the windows are
      // healthy: do not send DATA on a reset stream
      // (RFC 7540 5.1 closed state). only a normal writer already
      // debited this frame's connection credit above; an inline writer
      // prepaid its whole body at dispatch and consumes it only on a
      // successful frame, so adding frameLen to inlinePrepaidCredit here
      // would over-refund through refundInlineCredit()
      if (!inline) {
        connection.sendWindow.addAndGet(frameLen);
      }
      throw new IOException(STREAM_PREFIX + streamId + RESET_NO_FRAMES);
    }

    private void writeDataFrame(final byte[] b, final int off, final int frameLen, final boolean inline) throws IOException {
      connection.lock();
      try {
        // header through the per-connection scratch (lock-held):
        // one 9-byte allocation per DATA frame saved
        FrameHeader.encodeInto(connection.frameHeaderScratch, frameLen, FrameType.DATA, FrameFlag.NONE, streamId);
        connection.outputStream.write(connection.frameHeaderScratch, 0, FrameHeader.LENGTH);
        connection.outputStream.write(b, off, frameLen);
        if (!connection.config.getHttp2FlushDelayEnabled()) {
          connection.outputStream.flush();
        }
      } catch (IOException e) {
        // refund the connection-window credit reserved for this frame:
        // the write failed mid-frame, the credit was spent
        // on bytes that never went out. the reservation itself stays
        // BEFORE the write - it is what keeps two concurrent writers
        // from over-sending the window; only the failure path refunds
        // it (the connection dies with the exception either way - this
        // is accounting hygiene, not recovery). an inline writer holds
        // its frame's credit in inlinePrepaidCredit already (never
        // debited for an unsent frame), so only the normal path restores
        // connection.sendWindow here
        if (!inline) {
          connection.sendWindow.addAndGet(frameLen);
        }
        throw e;
      } finally {
        connection.unlock();
      }
    }

    @Override
    public void flush() throws IOException {
      // an explicit flush must push data out of the connection level
      // buffer; otherwise small events (e.g. SSE) can stay buffered
      // indefinitely when no other traffic fills the buffer
      flushConnection();
    }

    @Override
    public void close() throws IOException {
      // CAS (not a monitor): the handler thread and the connection
      // reader (on RST_STREAM) can race here, and only the winner may
      // decrement requestsInProgress. a synchronized method would also
      // pin a virtual thread's carrier while writing frames (JEP 444)
      if (!closed.compareAndSet(false, true)) {
        return;
      }
      try {
        if (connection.isClosed()) {
          if (headersSent.compareAndSet(false, true)) {
            logger.log(Level.WARNING, "stream connection is closed and headers not sent on stream " + streamId);
          }
          // still release the in-progress count: a leaked increment
          // would stop the final flush from ever firing
          releaseCounters();
          return;
        }
        if (isResetReceived()) {
          // the stream was reset - by the peer or by a server-side failure
          // path (both land on this flag): no further frames may be sent
          // for it (RFC 7540 5.1, closed state)
          releaseCounters();
          return;
        }
        if (!headersSent.get()) {
          // the handler never sent response headers (it died, or
          // forgot): HEADERS cannot be synthesized without :status,
          // so reset the stream instead of attempting the encode.
          // letting the encode IOException propagate into
          // Http2Stream.close's catch escalates it to a
          // whole-connection teardown - killing every concurrent
          // stream for one broken handler
          // release BEFORE the send: a failed RST socket write
          // (peer already gone) would otherwise skip the release, leaking
          // the count. the one-shot gate keeps this send from joining an
          // earlier reset the reader already put on the wire
          releaseCounters();
          sendResetOnce(Http2ErrorCode.INTERNAL_ERROR);
          return;
        }
        writeResponseHeaders(false);
        connection.lock();
        final boolean lastRequest = releaseCounters() && connection.requestsInProgress.get() == 0;
        try {
          if (!isOutputClosed()) {
            FrameHeader.encodeInto(connection.frameHeaderScratch, 0, FrameType.DATA, END_STREAM, streamId);
            connection.outputStream.write(connection.frameHeaderScratch, 0, FrameHeader.LENGTH);
          }
          if (lastRequest) {
            connection.outputStream.flush();
          }
        } finally {
          connection.unlock();
        }
        dataIn.close();
      } finally {
        // requestsInProgress is released by releaseCounters() (shared with
        // the RST path); this finally only chains the stream close
        Http2Stream.this.close();
      }
    }

  }

  // the data InputStream passed to handlers
  /** DataIn. */
  private class DataIn extends InputStream {

    /** queue. */
    private final ConcurrentLinkedQueue<byte[]> queue = new ConcurrentLinkedQueue<>();

    /** reader. */
    private volatile Thread reader;

    /** offset into the top of the queue array */
    private int offset;

    /** set when the stream is closed; blocked and future reads return -1 */
    private volatile boolean closed;

    /**
     * exclusive queue ownership: null = unclaimed,
     * the consuming reader thread = claimed, {@link #CLOSE_DRAIN} = the close
     * side claimed and drained. a reader claims before its FIRST peek; the
     * close() drain may only run while the queue is UNclaimed, so a
     * close-side poll can never race a reader's in-flight peeked buffer (the
     * old reader==null check-then-act raced a reader ENTERING read())
     */
    private final java.util.concurrent.atomic.AtomicReference<Object> queueClaim =
        new java.util.concurrent.atomic.AtomicReference<>();

    /** Object. */
    private static final Object CLOSE_DRAIN = new Object();

    /** single. */
    private final byte[] single = new byte[1];

    /** PARTIAL. */
    private static final byte[] PARTIAL = new byte[0];

    /** EOF. */
    private static final byte[] EOF = new byte[0];

    /**
     * consumption-side recovery for a gated stream: called by DataIn when the
     * handler released a buffer and the backlog is below the low watermark
     * (half the target). re-opens the stream window to its target with the
     * same increment math as the reader path and clears the gate (which also
     * unfreezes the auto-tune). runs on the HANDLER thread - the only
     * cross-thread credit left, deliberately confined to the slow-path
     * recovery branch so fast handlers never pay for it
     */
    private void recoverStreamWindow() throws IOException {
      connection.lock();
      try {
        final int current = (int) receiveWindow.get(); // bounded: window values fit int
        final int increment = streamWindowTarget - current;
        if (increment > 0) {
          receiveWindow.addAndGet(increment);
          final WindowUpdateFrame frame = new WindowUpdateFrame(streamId, increment);
          frame.writeTo(connection.outputStream);
          connection.outputStream.flush();
          logger.log(Level.TRACE, () -> "recovery stream window update " + increment + ON_STREAM_SUFFIX + streamId);
        }
        windowGated = false;
      } finally {
        connection.unlock();
      }
    }

    /** DataIn. */
    public DataIn() {
      /* no-op callback */ super();
    }

    void enqueue(final byte[] data) {
      dataInBacklog.addAndGet(data.length);
      queue.add(data);
      LockSupport.unpark(reader);
    }

    void wakeupReader() {
      LockSupport.unpark(reader);
    }

    /**
     * the handler consumed the last byte of a queue buffer: update the
     * backlog and run the gated-window recovery checks. the stream-gate
     * check is guarded by the low watermark (half the target) so a fast
     * handler's releases almost always short-circuit on the plain volatile
     * read of windowGated; the connection-gate check runs on every release
     * because the connection total, not this stream's share, decides. both
     * recoveries take the connection lock and verify under it, so races
     * between this handler thread and other handlers' recoveries cannot
     * double-credit. per released buffer (~16KB), not per byte
     */
    private void releaseBuffer(final byte[] data) throws IOException {
      dataInBacklog.addAndGet(-data.length);
      if (!isResetReceived() && isOpenState()) {
        // WINDOW_UPDATE is legal on open and half-closed streams, but not
        // on a stream the peer (or we) reset: an RST can land between the
        // peek-consume and this release, and a recovery WU on a closed
        // stream is a protocol violation the client may escalate to a
        // connection error (RFC 7540 5.1)
        if (windowGated && dataInBacklog.get() < streamWindowTarget / 2) {
          recoverStreamWindow();
        }
        if (connection.connectionWindowGated) {
          recoverConnectionWindow();
        }
      }
    }

    @Override
    public void close() throws IOException {
      // do NOT read the remaining data here: reading would park forever
      // when the peer has not sent END_STREAM yet (and the close may be
      // called from the connection reader thread, which would wedge the
      // whole connection). just mark closed, wake any blocked reader, and
      // hand the still-queued buffers back to the pool: on an abandoned
      // stream (RST, handler early close, peer cancellation) those pooled
      // arrays are pure garbage unless handed back - 100 cancelled uploads
      // strand up to ~100MB of pooled 16KB arrays until the GC gets to
      // them, with none returning to the pool.
      // the drain is GUARDED - only when no other thread can be mid-copy:
      // the stream's own reader thread calling close (the handler finished,
      // the output close path) or a stream nobody ever read. a close from
      // the connection reader (an RST racing a handler mid-copy) skips the
      // drain and leaves the arrays for the GC: a concurrent poll would
      // hand the handler's in-flight peeked buffer to a second owner
      // (tainted body bytes), and the handler's own poll-after-consume
      // would then see null. a parked reader parks only on an empty queue,
      // so the skip strands nothing in the common cancel case
      closed = true;
      // claim the queue atomically: a plain reader==null
      // check-then-act raced a reader ENTERING read() - the close-side
      // drain polled the very buffer the reader had peeked and was
      // copying from (tainted body bytes once the pool re-lent it; the
      // reader's own subsequent poll then saw null and NPE'd release).
      // unclaimed queue: drain here. claimed by the CURRENT thread (the
      // reader closing its own stream - it cannot be mid-copy while
      // running close): drain here too. claimed by another live reader:
      // that reader drains at its -1 exit instead
      if (queueClaim.compareAndSet(null, CLOSE_DRAIN) || queueClaim.get() == Thread.currentThread()) {
        drainAtEof();
      }
      LockSupport.unpark(reader);
    }

    /**
     * the consumer is done (EOF, failure, or the reader's own close):
     * return the still-queued buffers to the pool and hand the queue claim
     * back. each element goes to exactly one poller, so this is race-free
     * against any other poller
     */
    private void drainAtEof() {
      byte[] stranded;
      while ((stranded = queue.poll()) != null) {
        DataFrameBodyPool.release(stranded);
        dataInBacklog.addAndGet(-stranded.length);
      }
      queueClaim.compareAndSet(Thread.currentThread(), null);
    }

    @Override
    public int read() throws IOException {
      final int n = read(single, 0, 1);
      return n == -1 ? -1 : single[0] & 0xFF;
    }

    @Override
    public int read(final byte[] b, int off, int len) throws IOException {
      int read = 0;
      try {
        // recorded at method entry: dataIn.close() unparks this field,
        // and assigning it only before the park opened a lost-unpark
        // window (close between the flag check and the assignment
        // unparks a stale reader; park() has no timeout to self-heal).
        // compare-then-set instead of an unconditional store: this is
        // the SOLE consumer thread for the stream's lifetime, so the
        // field holds it after the first read and every unpark (enqueue,
        // close, wakeupReader) still targets the live thread - a losing
        // unpark can only land on this same thread and pre-seeds a
        // park permit, which the loop re-checks. the unconditional
        // store paid a storeLoad barrier per read() call (per byte for
        // single-byte readers)
        if (reader != Thread.currentThread()) {
          reader = Thread.currentThread();
        }
        // Claim exclusive queue ownership before the first peek, as described
        // in the queueClaim javadoc. The first read pays the CAS, while later
        // reads already hold their own claim. A lost CAS means either the
        // close side drained the sentinel or another consumer holds the queue
        // - in both cases this reader owns nothing to drain on exit, and the
        // closed check below returns -1 without copying from another owner's queue
        if (queueClaim.get() != Thread.currentThread()) {
          queueClaim.compareAndSet(null, Thread.currentThread());
        }
        while (len > 0) {
          final byte[] data = awaitData(read);
          if (data == PARTIAL) {
            return read;
          }
          if (data == EOF) {
            return -1;
          }
          int available = data.length - offset;
          final int bytesToRead = Math.min(len, available);
          System.arraycopy(data, offset, b, off, bytesToRead);
          offset += bytesToRead;
          off += bytesToRead;
          len -= bytesToRead;
          available -= bytesToRead;
          read += bytesToRead;
          if (available == 0) { // remove top buffer from queue
            releaseTopBuffer();
          }
        }
        return read;
      } catch (IOException | RuntimeException e) {
        // the consumer failed (interrupted by an RST close, tainted
        // stream): this reader is done - return the remainder; a claimed
        // queue must not wait for a closer that lost the claim to the
        // failed reader
        drainAtEof();
        throw e;
      }
    }

    private byte[] awaitData(final int read) throws IOException {
      byte[] data;
      while ((data = queue.peek()) == null) {
        if (read > 0) {
          return PARTIAL;
        }
        if (closed || isHalfClosedRemote()) {
          // the producer enqueues BEFORE setting halfClosed, so
          // data may have arrived together with the flag: re-check
          // the queue or the final body bytes are stranded behind
          // the EOF (check-then-act race)
          data = queue.peek();
          if (data != null) {
            return data;
          }
          // this consumer is done: return the remainder (usually
          // empty - the close-side drain already ran)
          drainAtEof();
          return EOF;
        }
        LockSupport.park();
        if (Thread.interrupted()) {
          throw new IOException("interrupted");
        }
      }
      return data;
    }

    private void releaseTopBuffer() throws IOException {
      // the sole owner (this thread) just consumed the last
      // byte: full-size DATA bodies go back to the pool,
      // everything else is GC'd. null is belt-only - with the
      // queue claimed no other poller exists - but a future
      // double-poll must not NPE, hence the null guard
      final byte[] released = queue.poll();
      offset = 0;
      if (released != null) {
        DataFrameBodyPool.release(released);
        // gated-window recovery check (no-op on the fast path)
        releaseBuffer(released);
      }
    }

  }

}
