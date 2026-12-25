package com.beeico.bixi.http2.internal;

import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.api.internal.HeaderEntryTable;
import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;
import com.beeico.bixi.http2.frame.AbstractBaseFrame;
import com.beeico.bixi.http2.frame.ContinuationFrame;
import com.beeico.bixi.http2.frame.DataCreditSource;
import com.beeico.bixi.http2.frame.FrameFlag;
import com.beeico.bixi.http2.frame.FrameFlag.FlagSet;
import com.beeico.bixi.http2.frame.FrameHeader;
import com.beeico.bixi.http2.frame.FrameParser;
import com.beeico.bixi.http2.frame.FrameType;
import com.beeico.bixi.http2.frame.FrameWireBytes;
import com.beeico.bixi.http2.frame.GoAwayFrame;
import com.beeico.bixi.http2.frame.HeadersFrame;
import com.beeico.bixi.http2.frame.PingFrame;
import com.beeico.bixi.http2.frame.ResetStreamFrame;
import com.beeico.bixi.http2.frame.SettingEntry;
import com.beeico.bixi.http2.frame.SettingId;
import com.beeico.bixi.http2.frame.SettingsFrame;
import com.beeico.bixi.http2.frame.SettingsMap;
import com.beeico.bixi.http2.frame.WindowUpdateFrame;
import com.beeico.bixi.http2.hpack.HeaderField;
import com.beeico.bixi.http2.hpack.HeaderFieldValidator;
import com.beeico.bixi.http2.hpack.HpackContext;
import com.beeico.bixi.internal.ConnectionStateSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/** Http2Connection. */
public class Http2Connection implements DataCreditSource {

  /** PREFACE. */
  static final String PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n";

  /** PARTIAL_PREFACE. */
  static final String PARTIAL_PREFACE = "\r\nSM\r\n\r\n";

  /** inputStream. */
  private final InputStream inputStream;

  /** outputStream. */
  final OutputStream outputStream;

  /** asynchronous frame writer owning the socket output stream */
  final Http2OutputWriter writer;

  // volatile: the reader advances it, but the cleaner's sendGoAway (a lower
  // last-stream-id than already processed would make the client re-open
  // streams whose work it must NOT discard) reads it cross-thread
  /** lastSeenStreamId. */
  private volatile int lastSeenStreamId;

  /**
   * stream registry. a ConcurrentHashMap (not the custom open-addressing map):
   * the reader thread looks up a stream on EVERY inbound frame, and a lock-free
   * volatile read beats even an uncontended lock acquisition. close() removes
   * the entry; a bounded tombstone ring below remembers the few closed streams
   * whose late frames need a RFC 9113 response instead of a silent ignore
   */
  final java.util.concurrent.ConcurrentHashMap<Integer, Http2Stream> http2Streams =
      new java.util.concurrent.ConcurrentHashMap<>(16);

  /**
   * bounded tombstone ring for recently closed streams. frames that arrive
   * after a stream was unregistered still need its terminal state: DATA after
   * a fully closed stream is STREAM_CLOSED, a late frame after our own RST must
   * not draw a second RST, and trailing HEADERS ending the request are legal
   * while the stream is only half-closed (local). entry = (streamId &lt;&lt; 3)
   * | flags; slot = (streamId &gt;&gt;&gt; 1) &amp; MASK (client ids are odd and
   * increase by two, so consecutive streams land in consecutive slots)
   */
  private static final int CLOSED_STREAM_RING_SIZE = 256;

  /** CLOSED_STREAM_RING_MASK. */
  private static final int CLOSED_STREAM_RING_MASK = CLOSED_STREAM_RING_SIZE - 1;

  /** CLOSED_SERVER_RST. */
  private static final int CLOSED_SERVER_RST = 1;

  /** CLOSED_REMOTE_ENDED. */
  private static final int CLOSED_REMOTE_ENDED = 2;

  /** CLOSED_PEER_RST. */
  private static final int CLOSED_PEER_RST = 4;

  /** CLOSED_FLAGS_MASK. */
  private static final int CLOSED_FLAGS_MASK = 7;

  /** closedStreamRing. */
  private final long[] closedStreamRing = new long[CLOSED_STREAM_RING_SIZE];

  /** Object. */
  private final Object closedStreamRingLock = new Object();

  /**
   * small ring of boxed stream ids for registry lookups. CHM needs an
   * Integer key, and a fresh box per frame became garbage once stream ids
   * passed the Integer cache. the ring is reader-thread-confined, and
   * reusing an Integer object is safe because CHM compares by equals.
   */
  private final Integer[] recentStreamIdBoxes = new Integer[16];

  /** recentStreamIdBoxCursor. */
  private int recentStreamIdBoxCursor;

  /**
   * header block assembly state - touched only by the reader thread. a
   * HEADERS block may span HEADERS + CONTINUATION frames; while it is
   * incomplete no other frame type is legal on the connection (RFC 7540 6.2)
   */
  // long accumulator: with maxHeaderBlockSize near the int ceiling the
  // CONTINUATION flood counter must not wrap negative past the limit check
  private long headerBlockBytes;

  /** headerBlockFragments. */
  private final List<byte[]> headerBlockFragments = new ArrayList<>();

  /**
   * END_STREAM flag of a trailer HEADERS that is still being completed by
   * CONTINUATION frames
   */
  private boolean pendingTrailerEndStream;

  /**
   * END_STREAM flag of a NEW stream's HEADERS that is still being completed
   * by CONTINUATION frames: CONTINUATION cannot carry the flag, so it must
   * be remembered and re-applied when the block completes
   */
  private boolean pendingEndStream;

  /**
   * the peer's GOAWAY(NO_ERROR) boundary: it will not open new streams
   * beyond this id (RFC 7540 6.8). -1 = no GOAWAY received. the connection
   * keeps serving in-flight streams and refuses newer ones
   */
  private volatile int clientGoawayStreamId = -1;

  /**
   * outstanding keepalive PING payload: 0 means none unanswered. matched
   * against the payload echoed in the peer's PING ACK so an unrelated ACK
   * cannot clear a real liveness probe
   */
  private volatile long outstandingPingPayload;

  /** wall-clock time the outstanding keepalive PING was written */
  private volatile long outstandingPingSentAt;

  /** monotonic id for keepalive PING payloads on this connection */
  private final java.util.concurrent.atomic.AtomicLong pingPayloadSeq = new java.util.concurrent.atomic.AtomicLong();

  /**
   * scratch for DATA frame headers on the send path: reused per frame
   * instead of allocating 9 bytes each. used ONLY while holding the
   * connection lock (both call sites in Http2OutputStream hold it)
   */
  final byte[] frameHeaderScratch = new byte[FrameHeader.LENGTH];

  /**
   * connection-level response-head encode scratch pool. encoding runs
   * outside the connection lock, so concurrent muxed streams race to
   * borrow; a single slot made all but one encoder allocate a fresh
   * block per response (JFR: 6.3MB/30k at EncodedHeaderBlock.<init>).
   * four slots cover the common mux8 burst while still bounding the
   * per-connection retention (4 x 1KB at steady state). each block
   * retains this connection's peak response-head shape, so steady-state
   * responses allocate nothing.
   */
  final com.beeico.bixi.http2.hpack.HpackContext.EncodedHeaderBlock[] headerBlockPool =
      {new com.beeico.bixi.http2.hpack.HpackContext.EncodedHeaderBlock(1024),
          new com.beeico.bixi.http2.hpack.HpackContext.EncodedHeaderBlock(1024),
          new com.beeico.bixi.http2.hpack.HpackContext.EncodedHeaderBlock(1024),
          new com.beeico.bixi.http2.hpack.HpackContext.EncodedHeaderBlock(1024)};

  /**
   * reader-thread scratch for header-field aggregation: processFrames
   * (the only consumer) runs on this connection's single reader thread,
   * so the HeaderFieldValidator and its backing containers are recycled per
   * request like h1's HEADER_TABLE (JFR: 22.9MB/30k in the list chain).
   * carries the decoded-size limit matching the advertised
   * SETTINGS_MAX_HEADER_LIST_SIZE
   */
  private final com.beeico.bixi.http2.hpack.HeaderFieldValidator headerFieldScratch;

  /** reader-thread scratch the decoder appends into before validation */
  private final java.util.ArrayList<com.beeico.bixi.http2.hpack.HeaderField> rawFieldsScratch = new java.util.ArrayList<>(8);

  /** reader-thread scratch for multi-fragment header block assembly */
  private byte[] decodedHeaderBlockScratch;

  /**
   * count of writer threads parked in the in-loop flow-control park (the
   * connection-window park site). lets the connection-level WINDOW_UPDATE
   * handler skip the O(registered streams) wake-all loop when no writer
   * needs it: at high throughput with per-frame client credit the
   * unconditional loop issued tens of thousands of no-op unparks per
   * second, and each spurious wake of a parked writer costs a full
   * wake/re-check/re-park cycle
   */
  final java.util.concurrent.atomic.AtomicInteger parkedWriters = new java.util.concurrent.atomic.AtomicInteger();

  /**
   * reusable 16KB stream output buffers: sequential streams on a connection
   * share a small pool instead of allocating 16KB per stream (at high h2 RPS
   * that allocation dominates young-gen churn). bounded so a connection with
   * many CONCURRENT streams cannot pin extra buffers beyond the cap
   */
  private final java.util.concurrent.ConcurrentLinkedDeque<byte[]> streamBufferPool =
      new java.util.concurrent.ConcurrentLinkedDeque<>();

  /** AtomicInteger. */
  private final java.util.concurrent.atomic.AtomicInteger pooledBufferCount = new java.util.concurrent.atomic.AtomicInteger();

  /** MAX_POOLED_STREAM_BUFFERS. */
  private static final int MAX_POOLED_STREAM_BUFFERS = 2;

  /** SettingsMap. */
  private final SettingsMap remoteSettings = new SettingsMap();

  /**
   * cached peer SETTINGS_MAX_FRAME_SIZE (default 16384), updated on SETTINGS
   * receipt: the DATA write path reads it per chunk, and a settings-map
   * lookup per write was measurable overhead
   */
  private volatile int remoteMaxFrameSize = 16_384;

  /** SettingsMap. */
  private final SettingsMap localSettings = new SettingsMap();

  /** handler. */
  private final StreamHandler handler;

  /** httpConnection. */
  final ConnectionStateSource httpConnection;

  /** config. */
  final ServerConfig config;

  /** logger. */
  final Logger logger;

  /** hpack. */
  final HpackContext hpack;

  /** AtomicLong. */
  final AtomicLong sendWindow = new AtomicLong(SettingEntry.INITIAL_WINDOW_SIZE);

  /** AtomicInteger. */
  final AtomicInteger receiveWindow = new AtomicInteger((int) SettingEntry.INITIAL_WINDOW_SIZE);

  /**
   * accessed from the server core (cleaner/stop busy checks) across
   * packages: public within the non-exported internal package
   */
  public final AtomicInteger requestsInProgress = new AtomicInteger();

  /** connectionWindowSize. */
  private final int connectionWindowSize;

  /**
   * auto-tuned replenish target: starts at the configured window and doubles
   * (bounded by {@link ServerConfig#getHttp2AutoTuneMaxWindowSize()}) as the client
   * keeps sending. written only by the reader (the DATA-case growth), but
   * READ cross-thread by the handler-side recovery
   * (Http2Stream.recoverConnectionWindow), hence volatile: a stale read is
   * still safe (the target only grows and is frozen while gated, so stale =
   * smaller = a conservative gate), but the race would be unbounded without
   * the happens-before edge
   */
  volatile int windowTarget;

  /** cached half-window threshold; recomputed only when windowTarget grows */
  private volatile int replenishThreshold;

  /** per-server auto-tune cap, read once instead of per DATA frame */
  private final int autoTuneCap;

  /** DATA payload bytes received since the last window growth; reader-thread-confined */
  private long bytesSinceGrowth;

  /**
   * set by the reader when it withheld connection-window credit because the
   * streams' combined DataIn backlog exceeded the gate (2x the connection
   * window target). cleared by the consumption-side recovery
   * (Http2Stream.recoverConnectionWindow, also run from the stream
   * unregister hook) once the total drains below the gate. volatile: read
   * by the reader fast path and by handler threads' release paths, written
   * by reader and handler threads (the writes are lock-protected; the flag
   * itself is only a hint that gates the expensive re-check)
   */
  volatile boolean connectionWindowGated;

  /** maxConcurrentStreams. */
  private int maxConcurrentStreams = ServerConfig.UNLIMITED;

  /** peakConcurrentStreams. */
  private int peakConcurrentStreams;

  /** ReentrantLock. */
  private final ReentrantLock lock = new ReentrantLock();

  /** AtomicBoolean. */
  private final AtomicBoolean closed = new AtomicBoolean(false);

  /**
   * registers a freshly created stream. only the reader thread inserts into the registry
   * (close() removes from handler threads), so the caller's check-then-register is already
   * serialized and needs no atomic map operation.
   */
  private void registerStream(final Integer streamId, final Http2Stream stream) {
    http2Streams.put(streamId, stream);
  }

  void recordClosedStream(final int streamId, final boolean serverRstSent, final boolean peerRst, final boolean remoteEnded) {
    final long entry = ((long) streamId << 3) | (serverRstSent ? CLOSED_SERVER_RST : 0) | (peerRst ? CLOSED_PEER_RST : 0)
        | (remoteEnded ? CLOSED_REMOTE_ENDED : 0);
    synchronized (closedStreamRingLock) {
      closedStreamRing[(streamId >>> 1) & CLOSED_STREAM_RING_MASK] = entry;
    }
  }

  private void markClosedStreamPeerReset(final int streamId) {
    final int slot = (streamId >>> 1) & CLOSED_STREAM_RING_MASK;
    synchronized (closedStreamRingLock) {
      final long entry = closedStreamRing[slot];
      if ((entry >>> 3) == streamId) {
        closedStreamRing[slot] = entry | CLOSED_PEER_RST | CLOSED_REMOTE_ENDED;
      } else {
        closedStreamRing[slot] = ((long) streamId << 3) | CLOSED_PEER_RST | CLOSED_REMOTE_ENDED;
      }
    }
  }

  /** flags of a recently closed stream, or -1 when the tombstone was evicted/never recorded */
  private long closedStreamInfo(final int streamId) {
    synchronized (closedStreamRingLock) {
      final long entry = closedStreamRing[(streamId >>> 1) & CLOSED_STREAM_RING_MASK];
      return ((entry >>> 3) == streamId) ? (entry & CLOSED_FLAGS_MASK) : -1L;
    }
  }

  /** send a stream-level RST for an unregistered stream and remember that we did */
  private void resetClosedStream(final Http2ErrorCode errorCode, final int streamId) throws IOException {
    recordClosedStream(streamId, true, false, true);
    sendResetStream(errorCode, streamId);
  }

  private Integer boxStreamIdForRegistry(final int streamId) {
    for (final Integer boxed : recentStreamIdBoxes) {
      if (boxed != null && boxed == streamId) {
        return boxed;
      }
    }
    final Integer boxed = streamId;
    recentStreamIdBoxes[recentStreamIdBoxCursor] = boxed;
    recentStreamIdBoxCursor = (recentStreamIdBoxCursor + 1) & (recentStreamIdBoxes.length - 1);
    return boxed;
  }

  /**
   * the credit probe the parser runs before it allocates a DATA body, and it reads the connection
   * window only. That is the window this same reader thread debits, so the answer cannot go stale
   * between the probe and the debit.
   * <p>A short STREAM window is deliberately not judged here. Stream level flow control is a stream
   * error (RFC 7540 5.1, 6.9.1): {@link Http2Stream} turns it into one RST_STREAM when it debits, and a
   * peer whose stream is over the limit is still entitled to a WINDOW_UPDATE that reopens it before that
   * debit happens. Refusing at the header would answer a stream's misbehaviour by killing the whole
   * connection - every other multiplexed stream with it - on an observation the stream may invalidate.
   */
  @Override
  public boolean dataFrameFitsConnectionWindow(final int length) {
    return receiveWindow.get() >= length;
  }

  /**
   * pool ceiling: the observed peak concurrent streams, floored at 2. a
   * fixed cap of 2 made every stream beyond the second (an 8-way mux
   * client keeps ~8 alive) allocate a fresh 16KB buffer and have its
   * close-time offer rejected - JFR showed 10.2MB/30k requests falling
   * through pollStreamBuffer. the ceiling tracks the connection's own
   * demand; the idle cleaner still drains the pool (shrinkBuffers), so
   * idle connections keep paying nothing. benign when read racily: the
   * peak only grows, and an offer admitted on a newer peak is within
   * the newer ceiling anyway
   */
  private int maxPooledBuffers() {
    return Math.max(MAX_POOLED_STREAM_BUFFERS, peakConcurrentStreams);
  }

  byte[] pollStreamBuffer() {
    final byte[] buffer = streamBufferPool.poll();
    if (buffer != null) {
      pooledBufferCount.decrementAndGet();
      return buffer;
    }
    return new byte[config.getConnectionBufferSize()];
  }

  void offerStreamBuffer(final byte[] buffer) {
    if (buffer == null || buffer.length == 0) {
      return;
    }
    // fast path: a plain read avoids the increment/decrement round trip
    // for the common pool-full case; the increment-then-check below stays
    // authoritative under concurrent offers
    if (pooledBufferCount.get() >= maxPooledBuffers()) {
      return;
    }
    if (pooledBufferCount.incrementAndGet() <= maxPooledBuffers()) {
      streamBufferPool.offer(buffer);
    } else {
      pooledBufferCount.decrementAndGet();
    }
  }

  /**
   * release the pooled stream buffers for an idle connection: the next
   * active stream re-allocates on demand. only call when no streams are
   * active (the connection is idle)
   */
  public void shrinkBuffers() {
    // drain rather than clear+reset: clear() followed by set(0) races a
    // concurrent offer (the count would be wiped while the buffer is in
    // the pool, letting it exceed the cap) or a poll (the count would go
    // negative). draining keeps count == pool size at every interleaving
    while (streamBufferPool.poll() != null) {
      pooledBufferCount.decrementAndGet();
    }
  }

  /**
   * shrink the response-head encode scratch if oversized: nothing else shrinks
   * it, so one huge response head would pin
   * its peak capacity for the connection's remaining lifetime. the
   * CAS-borrow guard makes it safe from the idle cleaner: a concurrent
   * encoder is mid-flight with its own block, this one only shrinks when
   * idle
   */
  public void shrinkHeaderBlockScratch() {
    for (final var block : headerBlockPool) {
      if (block.tryBorrow()) {
        block.release();
      }
    }
  }

  /**
   * shrink the connection-level output buffer (the shared HttpConnection
   * os) while holding the connection lock: every h2 frame write goes
   * through that buffer under this lock, so an unlocked shrink from the
   * idle cleaner races a concurrent write's buf swap
   * (IndexOutOfBoundsException / lost bytes)
   */
  public void shrinkConnectionOutputBuffer() {
    // the writer thread is the only thread touching the socket staging buffer;
    // queue an asynchronous shrink marker so the cleaner never blocks and the
    // buffer swap is serialized with frame writes
    writer.requestShrink();
  }

  /** the half-window top-up point: never below one frame, never above the target */
  static int replenishThresholdFor(final int target, final int maxFrameSize) {
    // clamp requires min <= max: a small configured initial window can be
    // below the max frame size, in which case the threshold is the target
    return Math.clamp(target / 2, Math.min(maxFrameSize, target), target);
  }

  private int replenishThresholdFor(final int target) {
    return replenishThresholdFor(target, config.getHttp2MaxFrameSize());
  }

  /**
   * Constructor to instantiate Http2Connection object
   * @param httpConnection owning h1 connection state source
   * @param input connection input stream positioned after the h2 preface
   * @param output connection output stream
   * @param handler callback for stream exchanges
   */
  public Http2Connection(final ConnectionStateSource httpConnection, final InputStream input, final OutputStream output,
      final StreamHandler handler) {
    this.httpConnection = httpConnection;
    this.config = httpConnection.config();
    this.inputStream = input;
    this.writer = new Http2OutputWriter(output, config.getConnectionBufferSize(), this::onWriterFailure);
    this.outputStream = writer;
    this.handler = handler;
    this.logger = System.getLogger("com.beeico.bixi.http2");
    this.hpack = new HpackContext(config.getHttp2HeaderTableSize());
    // the decoded-size limit tracks the advertised SETTINGS_MAX_HEADER_LIST_SIZE
    this.headerFieldScratch = new com.beeico.bixi.http2.hpack.HeaderFieldValidator(config.getHttp2MaxHeaderListSize());
    this.autoTuneCap = config.getHttp2AutoTuneMaxWindowSize();

    connectionWindowSize = config.getHttp2ConnectionWindowSize();
    windowTarget = connectionWindowSize;
    replenishThreshold = replenishThresholdFor(windowTarget);

    localSettings.set(new SettingEntry(SettingId.SETTINGS_MAX_FRAME_SIZE, config.getHttp2MaxFrameSize()));
    localSettings.set(new SettingEntry(SettingId.SETTINGS_INITIAL_WINDOW_SIZE, config.getHttp2InitialWindowSize()));
    localSettings.set(new SettingEntry(SettingId.SETTINGS_HEADER_TABLE_SIZE, config.getHttp2HeaderTableSize()));
    // -1 means this endpoint imposes no decoded-size limit, which is advertised by
    // sending NO setting (RFC 9113 6.5.2 leaves the value to the peer's default), not
    // by writing the sentinel through the 4-byte field, where it lands on the peer as
    // 4294967295. Outgoing values skip validateValue, so nothing else caught it
    final long maxHeaderListSize = config.getHttp2MaxHeaderListSize();
    if (maxHeaderListSize != ServerConfig.UNLIMITED) {
      localSettings.set(new SettingEntry(SettingId.SETTINGS_MAX_HEADER_LIST_SIZE, maxHeaderListSize));
    }
    // this implementation never pushes. RFC 9113 6.9.2: ENABLE_PUSH is the
    // sender's permission for its PEER to push, so advertising 0 is what makes
    // a client-originated PUSH_PROMISE an unambiguous violation
    localSettings.set(new SettingEntry(SettingId.SETTINGS_ENABLE_PUSH, 0));

    // enforce the stream limit from the start: assigning it only once the
    // client's SETTINGS ack arrives lets a client that
    // never acks open unlimited streams
    maxConcurrentStreams = config.getHttp2MaxConcurrentStreamCount();
    if (maxConcurrentStreams != ServerConfig.UNLIMITED) {
      localSettings.set(new SettingEntry(SettingId.SETTINGS_MAX_CONCURRENT_STREAMS, maxConcurrentStreams));
    }
    logger.log(Level.DEBUG, "opened http2 connection " + httpConnection + ", max concurrent streams " + maxConcurrentStreams);
  }

  /** tryLock. */
  public boolean tryLock() {
    return lock.tryLock();
  }

  /**
   * age of the oldest stream still holding a request slot, 0 when none does.
   * the cleaner needs this to enforce request.timeout on h2: the CONNECTION's
   * activity clock moves with every frame, so a peer that keeps trickling
   * PING / WINDOW_UPDATE / small DATA would otherwise keep one stalled stream -
   * and the connection holding it - alive past the limit indefinitely
   */
  public long oldestStreamAge(final long now) {
    long oldest = Long.MAX_VALUE;
    for (final var stream : http2Streams.values()) {
      if (stream.holdsRequestSlot() && stream.createdAt < oldest) {
        oldest = stream.createdAt;
      }
    }
    return oldest == Long.MAX_VALUE ? 0 : Math.max(0, now - oldest);
  }

  void lock() {
    lock.lock();
  }

  /** unlock. */
  public void unlock() {
    lock.unlock();
  }

  /** wait for writer queue capacity before reserving/queueing a large DATA frame */
  void awaitWriteCapacity(final long bytes) throws IOException {
    writer.awaitCapacity(bytes);
  }

  /** graceful close: flush all previously queued frames before the socket closes */
  public void flushWriterForClose() throws IOException {
    writer.flushAndWait();
  }

  /** bounded flush used by the best-effort graceful GOAWAY path */
  public boolean awaitFlushBounded(final long timeoutMillis) throws IOException {
    return writer.awaitFlush(timeoutMillis);
  }

  private void onWriterFailure(final IOException error) {
    logger.log(Level.DEBUG, () -> "http2 frame writer failed: " + error);
    close();
    httpConnection.forceClose();
  }

  @Override
  public String toString() {
    return "{" + httpConnection + ", streams=" + http2Streams.size() + ", high " + peakConcurrentStreams + "}";
  }

  /** close. */
  public void close() {
    if (closed.compareAndSet(false, true)) {
      writer.shutdown();
      for (final Http2Stream stream : http2Streams.values()) {
        stream.close();
      }
    }
  }

  /** the peer's advertised max frame size, cached for the DATA write path */
  int remoteMaxFrameSize() {
    return remoteMaxFrameSize;
  }

  public SettingsMap getRemoteSettings() { return remoteSettings; }

  public SettingsMap getLocalSettings() { return localSettings; }

  /**
   * write a single pre-encoded frame under the connection lock. designed
   * for low-volume control frames where the overhead is minimal; bulk data
   * is written directly to the output stream instead (see
   * Http2Stream.Http2OutputStream)
   */
  public void writeFrame(final byte[] frame) throws IOException {
    lock();
    try {
      if (logger.isLoggable(Level.TRACE)) {
        // gate: per-frame site, reader-thread hot loop
        logger.log(Level.TRACE, "sending frame " + FrameHeader.debug(frame));
      }
      outputStream.write(frame);
      outputStream.flush();
    } finally {
      unlock();
    }
  }

  /**
   * Function to validate the PREFACE received on the input stream from the
   * remote system
   * @return true if preface is valid
   * @throws IOException if the preface cannot be read
   */
  public boolean hasProperPreface() throws IOException {
    final String expectedPreface = httpConnection.isSSL() ? PREFACE : PARTIAL_PREFACE;
    final byte[] preface = new byte[expectedPreface.length()];
    // a single read() may return short when the preface is segmented by
    // the transport; readFully loops until the whole preface arrived
    FrameWireBytes.readFully(inputStream, preface);
    // byte-exact comparison: the preface is a fixed ASCII constant, so no
    // charset round-trip is needed (and none of the bytes are mutable)
    return java.util.Arrays.equals(preface, expectedPreface.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
  }

  public boolean isClosed() { return closed.get(); }

  /** handle. */
  public void handle() throws Http2Exception, java.io.IOException {
    try {
      processFrames();
    } catch (Http2Exception e) {
      logger.log(Level.DEBUG, "exception on http2 connection", e);
      sendGoAway(e.getErrorCode());
      throw e;
    }
  }

  /**
   * accumulate a header block fragment, enforcing the total header block
   * size limit (CONTINUATION flood protection)
   */
  private void addHeaderFragment(final byte[] block) throws Http2Exception {
    headerBlockBytes += block.length;
    if (headerBlockBytes > config.getHttp2MaxHeaderBlockSize()) {
      throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
          "header block exceeds " + config.getHttp2MaxHeaderBlockSize() + " bytes");
    }
    headerBlockFragments.add(block);
  }

  /**
   * a trailer HEADERS block is complete: decode it to keep the HPACK dynamic
   * table in sync (a trailer field sent with incremental indexing adds an
   * entry on the client side, and an undecoded block desyncs every later
   * request on this connection - wrong headers or COMPRESSION_ERROR), validate
   * it when {@code validate} is set, then deliver or discard it.
   * <p>
   * A trailer must end the stream and must not carry pseudo-header fields
   * (RFC 9113 8.1.2.6); a violation is a stream error PROTOCOL_ERROR. When
   * the stream was closed and unregistered while the block was in flight
   * ({@code stream == null}) the tombstone decides the outcome: our own RST
   * suppresses any further reset (one RST per stream), a clean trailer on a
   * half-closed(local) stream is accepted and discarded, and any other closed
   * stream answers STREAM_CLOSED.
   */
  private void completeTrailer(final Http2Stream stream, final int streamId, final boolean endStream, final boolean validate)
      throws Http2Exception, IOException {
    decodedHeaderBlockScratch = FrameWireBytes.concat(headerBlockFragments, decodedHeaderBlockScratch);
    hpack.decodeInto(decodedHeaderBlockScratch, rawFieldsScratch);
    final boolean pseudoHeader = validate && hasPseudoHeader();
    // the decoded fields are discarded (a trailer has no consumer here), but
    // the list is per-connection scratch: a block packed with tiny fields grows
    // its backing array to tens of thousands of slots, and clear() alone keeps
    // that array alive for the life of the connection
    rawFieldsScratch.clear();
    rawFieldsScratch.trimToSize();
    headerBlockFragments.clear();
    headerBlockBytes = 0;
    pendingTrailerEndStream = false;
    if (!validate) {
      if (stream != null) {
        stream.receiveTrailer(endStream);
      }
      return;
    }
    if (stream == null) {
      handleClosedStreamTrailer(streamId, endStream, pseudoHeader);
      return;
    }
    if (pseudoHeader || !endStream) {
      stream.resetAndClose(Http2ErrorCode.PROTOCOL_ERROR);
      return;
    }
    stream.receiveTrailer(true);
  }

  private boolean hasPseudoHeader() {
    for (final HeaderField field : rawFieldsScratch) {
      final String name = field.getName();
      if (name != null && !name.isEmpty() && name.charAt(0) == ':') {
        return true;
      }
    }
    return false;
  }

  private void handleClosedStreamTrailer(final int streamId, final boolean endStream, final boolean pseudoHeader)
      throws Http2Exception, IOException {
    final long info = closedStreamInfo(streamId);
    if (info >= 0 && (info & CLOSED_SERVER_RST) != 0) {
      // we already reset this stream: one RST per stream, just keep HPACK in sync
      return;
    }
    if (info >= 0 && (info & CLOSED_REMOTE_ENDED) == 0) {
      // half-closed(local): a trailing HEADERS ending the request is legal
      // and must be well-formed; the handler is already done, so accept
      // and discard it
      if (pseudoHeader || !endStream) {
        resetClosedStream(Http2ErrorCode.PROTOCOL_ERROR, streamId);
      }
      return;
    }
    if (info >= 0 && (info & CLOSED_PEER_RST) != 0) {
      // peer reset the stream: any later HEADERS is a stream error
      // STREAM_CLOSED (RFC 9113 5.1 closed state)
      resetClosedStream(Http2ErrorCode.STREAM_CLOSED, streamId);
      return;
    }
    if (endStream) {
      // a HEADERS with END_STREAM after the peer already ended the stream
      // is a connection error STREAM_CLOSED (RFC 9113 5.1 closed state)
      throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED, "HEADERS frame received on closed stream " + streamId);
    }
    // non-END_STREAM stale block: decoded for HPACK sync, answer at the
    // stream level so one stale request cannot kill multiplexed streams
    resetClosedStream(Http2ErrorCode.STREAM_CLOSED, streamId);
  }

  private void processFrames() throws Http2Exception, java.io.IOException {
    boolean inHeaders = false;
    // true while an incomplete header block belongs to a TRAILER (not a new
    // stream's request): at completion time the registry lookup cannot
    // distinguish them - a trailer's stream may have been closed and
    // unregistered mid-block, and a new stream is not registered until the
    // dispatch below creates it
    boolean inTrailerBlock = false;
    // set only by the stale-HEADERS branch below: the RST was already sent at
    // detection, so when the block completes the stream must be CLOSED
    // locally without a second RST
    boolean trailerBlockServerReset = false;
    int openStreamId = 0;

    // main HTTP2
    // per-frame header scratch: the reader thread is the sole deserialize
    // caller, so the 9-byte buffer is reused across frames
    final byte[] headerScratch = new byte[FrameHeader.LENGTH];
    // check the h2 closed flag TOO: close() (e.g. the stream-close
    // IOException escalation) only sets the h2 flag - keyed on the
    // socket alone, the reader kept accepting new streams whose
    // responses were all truncated (no END_STREAM) until the idle close
    while (!httpConnection.isClosed() && !closed.get()) {
      // the activity timestamp as of BEFORE this frame's bytes were
      // read: a PING ACK must not count as activity (see the PING case)
      final long preFrameActivity = httpConnection.lastActivityTime();
      final AbstractBaseFrame frame = FrameParser.deserialize(inputStream, headerScratch, config, this);
      // any inbound frame other than a PING ACK proves the peer is still
      // alive: a busy peer whose keepalive ACK is delayed must not be reaped
      if (outstandingPingPayload != 0
          && !(frame.getHeader().type() == FrameType.PING && frame.getHeader().flags().contains(FrameFlag.ACK))) {
        outstandingPingPayload = 0;
      }

      final int streamId = frame.getHeader().streamIdentifier();
      // reuse a boxed id from the reader-owned ring: every registry
      // get/put below needs an Integer, and re-boxing on every frame
      // became garbage once ids passed the Integer cache
      final Integer boxedStreamId = boxStreamIdForRegistry(streamId);
      if (streamId != 0 && streamId % 2 == 0) {
        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR,
            "invalid stream id " + streamId + " on type " + frame.getHeader().type());
      }
      if (streamId == 0) {
        final FrameType frameType = frame.getHeader().type();
        if (frameType == FrameType.DATA || frameType == FrameType.HEADERS || frameType == FrameType.CONTINUATION
            || frameType == FrameType.RST_STREAM) {
          // frames that address a single stream must never carry stream 0
          // (RFC 7540 6.1/6.2/6.4/6.10; stream 0 is the connection itself).
          // falling through would swallow stream-0 DATA in the
          // closed-stream ignore branch - after debiting the connection
          // flow-control window for it - and decode+discard stream-0
          // HEADERS as a stale block
          throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, frameType + " frame on stream 0");
        }
      } else {
        // the guard must cover both directions: the
        // connection-scoped frames must never carry a NON-zero stream id
        // (RFC 7540 6.5/6.7/6.8) - a stream-N SETTINGS would walk the
        // whole stream registry and mutate every window
        final FrameType frameType = frame.getHeader().type();
        if (frameType == FrameType.SETTINGS || frameType == FrameType.PING || frameType == FrameType.GOAWAY) {
          throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR,
              frameType + " frame on stream " + streamId + " (connection frames carry stream 0)");
        }
      }

      // rfc7540 (section 6.5): SETTINGS frames always apply to a
      // connection, never a single stream.
      switch (frame.getHeader().type()) {
        case SETTINGS:
          // RFC 7540 6.2: any frame other than CONTINUATION during
          // an incomplete header block is a connection error (the
          // DATA/HEADERS/PRIORITY/UNKNOWN cases already guard)
          if (inHeaders) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "SETTINGS frame during incomplete header block");
          }
          // the limit is already enforced from construction; the ack needs no further action
          if (!frame.getHeader().flags().contains(FrameFlag.ACK)) {
            updateRemoteSettings((SettingsFrame) frame);
            sendSettingsAck();
          }
          continue;
        case GOAWAY:
          if (inHeaders) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "GOAWAY frame during incomplete header block");
          }
          final GoAwayFrame goaway = (GoAwayFrame) frame;
          if (goaway.errorCode == Http2ErrorCode.NO_ERROR) {
            // graceful shutdown (RFC 7540 6.8): the peer will not
            // open new streams beyond lastSeenStream. finish the
            // in-flight streams and refuse anything newer; the
            // connection itself stays up until the peer (or the
            // idle cleaner) closes it - closing on our side would
            // break the REFUSED_STREAM delivery the client may
            // still rely on. min: RFC 7540 6.8 says a later GOAWAY
            // NARROWS the boundary (its last-stream-id never grows),
            // so the newest - smallest - id is the one the peer has
            // committed to; keeping the max would accept a new stream
            // the peer has already promised not to process
            final int goawayBoundary = goaway.lastSeenStream;
            final int previousGoawayStreamId = clientGoawayStreamId;
            clientGoawayStreamId =
                previousGoawayStreamId < 0 ? goawayBoundary : Math.min(previousGoawayStreamId, goawayBoundary);
            logger.log(Level.DEBUG, () -> "received GOAWAY, last stream " + goaway.lastSeenStream + ", draining");
            continue;
          }
          throw new IOException("received GOAWAY from remote " + goaway.errorCode);
        case PING:
          if (inHeaders) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "PING frame during incomplete header block");
          }
          if (frame.getHeader().flags().contains(FrameFlag.ACK)) {
            // our own keepalive ping's ACK: it must NOT count as
            // connection activity, or an idle h2 connection that
            // faithfully ACKs pings never appears idle to the
            // cleaner - never shrunk, never idle-closed, never
            // counted toward connection.maxIdleCount, while h1
            // keep-alive connections ARE reaped. restore the
            // pre-read timestamp, mirroring what the ping task
            // does around its own write
            httpConnection.setLastActivityTime(preFrameActivity);
            final PingFrame ack = (PingFrame) frame;
            final long ackPayload = FrameWireBytes.readLong(ack.body, 0, 8);
            final long outstanding = outstandingPingPayload;
            if (outstanding != 0 && ackPayload == outstanding) {
              outstandingPingPayload = 0;
              logger.log(Level.TRACE, "keepalive ping acknowledged");
            } else if (outstanding != 0) {
              logger.log(Level.TRACE, "ignored PING ACK whose payload does not match the outstanding keepalive ping");
            }
          } else {
            sendPingAck((PingFrame) frame);
          }
          continue;
        case WINDOW_UPDATE:
          if (inHeaders) {
            // RFC 7540 6.2: only CONTINUATION may follow an incomplete
            // header block. letting a stream-level WINDOW_UPDATE fall
            // through to the common path would dispatch a request from
            // the PARTIAL header block and wedge the state machine; a
            // connection-level one (stream 0) during the block is equally
            // illegal (a stream-N WINDOW_UPDATE would act on the connection)
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "WINDOW_UPDATE frame received during headers receive");
          }
          if (streamId == 0) {
            final int windowSizeIncrement = ((WindowUpdateFrame) frame).getWindowSizeIncrement();
            if (windowSizeIncrement == 0) {
              // RFC 7540 6.9: a zero increment on the connection (stream 0)
              // is a connection error - here the GOAWAY scope is correct
              throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "connection window size increment == 0");
            }
            sendWindow.addAndGet(windowSizeIncrement);
            if (logger.isLoggable(Level.DEBUG)) {
              logger.log(Level.DEBUG,
                  () -> "received connection window update " + windowSizeIncrement + ", new size " + sendWindow.get());
            }
            if (sendWindow.get() > Integer.MAX_VALUE) {
              throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL_ERROR, "maximum window size exceeded");
            }
            // wake every stream's writer when any is parked on the
            // CONNECTION window (exhausted by other streams'
            // traffic): only its own stream-level WINDOW_UPDATE
            // would otherwise unpark it - its own credit never
            // arrives while its data cannot be sent. spurious
            // unparks (stream window still exhausted) are
            // harmless: the writer re-checks and re-parks. the
            // parkedWriters gate skips the O(streams) loop when
            // nobody is parked (writers count themselves BEFORE
            // the re-check, so a WINDOW_UPDATE processed after
            // the count sees it, and one processed before it is
            // caught by the re-check - no wakeup is lost)
            if (parkedWriters.get() > 0) {
              for (final var stream : http2Streams.values()) {
                stream.wakeupWriter();
              }
            }
            continue;
          }
          break;
        case UNKNOWN:
          if (inHeaders) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "UNKNOWN frame received while headers being received");
          }
          // unknown/unsupported frame types must be ignored
          // (RFC 7540 4.1): routing them into the stream dispatch
          // below would create a phantom stream from an empty
          // header block and kill the connection on validation
          continue;
        case DATA:
          // flow control accounting uses the full frame payload length
          // (including any PADDED bytes), not the stripped body (RFC 7540 6.9)
          if (receiveWindow.addAndGet(-frame.getHeader().length()) < 0) {
            // the peer sent beyond the connection flow control window
            throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL_ERROR, "connection flow control window exceeded");
          }
          // activity-driven auto-tune: a client that has pushed a full
          // window's worth since the last growth is window-cycling - double
          // the target so its bursts stop paying a WINDOW_UPDATE round trip
          // per window. idle or trickle senders never reach the trigger.
          // bounded by http2AutoTuneMaxWindowSize: 0b switches tuning off, so
          // the same non-positive check gates the growth. frozen while
          // the connection window is gated: arrival-driven growth would
          // let a slow handler's backlog feed its own doubling
          bytesSinceGrowth += frame.getHeader().length();
          final int currentWindowTarget = windowTarget;
          if (autoTuneCap > 0 && !connectionWindowGated && currentWindowTarget < autoTuneCap
              && bytesSinceGrowth >= currentWindowTarget) {
            windowTarget = (int) Math.min(currentWindowTarget * 2L, autoTuneCap);
            replenishThreshold = replenishThresholdFor(windowTarget);
            bytesSinceGrowth = 0;
          }
          // replenish before the remaining window drops below what a
          // full-size DATA frame needs: a client that only sends whole
          // frames (frame size = our advertised SETTINGS_MAX_FRAME_SIZE,
          // a legal implementation choice) otherwise stalls forever when
          // the remainder falls between a bare 10% threshold and its
          // frame size - the client waits for credit, the server waits
          // for data. the half-window floor matches the stream-level
          // policy (DataIn flushes at initialWindowSize/2).
          // the threshold is clamped to the target window: a
          // threshold above it (maxFrameSize > windowTarget)
          // would trigger replenishment with the window already at the
          // target and send a zero/negative increment.
          // the watermark gate: parse-side credit keeps the client's
          // connection window open, so without this check a connection
          // full of slow handlers accumulates an unbounded combined
          // DataIn backlog (the stream-level gate alone bounds each
          // stream, but auto-tuned stream windows grow to the same cap
          // as the connection window, so N streams can still hold
          // N x cap). when the combined backlog is above 2x the
          // connection window target the replenishment is withheld and
          // the client's connection window drains on its own; the
          // handlers' recovery paths re-open it once the total drops
          // below the gate. fast connections keep a few frames buffered
          // and never trip this
          if (receiveWindow.get() < replenishThreshold) {
            if (connectionWindowGated || totalDataInBacklog() > 2L * windowTarget) {
              connectionWindowGated = true;
            } else {
              sendWindowUpdate();
            }
          }
          if (inHeaders) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "DATA frame received while headers being received");
          }
          break;
        case HEADERS:
          if (inHeaders) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "HEADERS frame received on open stream");
          }
          // check for an existing stream FIRST: a trailer HEADERS on an
          // interleaved (older, still open) stream is legal and must not
          // be rejected by the out-of-order guard below, which would
          // kill every concurrent stream with a GOAWAY
          final var stream = http2Streams.get(boxedStreamId);
          if (stream != null) {
            if (stream.isOpen() && !stream.isHalfClosed()) {
              // HEADERS following DATA on an open stream is a trailer
              // (RFC 7540 8.1.2.3): consume it and discard the contents
              final HeadersFrame trailerFrame = (HeadersFrame) frame;
              addHeaderFragment(trailerFrame.getHeaderBlock());
              if (!trailerFrame.getHeader().flags().contains(FrameFlag.END_HEADERS)) {
                // multi frame trailer: remember the END_STREAM flag of the
                // HEADERS frame - it is consumed when the last CONTINUATION
                // completes the block
                pendingTrailerEndStream = trailerFrame.getHeader().flags().contains(FrameFlag.END_STREAM);
                inHeaders = true;
                inTrailerBlock = true;
                openStreamId = streamId;
                continue;
              }
              completeTrailer(stream, streamId, trailerFrame.getHeader().flags().contains(FrameFlag.END_STREAM), true);
              continue;
            }
            // HEADERS on a closed or half closed stream is a stream error
            // (RFC 7540 5.1): reset the stream, not the connection.
            // the block must still be assembled and DECODED
            // (contents discarded): the HPACK dynamic table is
            // connection-level state and an indexed field in an
            // undecoded block desyncs every later request on this
            // connection
            final HeadersFrame staleFrame = (HeadersFrame) frame;
            addHeaderFragment(staleFrame.getHeaderBlock());
            if (!staleFrame.getHeader().flags().contains(FrameFlag.END_HEADERS)) {
              pendingTrailerEndStream = staleFrame.getHeader().flags().contains(FrameFlag.END_STREAM);
              inHeaders = true;
              inTrailerBlock = true;
              openStreamId = streamId;
              stream.sendResetOnce(Http2ErrorCode.STREAM_CLOSED);
              // the block must still be assembled before the stream can be
              // closed (an undecoded HPACK block desyncs the connection
              // table), so the close is deferred to the CONTINUATION
              // completion below; a second RST there is forbidden (the
              // one-shot flag also absorbs the reset receiveTrailer may
              // run on a content-length mismatch)
              trailerBlockServerReset = true;
              continue;
            }
            completeTrailer(stream, streamId, staleFrame.getHeader().flags().contains(FrameFlag.END_STREAM), false);
            stream.resetAndClose(Http2ErrorCode.STREAM_CLOSED);
            continue;
          }
          // from here on this must be a NEW stream
          if (streamId < lastSeenStreamId) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "HEADERS frame received out of order");
          }
          if (streamId == lastSeenStreamId) {
            // a HEADERS block for a stream we already closed and
            // unregistered (reused id, or a trailer arriving after an early
            // server close): assemble and DECODE it to keep the HPACK
            // dynamic table in sync, then let the tombstone decide the
            // response (trailer validation vs STREAM_CLOSED)
            final HeadersFrame staleFrame = (HeadersFrame) frame;
            addHeaderFragment(staleFrame.getHeaderBlock());
            if (!staleFrame.getHeader().flags().contains(FrameFlag.END_HEADERS)) {
              pendingTrailerEndStream = staleFrame.getHeader().flags().contains(FrameFlag.END_STREAM);
              inHeaders = true;
              inTrailerBlock = true;
              openStreamId = streamId;
              continue;
            }
            completeTrailer(null, streamId, staleFrame.getHeader().flags().contains(FrameFlag.END_STREAM), true);
            continue;
          }
          final HeadersFrame headersFrame = (HeadersFrame) frame;
          addHeaderFragment(headersFrame.getHeaderBlock());
          if (!headersFrame.getHeader().flags().contains(FrameFlag.END_HEADERS)) {
            // remember the END_STREAM flag of the HEADERS frame: it
            // cannot ride on the CONTINUATION frames that complete
            // the block, and losing it leaves a body-reading
            // handler parked forever
            pendingEndStream = headersFrame.getHeader().flags().contains(FrameFlag.END_STREAM);
            inHeaders = true;
            openStreamId = streamId;
            continue;
          }
          break;
        case CONTINUATION:
          if (inHeaders && frame.getHeader().streamIdentifier() != openStreamId) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "CONTINUATION frame received on stream " + streamId
                + " while the open header block belongs to stream " + openStreamId);
          }
          if (!inHeaders) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "CONTINUATION frame received on closed stream");
          }
          final ContinuationFrame continuationFrame = (ContinuationFrame) frame;
          addHeaderFragment(continuationFrame.getHeaderBlock());
          if (!continuationFrame.getHeader().flags().contains(FrameFlag.END_HEADERS)) {
            continue;
          }
          if (inTrailerBlock) {
            // a multi frame trailer is complete (RFC 7540 8.1.2.3):
            // complete it even when the stream was closed and
            // unregistered while the block was in flight - the HPACK
            // dynamic table is connection-wide and must stay in sync,
            // and the assembly state must reset, or inHeaders stays
            // wedged and the next HEADERS frame kills the connection
            // with GOAWAY (the trailer itself is then ignored)
            inHeaders = false;
            inTrailerBlock = false;
            final Http2Stream trailerStream = http2Streams.get(boxedStreamId);
            final boolean staleResetSent = trailerBlockServerReset;
            trailerBlockServerReset = false;
            completeTrailer(trailerStream, boxedStreamId, pendingTrailerEndStream, !staleResetSent);
            if (staleResetSent && trailerStream != null) {
              // the RST went out at detection time; finish the local teardown
              // now that the block (and its HPACK effect) is consumed
              trailerStream.closedAfterReset();
            }
            continue;
          }
          // header block of a NEW stream complete: fall through to the
          // dispatch below, which creates the stream
          break;
        case PRIORITY:
          if (inHeaders) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "PRIORITY frame received during headers receive");
          }
          if (streamId == 0) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "PRIORITY frame received on stream 0");
          }
          // stream priority is ignore for now
          continue;
        case RST_STREAM:
          // RFC 7540 6.2: only CONTINUATION may follow an incomplete
          // header block (every other case
          // guards, this one did not)
          if (inHeaders) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "RST_STREAM frame during incomplete header block");
          }
          // any RST_STREAM (including NO_ERROR and codes the enum
          // does not know) must close the stream: the peer considers
          // it cancelled
          if (streamId == 0) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "RST_STREAM frame received on stream 0");
          }
          if (http2Streams.get(boxedStreamId) == null) {
            if (streamId <= lastSeenStreamId) {
              // RST_STREAM on a closed stream does not need a frame back,
              // but it does close the remote half: later DATA/HEADERS on
              // that stream must be answered STREAM_CLOSED
              markClosedStreamPeerReset(streamId);
              continue;
            }
            // RFC 9113 6.4: RST_STREAM on an IDLE stream is a connection
            // error of type PROTOCOL_ERROR (unlike DATA/WINDOW_UPDATE on
            // idle, the spec calls this out explicitly in 6.4). Do NOT
            // advance lastSeenStreamId: an idle stream is never opened by
            // a RST, so the high-water mark must stay put.
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "RST_STREAM frame received on idle stream");
          }
          break;
        default:
          if (inHeaders) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR,
                frame.getHeader().type() + " frame received during headers receive");
          }
          // RFC 9113 6.7: only a peer that recommended push receives a
          // PUSH_PROMISE, and this server advertises SETTINGS_ENABLE_PUSH=0.
          // unlike an extension frame it cannot be skipped: the frame carries a
          // header block no other branch decodes, and the HPACK dynamic table
          // is connection-wide - an undecoded block desyncs every later request
          // on this connection. ending the connection is the specified response
          // and makes the desync moot
          if (frame.getHeader().type() == FrameType.PUSH_PROMISE) {
            throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "client-initiated PUSH_PROMISE is not permitted");
          }
          // unknown or unsupported frame types (e.g. extension frames) must not
          // reach the stream dispatch below: they would create a phantom stream
          // from nothing
          continue;
      }

      // we can only get here if we have a complete set of headers
      Http2Stream targetStream = http2Streams.get(boxedStreamId);

      if (targetStream == null && lastSeenStreamId < streamId) {
        final FrameType frameType = frame.getHeader().type();
        if (frameType != FrameType.HEADERS && frameType != FrameType.CONTINUATION) {
          // a DATA or stream-level WINDOW_UPDATE frame on a never-opened
          // (idle) stream id is a connection error (RFC 7540 5.1: only
          // HEADERS and PRIORITY may be sent on an idle stream - PRIORITY
          // is consumed by its own case and never reaches here). Falling
          // through to the stream creation below instead would let the
          // HPACK-decode of the EMPTY header-block assembly fail the
          // ":path" validation - the same GOAWAY outcome, but via a
          // misleading error message and the phantom-stream machinery
          // (an empty decode, a registry peak bump, and a path a REFUSED
          // stream's in-flight frames could also reach - see the
          // lastSeenStreamId advance in the refusal branches below)
          throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, frameType + " frame on idle stream " + streamId);
        }
        if (clientGoawayStreamId >= 0 && streamId > clientGoawayStreamId) {
          // the peer promised (GOAWAY) not to open streams beyond
          // this id: refuse the stream, keep the connection alive
          // for in-flight work (RFC 7540 6.8). the block is decoded
          // (discarded) to keep the HPACK dynamic table in sync
          resetClosedStream(Http2ErrorCode.REFUSED_STREAM, streamId);
          completeTrailer(null, streamId, false, false);
          inHeaders = false;
          // the refused block's END_STREAM belongs to a stream that no
          // longer exists: leaving it set hands a spurious end-of-body to
          // the NEXT stream whose block completes via CONTINUATION
          pendingEndStream = false;
          // the refusal PROCESSED this id: advance lastSeenStreamId so the
          // refused stream's later in-flight frames (DATA/WU the client sent
          // before seeing the RST) hit the closed-stream ignore branch below.
          // without the advance they re-entered this creation branch - and
          // with the registry back below the limit they fell through into
          // the phantom path, GOAWAYing every concurrent stream over one
          // legal in-flight frame
          lastSeenStreamId = streamId;
          continue;
        }
        final int currentSize = http2Streams.size();
        if (maxConcurrentStreams != ServerConfig.UNLIMITED && currentSize >= maxConcurrentStreams) {
          // stream level error: refuse this single stream, not the
          // whole connection (RFC 7540 5.1.2). the block is decoded
          // (discarded) to keep the HPACK dynamic table in sync
          resetClosedStream(Http2ErrorCode.REFUSED_STREAM, streamId);
          completeTrailer(null, streamId, false, false);
          // reset the header block state or the client's legitimate
          // retry (RFC 7540 5.1.2 invites retry after REFUSED_STREAM)
          // hits the inHeaders guard and kills ALL streams with GOAWAY
          inHeaders = false;
          pendingEndStream = false;
          // same lastSeenStreamId advance as the GOAWAY refusal above: the
          // refused stream's in-flight frames must not re-enter the creation
          // branch once the registry dips back below the limit
          lastSeenStreamId = streamId;
          continue;
        }
        peakConcurrentStreams = Math.max(peakConcurrentStreams, currentSize);
        decodedHeaderBlockScratch = FrameWireBytes.concat(headerBlockFragments, decodedHeaderBlockScratch);
        final byte[] headerBlock = decodedHeaderBlockScratch;
        // decode straight into the validated scratch: the sink delegates
        // to addHeaderField, so pseudo-header/duplicate checks still run
        // without the raw-list-plus-copy round trip
        final HeaderFieldValidator fields = headerFieldScratch;
        fields.reset();
        hpack.decodeInto(headerBlock, fields);
        // streamID is not present and has to be greater than all
        // the stream IDs present
        try {
          fields.validate();
        } catch (Http2Exception e) {
          // RFC 9113 8.3.1: a malformed request (prohibited connection
          // field, bad pseudo-header order or duplicate, te other than
          // trailers, a missing required pseudo-header, an oversized
          // decoded list) is a STREAM error. the block was already decoded
          // to its end, so the connection-wide dynamic table stays in sync
          // and only this request dies instead of every multiplexed stream
          logger.log(Level.DEBUG, "http2 rejecting stream " + streamId + " as malformed: " + e.getMessage());
          resetClosedStream(e.getErrorCode(), streamId);
          headerBlockFragments.clear();
          headerBlockBytes = 0;
          inHeaders = false;
          pendingEndStream = false;
          // this id was processed: its in-flight frames must fall into the
          // closed-stream ignore branch rather than re-enter creation
          lastSeenStreamId = streamId;
          continue;
        }
        // one slot is injected later (ServerImpl adds "Host" from :authority),
        // so size for that too: otherwise a 4-field HEADERS block allocates a
        // capacity-8 table and immediately resizes to 16 on every stream
        final HeaderMap requestHeaders = new HeaderMap((fields.size() + 1) * HeaderEntryTable.LOAD_FACTOR_RECIPROCAL);
        for (final HeaderField field : fields) {
          if (field.value == null) {
            logger.log(Level.TRACE, () -> "ignoring null header for " + field.getName());
          } else {
            // normalizedName is ALREADY the normalized shape
            // (HeaderField.normalize), so the redundant
            // rescan in add() is skipped - same fast path as
            // the h1 parser
            requestHeaders.addNormalized(field.normalizedName, field.value);
          }
        }
        headerBlockFragments.clear();
        headerBlockBytes = 0;
        inHeaders = false;
        targetStream = new Http2Stream(streamId, this, requestHeaders, handler);
        registerStream(boxedStreamId, targetStream);
        lastSeenStreamId = streamId;
      } else if (targetStream == null) {
        if (streamId <= lastSeenStreamId) {
          // a frame on an unregistered stream with a processed id. a HEADERS/
          // CONTINUATION block with a REUSED stream id also lands here: reset
          // BOTH halves of the assembly state - the completing CONTINUATION
          // breaks out of the switch with inHeaders still set, and leaving it
          // set makes the next stream-level frame trip a "during headers
          // receive" error that GOAWAYs every concurrent stream.
          // DATA is answered per RFC 9113 5.1 when the stream is fully closed:
          // STREAM_CLOSED. a stream only half-closed (local) after an early
          // response still accepts the rest of its request body; discard it.
          // a stream we already reset gets no second RST.
          if (frame.getHeader().type() == FrameType.DATA) {
            final long info = closedStreamInfo(streamId);
            // already reset by us: ignore in-flight DATA (one RST per stream)
            final boolean alreadyReset = info >= 0 && (info & CLOSED_SERVER_RST) != 0;
            if (!alreadyReset && (info < 0 || (info & CLOSED_REMOTE_ENDED) != 0)) {
              resetClosedStream(Http2ErrorCode.STREAM_CLOSED, streamId);
            }
          }
          headerBlockFragments.clear();
          headerBlockBytes = 0;
          pendingEndStream = false;
          inHeaders = false;
          logger.log(Level.TRACE, () -> "received " + frame.getHeader().type() + " on closed stream " + streamId);
          continue;
        }
        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR,
            "frame " + frame.getHeader().type() + ", stream " + streamId + " not in order");
      }

      targetStream.processFrame(frame);
      if (pendingEndStream && frame.getHeader().type() == FrameType.CONTINUATION) {
        // a new stream's header block just completed via CONTINUATION:
        // re-apply the END_STREAM flag recorded from the HEADERS frame
        // (processFrame saw only the CONTINUATION, which cannot carry
        // it) so the request body is at EOF for the handler
        targetStream.receiveTrailer(true);
        pendingEndStream = false;
      }
    }
  }

  /**
   * sum of every registered stream's DataIn backlog (arrived minus
   * consumed). called from the reader's DATA gate and from the handler-side
   * recovery (both sides tolerate the documented one-frame transient error
   * on the per-stream counters). O(streams) but only on the replenish path
   * where the receive window is already below its threshold - a few times
   * per window's worth of data, not per frame
   */
  long totalDataInBacklog() {
    long total = 0;
    for (final var stream : http2Streams.values()) {
      total += stream.dataInBacklog.get();
    }
    return total;
  }

  /**
   * consumption-side connection-window recovery (called by
   * Http2Stream.recoverConnectionWindow with the connection lock held and
   * the combined backlog verified below the gate): top the connection
   * window back up to its target. the caller holds the lock, so this cannot
   * race the reader's sendWindowUpdate into double-crediting
   */
  void replenishGatedConnectionWindow() throws IOException {
    final int current = receiveWindow.get();
    final int increment = windowTarget - current;
    if (increment <= 0) {
      // already at or above the target (the window can exceed the target
      // only transiently via a SETTINGS delta): nothing to return
      return;
    }
    receiveWindow.addAndGet(increment);
    final WindowUpdateFrame frame = new WindowUpdateFrame(0, increment);
    frame.writeTo(outputStream);
    outputStream.flush();
    if (logger.isLoggable(Level.DEBUG)) {
      logger.log(Level.DEBUG, () -> "recovery connection window update " + increment);
    }
  }

  /** updateRemoteSettings. */
  public void updateRemoteSettings(final SettingsFrame remoteSettingFrame) throws Http2Exception {
    logger.log(Level.TRACE, () -> "updating remote settings");

    // RFC 9113 6.5: each parameter replaces any existing value, and the
    // parameters of one SETTINGS frame are processed in the order they
    // appear. A repeated identifier is therefore legal and the last value
    // wins; each delta is applied against the value the previous occurrence
    // left in remoteSettings.
    for (final SettingEntry parameter : remoteSettingFrame.getSettingParameters()) {
      if (parameter.identifier == SettingId.SETTINGS_INITIAL_WINDOW_SIZE) {
        applyInitialWindowSize(parameter);
      }
      if (parameter.identifier == SettingId.SETTINGS_MAX_FRAME_SIZE) {
        applyMaxFrameSize(parameter);
      }
      getRemoteSettings().set(parameter);
    }
  }

  private void applyInitialWindowSize(final SettingEntry parameter) throws Http2Exception {
    if (parameter.value > Integer.MAX_VALUE) {
      throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL_ERROR,
          "Invalid value for SETTINGS_INITIAL_WINDOW_SIZE " + parameter.value);
    }
    logger.log(Level.DEBUG, () -> "received initial window size of " + parameter.value);
    final long oldInitialWindowSize =
        remoteSettings.getOrDefault(SettingId.SETTINGS_INITIAL_WINDOW_SIZE, SettingEntry.DEFAULT_INITIAL_WINDOWSIZE).value;
    final long delta = parameter.value - oldInitialWindowSize;
    for (final var stream : http2Streams.values()) {
      final long updated = stream.sendWindow.addAndGet(delta);
      // RFC 7540 6.9.1: a stream window exceeding 2^31-1 after
      // the delta MUST be a connection error (the sibling
      // WINDOW_UPDATE paths already check; this path did not)
      if (updated > Integer.MAX_VALUE) {
        throw new Http2Exception(Http2ErrorCode.FLOW_CONTROL_ERROR,
            "stream send window overflow after SETTINGS_INITIAL_WINDOW_SIZE delta");
      }
      if (delta > 0) {
        // wake writers parked on their stream window: the grown
        // window may let them proceed now (the same wake gap
        // the connection-level WINDOW_UPDATE had)
        stream.wakeupWriter();
      }
    }
  }

  private void applyMaxFrameSize(final SettingEntry parameter) throws Http2Exception {
    // RFC 7540 6.5.2: valid range is 16384..16777215 and an
    // out-of-range value is a connection error
    if (parameter.value < 16_384 || parameter.value > 16_777_215) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "Invalid value for SETTINGS_MAX_FRAME_SIZE " + parameter.value);
    }
    logger.log(Level.DEBUG, () -> "received max frame size " + parameter.value);
    remoteMaxFrameSize = (int) parameter.value;
  }

  /** sendSettingsAck. */
  public void sendSettingsAck() throws IOException {
    final byte[] frame = FrameHeader.encode(0, FrameType.SETTINGS, FlagSet.of(FrameFlag.ACK), 0);
    writeFrame(frame);
    if (logger.isLoggable(Level.TRACE)) {
      logger.log(Level.TRACE, () -> "sent Settings Ack");
    }
  }

  /** sendMySettings. */
  public void sendMySettings() throws IOException {
    final FrameHeader header = new FrameHeader(0, FrameType.SETTINGS, FrameFlag.NONE, 0);
    final SettingsFrame frame = new SettingsFrame(header);
    localSettings.forEach(setting -> frame.getSettingParameters().add(setting));
    writeFrame(frame.encode());
    if (logger.isLoggable(Level.TRACE)) {
      logger.log(Level.TRACE, () -> "sent My Settings");
    }
  }

  /** sendWindowUpdate. */
  public void sendWindowUpdate() throws IOException {
    // the whole read-target-add-send sequence must be atomic against the
    // consumption-side replenishGatedConnectionWindow (handler thread, under
    // the same lock): two threads reading the same stale `current` would
    // each grant a full increment and push the connection window past its
    // target, loosening exactly the memory bound the gate exists for
    lock();
    try {
      final int current = receiveWindow.get();
      final int increment = windowTarget - current;
      if (increment <= 0) {
        // nothing to replenish - either the window is already at the
        // target, or the configured connection window is below the RFC
        // 7540 initial 65535 the counter started from. a zero or
        // negative increment is a protocol error for the peer (the
        // negative value decodes as ~4G unsigned)
        return;
      }
      try {
        receiveWindow.addAndGet(increment);
        final WindowUpdateFrame frame = new WindowUpdateFrame(0, increment);
        writeFrame(frame.encode());
      } finally {
        if (logger.isLoggable(Level.DEBUG)) {
          logger.log(Level.DEBUG, () -> "sent connection window update, previous " + current + ", now " + receiveWindow.get());
        }
      }
    } finally {
      unlock();
    }
  }

  /**
   * GOAWAY under tryLock: for callers on user/Timer threads (stop(),
   * the cleaner) that must not block behind a stalled frame write. a
   * skipped GOAWAY only loses the graceful-drain hint
   */
  public void sendGoAwayIfIdle(final Http2ErrorCode errorCode) throws IOException {
    if (!tryLock()) {
      return;
    }
    try {
      sendGoAway(errorCode);
    } finally {
      unlock();
    }
    // best-effort: stop() allows this helper 500ms; wait just long enough for
    // the writer to actually send the GOAWAY to a responsive peer
    awaitFlushBounded(250);
  }

  /** sendGoAway. */
  public void sendGoAway(final Http2ErrorCode errorCode) throws IOException {
    lock();
    try {
      final GoAwayFrame frame = new GoAwayFrame(errorCode, lastSeenStreamId);
      frame.writeTo(outputStream);
      outputStream.flush();
    } finally {
      unlock();
    }
    logger.log(Level.TRACE, () -> "Sent GoAway " + errorCode + ", last stream " + lastSeenStreamId);
  }

  /** sendResetStream. */
  public void sendResetStream(final Http2ErrorCode errorCode, final int streamId) throws IOException {
    final ResetStreamFrame frame = new ResetStreamFrame(errorCode, streamId);
    writeFrame(frame.encode());
    logger.log(Level.TRACE, () -> "Sent ResetStream " + errorCode);
  }

  /**
   * the per-server keepalive ping. Unlike every other frame write this one
   * runs on the SINGLE shared beeico-bixi-h2-ping timer thread and must never
   * queue behind a writer: a peer that grants a large window and then stops
   * reading leaves a handler thread parked inside {@code outputStream.write}
   * WITH the connection lock held, and blocking here would stop keepalive
   * detection for every other h2 connection this server owns (the same reason
   * the idle cleaner uses tryLock). a skipped round costs nothing: the stalled
   * connection's activity clock goes stale and the cleaner reaps it
   * @return true if the ping went out, false if the write lock was contended
   */
  public boolean sendKeepalivePing() throws IOException {
    if (outstandingPingPayload != 0) {
      logger.log(Level.TRACE, "keepalive ping skipped, previous probe is still unanswered");
      return false;
    }
    if (!lock.tryLock()) {
      logger.log(Level.TRACE, "keepalive ping skipped, connection write lock is held");
      return false;
    }
    long seq = pingPayloadSeq.incrementAndGet();
    if (seq == 0) {
      seq = pingPayloadSeq.incrementAndGet();
    }
    final long payload = seq;
    try {
      outstandingPingSentAt = System.currentTimeMillis();
      outstandingPingPayload = payload;
      final PingFrame frame = new PingFrame(payload);
      outputStream.write(frame.encode());
      outputStream.flush();
    } catch (IOException | RuntimeException failed) {
      outstandingPingPayload = 0;
      throw failed;
    } finally {
      unlock();
    }
    logger.log(Level.TRACE, () -> "Sent Ping " + payload);
    return true;
  }

  /**
   * true when a keepalive PING is still unanswered after {@code timeoutMillis}:
   * the connection is half-open and must be closed by the liveness pass
   */
  public boolean keepalivePingTimedOut(final long timeoutMillis) {
    final long sentAt = outstandingPingSentAt;
    return outstandingPingPayload != 0 && sentAt != 0 && System.currentTimeMillis() - sentAt >= timeoutMillis;
  }

  private void sendPingAck(final PingFrame ping) throws IOException {
    final PingFrame frame = new PingFrame(ping);
    writeFrame(frame.encode());
    logger.log(Level.TRACE, "Sent Ping Ack");
  }

  /** StreamHandler. */
  public interface StreamHandler {

    /** handleStream. */
    void handleStream(Http2Stream stream, InputStream in, OutputStream out) throws IOException;

    /** getExecutor. */
    Executor getExecutor();

    /**
     * An immutable response pre-registered for this request path, or null.
     * When non-null and the request has no body, the connection reader may
     * serve it inline (no per-stream VT). Implementations that do not support
     * this return null and keep the ordinary executor path.
     */
    default com.beeico.bixi.api.PreRenderedResponse preRenderedFor(String path) {
      return null;
    }

  }

}
