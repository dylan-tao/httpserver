package robaho.net.httpserver.api;

/**
 * Immutable per-server settings. The static facade keeps the historical
 * system-property defaults; hot paths read the instance held by each server
 * so no server has to share another server's frozen state.
 */
public final class ServerConfig {

  private static final ServerConfig DEFAULT = new ServerConfig();

  private static final int DEFAULT_IDLE_TIMER_SCHEDULE_MILLIS = 10000;

  private static final long DEFAULT_IDLE_INTERVAL_IN_SECS = 30;

  private static final int DEFAULT_MAX_CONNECTIONS = -1;

  private static final int DEFAULT_MAX_IDLE_CONNECTIONS = 200;

  private static final long DEFAULT_MAX_REQ_TIME = -1;

  private static final int DEFAULT_MAX_REQ_HEADERS = 200;

  private static final int DEFAULT_MAX_REQ_HEADER_SIZE = 380 * 1024;

  private static final long DEFAULT_MAX_REQUEST_BODY_SIZE = -1;

  private static final long DEFAULT_DRAIN_AMOUNT = 64 * 1024;

  private static final int DEFAULT_HTTP2_MAX_FRAME_SIZE = 16384;

  private static final int DEFAULT_HTTP2_INITIAL_WINDOW_SIZE = 65535;

  private static final int DEFAULT_HTTP2_CONNECTION_WINDOW_SIZE = 65535;

  private static final int DEFAULT_HTTP2_MAX_CONCURRENT_STREAMS = 100;

  private static final int DEFAULT_HTTP2_MAX_HEADER_BLOCK_SIZE = 128 * 1024;

  private static final long DEFAULT_HTTP2_PING_INTERVAL_MILLIS = 5000;

  private static final int DEFAULT_HTTP2_AUTO_TUNE_MAX_WINDOW = 512 * 1024;

  private static final int DEFAULT_MAX_REQ_LINE_SIZE = 64 * 1024;

  private static final int DEFAULT_MAX_WS_FRAME_SIZE = 4 * 1024 * 1024;

  private static final int DEFAULT_MAX_WS_MESSAGE_SIZE = 4 * 1024 * 1024;

  private static final long DEFAULT_SSL_HANDSHAKE_TIMEOUT_SECS = 30;

  private final long idleIntervalMillis;

  private final long idleTimerScheduleMillis;

  private final long drainAmount;

  private final int maxConnections;

  private final int maxIdleConnections;

  private final int maxReqHeaders;

  private final int maxReqHeaderSize;

  private final long maxRequestBodySize;

  private final long maxReqTime;

  private final boolean noDelay;

  private final boolean http2NoDelay;

  private final boolean virtualThreads;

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

  private final long http2PingIntervalMillis;

  private final int maxReqLineSize;

  private final int maxWebSocketFrameSize;

  private final int maxWebSocketMessageSize;

  private final long sslHandshakeTimeoutMillis;

  private static long positiveOrDefault(long value, long fallback) {
    return value > 0 ? value : fallback;
  }

  private static int positiveOrDefault(int value, int fallback) {
    return value > 0 ? value : fallback;
  }

  private ServerConfig() {
    final String pkg = "robaho.net.httpserver";
    idleIntervalMillis = positiveOrDefault(Long.getLong(pkg + ".idleInterval", DEFAULT_IDLE_INTERVAL_IN_SECS) * 1000,
        DEFAULT_IDLE_INTERVAL_IN_SECS * 1000);
    idleTimerScheduleMillis = positiveOrDefault(Long.getLong(pkg + ".clockTick", DEFAULT_IDLE_TIMER_SCHEDULE_MILLIS),
        DEFAULT_IDLE_TIMER_SCHEDULE_MILLIS);
    maxConnections = Integer.getInteger(pkg + ".maxConnections", DEFAULT_MAX_CONNECTIONS);
    maxIdleConnections = Integer.getInteger(pkg + ".maxIdleConnections", DEFAULT_MAX_IDLE_CONNECTIONS);
    drainAmount = Long.getLong(pkg + ".drainAmount", DEFAULT_DRAIN_AMOUNT);
    maxReqHeaders =
        positiveOrDefault(Integer.getInteger(pkg + ".maxReqHeaders", DEFAULT_MAX_REQ_HEADERS), DEFAULT_MAX_REQ_HEADERS);
    maxReqHeaderSize = Math.max(Integer.getInteger(pkg + ".maxReqHeaderSize", DEFAULT_MAX_REQ_HEADER_SIZE), 0);
    maxRequestBodySize = Long.getLong(pkg + ".maxRequestBodySize", DEFAULT_MAX_REQUEST_BODY_SIZE);
    maxReqTime = Long.getLong(pkg + ".maxReqTime", DEFAULT_MAX_REQ_TIME);
    noDelay = Boolean.parseBoolean(System.getProperty(pkg + ".nodelay", "true"));
    http2NoDelay = Boolean.parseBoolean(System.getProperty(pkg + ".http2Nodelay", "false"));
    virtualThreads = Boolean.parseBoolean(System.getProperty(pkg + ".virtualThreads", "true"));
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
    maxReqLineSize =
        positiveOrDefault(Integer.getInteger(pkg + ".maxReqLineSize", DEFAULT_MAX_REQ_LINE_SIZE), DEFAULT_MAX_REQ_LINE_SIZE);
    maxWebSocketFrameSize = positiveOrDefault(Integer.getInteger(pkg + ".maxWebSocketFrameSize", DEFAULT_MAX_WS_FRAME_SIZE),
        DEFAULT_MAX_WS_FRAME_SIZE);
    maxWebSocketMessageSize = positiveOrDefault(
        Integer.getInteger(pkg + ".maxWebSocketMessageSize", DEFAULT_MAX_WS_MESSAGE_SIZE), DEFAULT_MAX_WS_MESSAGE_SIZE);
    sslHandshakeTimeoutMillis =
        positiveOrDefault(Long.getLong(pkg + ".sslHandshakeTimeout", DEFAULT_SSL_HANDSHAKE_TIMEOUT_SECS) * 1000,
            DEFAULT_SSL_HANDSHAKE_TIMEOUT_SECS * 1000);
  }

  /** returns the shared property-derived settings */
  public static ServerConfig defaults() {
    return DEFAULT;
  }

  public long idleIntervalMillis() {
    return idleIntervalMillis;
  }

  public long idleTimerScheduleMillis() {
    return idleTimerScheduleMillis;
  }

  public long drainAmount() {
    return drainAmount;
  }

  public int maxConnections() {
    return maxConnections;
  }

  public int maxIdleConnections() {
    return maxIdleConnections;
  }

  public int maxReqHeaders() {
    return maxReqHeaders;
  }

  public int maxReqHeaderSize() {
    return maxReqHeaderSize;
  }

  public long maxRequestBodySize() {
    return maxRequestBodySize;
  }

  public long maxReqTime() {
    return maxReqTime;
  }

  public boolean noDelay() {
    return noDelay;
  }

  public boolean http2NoDelay() {
    return http2NoDelay;
  }

  public boolean virtualThreads() {
    return virtualThreads;
  }

  public int bufferSize() {
    return bufferSize;
  }

  public int maxBufferedWebSocketBytes() {
    return maxBufferedWebSocketBytes;
  }

  public boolean http2OverSSL() {
    return http2OverSSL;
  }

  public boolean http2OverNonSSL() {
    return http2OverNonSSL;
  }

  public int http2MaxFrameSize() {
    return http2MaxFrameSize;
  }

  public int http2InitialWindowSize() {
    return http2InitialWindowSize;
  }

  public int http2ConnectionWindowSize() {
    return http2ConnectionWindowSize;
  }

  public int http2MaxConcurrentStreams() {
    return http2MaxConcurrentStreams;
  }

  public boolean http2DisableFlushDelay() {
    return http2DisableFlushDelay;
  }

  public int http2AutoTuneMaxWindow() {
    return http2AutoTuneMaxWindow;
  }

  public int http2MaxHeaderBlockSize() {
    return http2MaxHeaderBlockSize;
  }

  public long http2PingIntervalMillis() {
    return http2PingIntervalMillis;
  }

  public int maxReqLineSize() {
    return maxReqLineSize;
  }

  public int maxWebSocketFrameSize() {
    return maxWebSocketFrameSize;
  }

  public int maxWebSocketMessageSize() {
    return maxWebSocketMessageSize;
  }

  public long sslHandshakeTimeoutMillis() {
    return sslHandshakeTimeoutMillis;
  }

  public static long getIdleIntervalMillis() { return DEFAULT.idleIntervalMillis(); }

  public static long getIdleTimerScheduleMillis() { return DEFAULT.idleTimerScheduleMillis(); }

  public static int getMaxConnections() { return DEFAULT.maxConnections(); }

  public static int getMaxIdleConnections() { return DEFAULT.maxIdleConnections(); }

  public static long getDrainAmount() { return DEFAULT.drainAmount(); }

  public static int getMaxReqHeaders() { return DEFAULT.maxReqHeaders(); }

  public static int getMaxReqHeaderSize() { return DEFAULT.maxReqHeaderSize(); }

  public static long getMaxRequestBodySize() { return DEFAULT.maxRequestBodySize(); }

  public static long getMaxReqTime() { return DEFAULT.maxReqTime(); }

  public static int getMaxWebSocketFrameSize() { return DEFAULT.maxWebSocketFrameSize(); }

  public static int getMaxWebSocketMessageSize() { return DEFAULT.maxWebSocketMessageSize(); }

}
