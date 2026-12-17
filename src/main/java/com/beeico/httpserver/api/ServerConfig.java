package com.beeico.httpserver.api;

/**
 * Process-wide immutable settings derived from system properties.
 * <p>Values are snapshotted when this class is initialized; changing a system
 * property afterwards has no effect. Every server instance in the same JVM
 * shares this snapshot. To isolate tuning between deployments, run separate
 * JVMs with their own {@code -Dcom.beeico.httpserver.*} properties.</p>
 */
public final class ServerConfig {

  private static final int DEFAULT_IDLE_TIMER_SCHEDULE_MILLIS = 10000;

  private static final long DEFAULT_IDLE_INTERVAL_IN_SECS = 30;

  private static final int DEFAULT_MAX_CONNECTIONS = -1;

  private static final int DEFAULT_MAX_IDLE_CONNECTIONS = 200;

  private static final long DEFAULT_MAX_REQ_TIME_SECS = -1;

  private static final int DEFAULT_MAX_REQ_HEADERS = 200;

  /**
   * default request header block budget: 8KB matches Tomcat/Jetty/Netty
   * and covers browser-sized blocks (15-20 fields plus a normal cookie)
   */
  private static final int DEFAULT_MAX_REQ_HEADER_SIZE = 8 * 1024;

  private static final long DEFAULT_MAX_REQUEST_BODY_SIZE = -1;

  private static final long DEFAULT_DRAIN_AMOUNT = 64 * 1024;

  private static final int DEFAULT_HTTP2_MAX_FRAME_SIZE = 16384;

  private static final int DEFAULT_HTTP2_INITIAL_WINDOW_SIZE = 65535;

  private static final int DEFAULT_HTTP2_CONNECTION_WINDOW_SIZE = 65535;

  private static final int DEFAULT_HTTP2_MAX_CONCURRENT_STREAMS = 100;

  private static final int DEFAULT_HTTP2_MAX_HEADER_BLOCK_SIZE = 128 * 1024;

  /** RFC 9113 SETTINGS_HEADER_TABLE_SIZE (HPACK decoder table at the peer) */
  private static final int DEFAULT_HTTP2_HEADER_TABLE_SIZE = 4096;

  /** RFC 9113 SETTINGS_MAX_HEADER_LIST_SIZE advertised to peers */
  private static final int DEFAULT_HTTP2_MAX_HEADER_LIST_SIZE = 64 * 1024;

  private static final long DEFAULT_HTTP2_PING_INTERVAL_MILLIS = 5000;

  private static final int DEFAULT_HTTP2_AUTO_TUNE_MAX_WINDOW = 512 * 1024;

  private static final int DEFAULT_MAX_REQ_LINE_SIZE = 64 * 1024;

  private static final int DEFAULT_MAX_WS_FRAME_SIZE = 4 * 1024 * 1024;

  private static final int DEFAULT_MAX_WS_MESSAGE_SIZE = 4 * 1024 * 1024;

  private static final long DEFAULT_SSL_HANDSHAKE_TIMEOUT_SECS = 30;

  /**
   * HeaderMap reuse: request AND response headers are recycled on exchange
   * close so keep-alive connections stop allocating keys[]/values[] on every
   * request. Handlers must not retain getRequestHeaders() or
   * getResponseHeaders() past exchange close; both tables are cleared and
   * reused. Set -Dcom.beeico.httpserver.poolRequestHeaders=false to disable
   * both pools (JDK-compatible no-reuse behaviour).
   */
  private static final boolean DEFAULT_POOL_REQUEST_HEADERS = true;

  private static final ServerConfig DEFAULT = new ServerConfig();

  private final long idleIntervalMillis;

  private final long idleTimerScheduleMillis;

  private final long drainAmount;

  private final int maxConnections;

  private final int maxIdleConnections;

  private final int maxReqHeaders;

  private final int maxReqHeaderSize;

  private final long maxRequestBodySize;

  private final long maxReqTimeMillis;

  private final boolean noDelay;

  private final boolean http2NoDelay;

  private final boolean virtualThreads;

  /** h2 connection reader runs on a platform thread instead of the server VT executor. */
  private final boolean http2PlatformReader;

  private final int bufferSize;

  private final int maxBufferedWebSocketBytes;

  private final boolean http2OverSSL;

  private final boolean http2OverNonSSL;

  private final int http2MaxFrameSize;

  private final int http2InitialWindowSize;

  private final int http2ConnectionWindowSize;

  private final int http2MaxConcurrentStreams;

  private final boolean http2DisableFlushDelay;

  private final int http2AutoTuneMaxWindow;

  private final int http2MaxHeaderBlockSize;

  private final int http2HeaderTableSize;

  private final int http2MaxHeaderListSize;

  private final long http2PingIntervalMillis;

  private final int maxReqLineSize;

  private final int maxWebSocketFrameSize;

  private final int maxWebSocketMessageSize;

  private final long sslHandshakeTimeoutMillis;

  private final boolean poolRequestHeaders;

  private static long positiveOrDefault(long value, long fallback) {
    return value > 0 ? value : fallback;
  }

  private static int positiveOrDefault(int value, int fallback) {
    return value > 0 ? value : fallback;
  }

  private ServerConfig() {
    final String pkg = "com.beeico.httpserver";
    idleIntervalMillis = positiveOrDefault(Long.getLong(pkg + ".idleInterval", DEFAULT_IDLE_INTERVAL_IN_SECS) * 1000,
        DEFAULT_IDLE_INTERVAL_IN_SECS * 1000);
    idleTimerScheduleMillis = positiveOrDefault(Long.getLong(pkg + ".clockTick", DEFAULT_IDLE_TIMER_SCHEDULE_MILLIS),
        DEFAULT_IDLE_TIMER_SCHEDULE_MILLIS);
    maxConnections = Integer.getInteger(pkg + ".maxConnections", DEFAULT_MAX_CONNECTIONS);
    maxIdleConnections = Integer.getInteger(pkg + ".maxIdleConnections", DEFAULT_MAX_IDLE_CONNECTIONS);
    drainAmount = Math.max(Long.getLong(pkg + ".drainAmount", DEFAULT_DRAIN_AMOUNT), 0);
    maxReqHeaders =
        positiveOrDefault(Integer.getInteger(pkg + ".maxReqHeaders", DEFAULT_MAX_REQ_HEADERS), DEFAULT_MAX_REQ_HEADERS);
    maxReqHeaderSize = Math.max(Integer.getInteger(pkg + ".maxReqHeaderSize", DEFAULT_MAX_REQ_HEADER_SIZE), 0);
    maxRequestBodySize = Long.getLong(pkg + ".maxRequestBodySize", DEFAULT_MAX_REQUEST_BODY_SIZE);
    long maxReqTimeSecs = Long.getLong(pkg + ".maxReqTime", DEFAULT_MAX_REQ_TIME_SECS);
    maxReqTimeMillis = maxReqTimeSecs < 0 ? -1 : Math.min(maxReqTimeSecs, Long.MAX_VALUE / 1000) * 1000;
    noDelay = Boolean.parseBoolean(System.getProperty(pkg + ".nodelay", "true"));
    http2NoDelay = Boolean.parseBoolean(System.getProperty(pkg + ".http2Nodelay", "false"));
    virtualThreads = Boolean.parseBoolean(System.getProperty(pkg + ".virtualThreads", "true"));
    http2PlatformReader = Boolean.getBoolean(pkg + ".http2PlatformReader");
    bufferSize = Math.max(Integer.getInteger(pkg + ".bufferSize", 16384), 512);
    maxBufferedWebSocketBytes = Integer.getInteger(pkg + ".maxBufferedWebSocketBytes", 16 * 1024 * 1024);
    http2OverSSL = Boolean.getBoolean(pkg + ".http2OverSSL");
    http2OverNonSSL = Boolean.getBoolean(pkg + ".http2OverNonSSL");
    http2MaxFrameSize =
        Math.min(Math.max(Integer.getInteger(pkg + ".http2MaxFrameSize", DEFAULT_HTTP2_MAX_FRAME_SIZE), 16384), 16_777_215);
    http2InitialWindowSize = Math.min(
        Math.max(Integer.getInteger(pkg + ".http2InitialWindowSize", DEFAULT_HTTP2_INITIAL_WINDOW_SIZE), 0), Integer.MAX_VALUE);
    http2ConnectionWindowSize =
        Math.max(Integer.getInteger(pkg + ".http2ConnectionWindowSize", DEFAULT_HTTP2_CONNECTION_WINDOW_SIZE), 65535);
    http2MaxConcurrentStreams =
        Math.max(Integer.getInteger(pkg + ".http2MaxConcurrentStreams", DEFAULT_HTTP2_MAX_CONCURRENT_STREAMS), -1);
    http2DisableFlushDelay = Boolean.getBoolean(pkg + ".http2DisableFlushDelay");
    http2AutoTuneMaxWindow =
        Math.max(Integer.getInteger(pkg + ".http2AutoTuneMaxWindow", DEFAULT_HTTP2_AUTO_TUNE_MAX_WINDOW), 0);
    http2PingIntervalMillis = Long.getLong(pkg + ".http2PingIntervalMillis", DEFAULT_HTTP2_PING_INTERVAL_MILLIS);
    http2MaxHeaderBlockSize =
        positiveOrDefault(Integer.getInteger(pkg + ".http2MaxHeaderBlockSize", DEFAULT_HTTP2_MAX_HEADER_BLOCK_SIZE),
            DEFAULT_HTTP2_MAX_HEADER_BLOCK_SIZE);
    http2HeaderTableSize = Math.max(Integer.getInteger(pkg + ".http2HeaderTableSize", DEFAULT_HTTP2_HEADER_TABLE_SIZE), 0);
    http2MaxHeaderListSize =
        Math.max(Integer.getInteger(pkg + ".http2MaxHeaderListSize", DEFAULT_HTTP2_MAX_HEADER_LIST_SIZE), 0);
    maxReqLineSize =
        positiveOrDefault(Integer.getInteger(pkg + ".maxReqLineSize", DEFAULT_MAX_REQ_LINE_SIZE), DEFAULT_MAX_REQ_LINE_SIZE);
    maxWebSocketFrameSize = positiveOrDefault(Integer.getInteger(pkg + ".maxWebSocketFrameSize", DEFAULT_MAX_WS_FRAME_SIZE),
        DEFAULT_MAX_WS_FRAME_SIZE);
    maxWebSocketMessageSize = positiveOrDefault(
        Integer.getInteger(pkg + ".maxWebSocketMessageSize", DEFAULT_MAX_WS_MESSAGE_SIZE), DEFAULT_MAX_WS_MESSAGE_SIZE);
    sslHandshakeTimeoutMillis =
        positiveOrDefault(Long.getLong(pkg + ".sslHandshakeTimeout", DEFAULT_SSL_HANDSHAKE_TIMEOUT_SECS) * 1000,
            DEFAULT_SSL_HANDSHAKE_TIMEOUT_SECS * 1000);
    poolRequestHeaders =
        Boolean.parseBoolean(System.getProperty(pkg + ".poolRequestHeaders", Boolean.toString(DEFAULT_POOL_REQUEST_HEADERS)));
  }

  /** Returns the process-wide {@code com.beeico.httpserver.idleInterval} value. */
  public static long idleIntervalMillis() {
    return DEFAULT.idleIntervalMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.clockTick} value. */
  public static long idleTimerScheduleMillis() {
    return DEFAULT.idleTimerScheduleMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.drainAmount} value. */
  public static long drainAmount() {
    return DEFAULT.drainAmount;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxConnections} value. */
  public static int maxConnections() {
    return DEFAULT.maxConnections;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxIdleConnections} value. */
  public static int maxIdleConnections() {
    return DEFAULT.maxIdleConnections;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxReqHeaders} value. */
  public static int maxReqHeaders() {
    return DEFAULT.maxReqHeaders;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxReqHeaderSize} value. */
  public static int maxReqHeaderSize() {
    return DEFAULT.maxReqHeaderSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxRequestBodySize} value. */
  public static long maxRequestBodySize() {
    return DEFAULT.maxRequestBodySize;
  }

  /**
   * Returns the request processing timeout in milliseconds. The
   * {@code com.beeico.httpserver.maxReqTime} property is expressed in seconds;
   * -1 means unlimited.
   */
  public static long maxReqTime() {
    return DEFAULT.maxReqTimeMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.nodelay} value. */
  public static boolean noDelay() {
    return DEFAULT.noDelay;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2Nodelay} value. */
  public static boolean http2NoDelay() {
    return DEFAULT.http2NoDelay;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.virtualThreads} value. */
  public static boolean virtualThreads() {
    return DEFAULT.virtualThreads;
  }

  /**
   * Whether h2 connection readers use a dedicated platform-thread executor
   * (default off). JFR shows ForkJoinPool.deactivate/park dominates when
   * connection readers VirtualThread park on socket reads. A platform thread
   * per live h2 connection avoids that scheduler churn; request handlers
   * stay on the ordinary executor.
   * <p><b>Keep this off for short-lived connections</b> (browser-style
   * request-per-connection bursts): the executor is thread-per-task, so every
   * fresh connection pays an OS-thread create/destroy, while a virtual thread
   * is ~1us to create and parks for free. A 12-round A/B with one request per
   * new connection measured <b>-28.6% rps</b> with this on. It only pays off
   * for long-lived, high-throughput connections where one thread creation is
   * amortized over many requests (mux8 A/B: +9.3%).
   */
  public static boolean http2PlatformReader() {
    return DEFAULT.http2PlatformReader;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.bufferSize} value. */
  public static int bufferSize() {
    return DEFAULT.bufferSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxBufferedWebSocketBytes} value. */
  public static int maxBufferedWebSocketBytes() {
    return DEFAULT.maxBufferedWebSocketBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2OverSSL} value. */
  public static boolean http2OverSSL() {
    return DEFAULT.http2OverSSL;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2OverNonSSL} value. */
  public static boolean http2OverNonSSL() {
    return DEFAULT.http2OverNonSSL;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2MaxFrameSize} value. */
  public static int http2MaxFrameSize() {
    return DEFAULT.http2MaxFrameSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2InitialWindowSize} value. */
  public static int http2InitialWindowSize() {
    return DEFAULT.http2InitialWindowSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2ConnectionWindowSize} value. */
  public static int http2ConnectionWindowSize() {
    return DEFAULT.http2ConnectionWindowSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2MaxConcurrentStreams} value. */
  public static int http2MaxConcurrentStreams() {
    return DEFAULT.http2MaxConcurrentStreams;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2DisableFlushDelay} value. */
  public static boolean http2DisableFlushDelay() {
    return DEFAULT.http2DisableFlushDelay;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2AutoTuneMaxWindow} value. */
  public static int http2AutoTuneMaxWindow() {
    return DEFAULT.http2AutoTuneMaxWindow;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2MaxHeaderBlockSize} value. */
  public static int http2MaxHeaderBlockSize() {
    return DEFAULT.http2MaxHeaderBlockSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2HeaderTableSize} value. */
  public static int http2HeaderTableSize() {
    return DEFAULT.http2HeaderTableSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2MaxHeaderListSize} value. */
  public static int http2MaxHeaderListSize() {
    return DEFAULT.http2MaxHeaderListSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2PingIntervalMillis} value. */
  public static long http2PingIntervalMillis() {
    return DEFAULT.http2PingIntervalMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxReqLineSize} value. */
  public static int maxReqLineSize() {
    return DEFAULT.maxReqLineSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxWebSocketFrameSize} value. */
  public static int maxWebSocketFrameSize() {
    return DEFAULT.maxWebSocketFrameSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxWebSocketMessageSize} value. */
  public static int maxWebSocketMessageSize() {
    return DEFAULT.maxWebSocketMessageSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.sslHandshakeTimeout} value. */
  public static long sslHandshakeTimeoutMillis() {
    return DEFAULT.sslHandshakeTimeoutMillis;
  }

  /**
   * Returns the process-wide {@code com.beeico.httpserver.poolRequestHeaders}
   * value. Enabled by default in 5.0; handlers must not retain header views
   * past exchange close. Set the property to {@code false} to restore the
   * JDK-compatible no-reuse behaviour.
   */
  public static boolean poolRequestHeaders() {
    return DEFAULT.poolRequestHeaders;
  }

}
