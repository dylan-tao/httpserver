package com.beeico.httpserver.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Immutable server settings. {@link #defaults()} snapshots the process-wide
 * system properties; {@link #from(Properties)} builds an independent snapshot
 * with overrides, so each server can be tuned separately via {@code ServerBuilder.config(...)}.
 * Helpers without a server context (WebSocket, h2 frame codec, multipart parser)
 * continue to read {@link #defaults()}.
 */
public final class ServerConfig {

  private static final String PREFIX = "com.beeico.httpserver";

  private static final int DEFAULT_IDLE_TIMER_SCHEDULE_MILLIS = 10000;

  private static final long DEFAULT_IDLE_INTERVAL_IN_SECS = 30;

  /**
   * how long this server must be entirely quiet - nothing in flight and no request
   * dispatched - before its one-shot deep-idle reclaim pass runs. 0 disables the pass
   */
  private static final long DEFAULT_IDLE_RECLAIM_QUIET_SECS = 300;

  /**
   * wall-clock ceiling the deep-idle pass may pay for one heap-shrinking collection, in
   * millis. 0 - the default - means the library never asks the JVM to collect
   */
  private static final long DEFAULT_IDLE_RECLAIM_GC_PAUSE_MILLIS = 0;

  /**
   * committed-heap growth, in megabytes, that has to be at stake before the deep-idle pass
   * pays another collection. The figure is measured against what the last collection left
   * standing, not against free space: on a heap that has already been collected, only growth
   * is evidence that a pause has something to return. 0 asks on any collection at all and is
   * a way to make the step cheap to exercise on a small heap
   */
  private static final long DEFAULT_IDLE_RECLAIM_GC_MIN_RETURN_MB = 64;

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
   * both pools (no-reuse: header views are not recycled).
   */
  private static final boolean DEFAULT_POOL_REQUEST_HEADERS = true;

  private static final ServerConfig DEFAULT = new ServerConfig();

  private final long idleIntervalMillis;

  private final long idleTimerScheduleMillis;

  private final long idleReclaimQuietMillis;

  private final long idleReclaimGcPauseMillis;

  private final long idleReclaimGcMinReturnMb;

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

  private final boolean http2DisablePreRenderedInline;

  private final int maxFormParams;

  private final int maxFormBytes;

  private final int maxMultipartFieldBytes;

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

  /** folded Origin allow-list for websocket handshakes; empty disables the policy */
  private final List<String> webSocketAllowedOrigins;

  private final boolean webSocketAllowMissingOrigin;

  private static long positiveOrDefault(long value, long fallback) {
    return value > 0 ? value : fallback;
  }

  private static int positiveOrDefault(int value, int fallback) {
    return value > 0 ? value : fallback;
  }

  private static Properties systemProperties() {
    Properties snapshot = new Properties();
    synchronized (System.getProperties()) {
      snapshot.putAll(System.getProperties());
    }
    return snapshot;
  }

  /**
   * parse with a fallback. a malformed -D value must not be fatal: these
   * reads happen inside the static DEFAULT initializer, so an uncaught
   * NumberFormatException turned into ExceptionInInitializerError and
   * bricked every use of the library for the whole JVM
   */
  private static long longProp(Properties props, String key, long fallback) {
    return parseLong(props.getProperty(PREFIX + "." + key), fallback, key);
  }

  static long parseLong(String value, long fallback, String key) {
    if (value == null) {
      return fallback;
    }
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException e) {
      System.getLogger(ServerConfig.class.getName()).log(System.Logger.Level.WARNING,
          "ignoring invalid " + PREFIX + "." + key + "=\"" + value + "\"");
      return fallback;
    }
  }

  private static int intProp(Properties props, String key, int fallback) {
    long value = parseLong(props.getProperty(PREFIX + "." + key), fallback, key);
    // clamp rather than truncate: an out-of-range int property is a typo, and
    // (int) of 7_000_000_000 silently produced a negative limit
    return (int) Math.min(Math.max(value, Integer.MIN_VALUE), Integer.MAX_VALUE);
  }

  private static boolean boolProp(Properties props, String key) {
    return boolProp(props, key, false);
  }

  private static boolean boolProp(Properties props, String key, boolean fallback) {
    String value = props.getProperty(PREFIX + "." + key);
    return value == null ? fallback : Boolean.parseBoolean(value);
  }

  /**
   * the Origin allow-list arrives as a comma separated property. entries are
   * folded because an authoritative origin (RFC 6454) compares scheme and host
   * case insensitively
   */
  private static List<String> parseOrigins(String value) {
    if (value == null || value.isBlank()) {
      return List.of();
    }
    List<String> origins = new ArrayList<>();
    for (String token : value.split(",")) {
      String origin = token.trim().toLowerCase(Locale.ROOT);
      if (!origin.isEmpty() && !origins.contains(origin)) {
        origins.add(origin);
      }
    }
    return List.copyOf(origins);
  }

  private ServerConfig() {
    this(systemProperties());
  }

  private ServerConfig(Properties props) {
    idleIntervalMillis = positiveOrDefault(longProp(props, "idleInterval", DEFAULT_IDLE_INTERVAL_IN_SECS) * 1000,
        DEFAULT_IDLE_INTERVAL_IN_SECS * 1000);
    idleTimerScheduleMillis =
        positiveOrDefault(longProp(props, "clockTick", DEFAULT_IDLE_TIMER_SCHEDULE_MILLIS), DEFAULT_IDLE_TIMER_SCHEDULE_MILLIS);
    maxConnections = intProp(props, "maxConnections", DEFAULT_MAX_CONNECTIONS);
    idleReclaimQuietMillis = Math.max(longProp(props, "idleReclaimQuiet", DEFAULT_IDLE_RECLAIM_QUIET_SECS) * 1000, 0);
    idleReclaimGcPauseMillis = Math.max(longProp(props, "idleReclaimGcPause", DEFAULT_IDLE_RECLAIM_GC_PAUSE_MILLIS), 0);
    idleReclaimGcMinReturnMb = Math.max(longProp(props, "idleReclaimGcMinReturnMb", DEFAULT_IDLE_RECLAIM_GC_MIN_RETURN_MB), 0);
    maxIdleConnections = intProp(props, "maxIdleConnections", DEFAULT_MAX_IDLE_CONNECTIONS);
    drainAmount = Math.max(longProp(props, "drainAmount", DEFAULT_DRAIN_AMOUNT), 0);
    maxReqHeaders = positiveOrDefault(intProp(props, "maxReqHeaders", DEFAULT_MAX_REQ_HEADERS), DEFAULT_MAX_REQ_HEADERS);
    maxReqHeaderSize = Math.max(intProp(props, "maxReqHeaderSize", DEFAULT_MAX_REQ_HEADER_SIZE), 0);
    maxRequestBodySize = longProp(props, "maxRequestBodySize", DEFAULT_MAX_REQUEST_BODY_SIZE);
    long maxReqTimeSecs = longProp(props, "maxReqTime", DEFAULT_MAX_REQ_TIME_SECS);
    // only -1 is the "unlimited" sentinel; a 0 (or negative-but-non-sentinel)
    // value used to land on maxReqTimeMillis=0, which the cleaner compares
    // against -1 and therefore closed EVERY busy connection on every sweep
    maxReqTimeMillis = maxReqTimeSecs <= 0 ? -1 : Math.min(maxReqTimeSecs, Long.MAX_VALUE / 1000) * 1000;
    noDelay = boolProp(props, "nodelay", true);
    http2NoDelay = boolProp(props, "http2Nodelay", false);
    virtualThreads = boolProp(props, "virtualThreads", true);
    http2PlatformReader = boolProp(props, "http2PlatformReader");
    http2DisablePreRenderedInline = boolProp(props, "http2DisablePreRenderedInline");
    maxFormParams = Math.max(intProp(props, "max_form_params", 1000), 0);
    maxFormBytes = Math.max(intProp(props, "max_form_bytes", 10 * 1024 * 1024), 0);
    maxMultipartFieldBytes = Math.max(intProp(props, "max_multipart_field_bytes", 1024 * 1024), 0);
    bufferSize = Math.max(intProp(props, "bufferSize", 16384), 512);
    maxBufferedWebSocketBytes = intProp(props, "maxBufferedWebSocketBytes", 16 * 1024 * 1024);
    http2OverSSL = boolProp(props, "http2OverSSL");
    http2OverNonSSL = boolProp(props, "http2OverNonSSL");
    http2MaxFrameSize =
        Math.min(Math.max(intProp(props, "http2MaxFrameSize", DEFAULT_HTTP2_MAX_FRAME_SIZE), 16384), 16_777_215);
    http2InitialWindowSize =
        Math.min(Math.max(intProp(props, "http2InitialWindowSize", DEFAULT_HTTP2_INITIAL_WINDOW_SIZE), 0), Integer.MAX_VALUE);
    http2ConnectionWindowSize =
        Math.max(intProp(props, "http2ConnectionWindowSize", DEFAULT_HTTP2_CONNECTION_WINDOW_SIZE), 65535);
    http2MaxConcurrentStreams = Math.max(intProp(props, "http2MaxConcurrentStreams", DEFAULT_HTTP2_MAX_CONCURRENT_STREAMS), -1);
    http2DisableFlushDelay = boolProp(props, "http2DisableFlushDelay");
    http2AutoTuneMaxWindow = Math.max(intProp(props, "http2AutoTuneMaxWindow", DEFAULT_HTTP2_AUTO_TUNE_MAX_WINDOW), 0);
    http2PingIntervalMillis = longProp(props, "http2PingIntervalMillis", DEFAULT_HTTP2_PING_INTERVAL_MILLIS);
    http2MaxHeaderBlockSize = positiveOrDefault(intProp(props, "http2MaxHeaderBlockSize", DEFAULT_HTTP2_MAX_HEADER_BLOCK_SIZE),
        DEFAULT_HTTP2_MAX_HEADER_BLOCK_SIZE);
    http2HeaderTableSize = Math.max(intProp(props, "http2HeaderTableSize", DEFAULT_HTTP2_HEADER_TABLE_SIZE), 0);
    http2MaxHeaderListSize = Math.max(intProp(props, "http2MaxHeaderListSize", DEFAULT_HTTP2_MAX_HEADER_LIST_SIZE), 0);
    maxReqLineSize = positiveOrDefault(intProp(props, "maxReqLineSize", DEFAULT_MAX_REQ_LINE_SIZE), DEFAULT_MAX_REQ_LINE_SIZE);
    maxWebSocketFrameSize =
        positiveOrDefault(intProp(props, "maxWebSocketFrameSize", DEFAULT_MAX_WS_FRAME_SIZE), DEFAULT_MAX_WS_FRAME_SIZE);
    maxWebSocketMessageSize =
        positiveOrDefault(intProp(props, "maxWebSocketMessageSize", DEFAULT_MAX_WS_MESSAGE_SIZE), DEFAULT_MAX_WS_MESSAGE_SIZE);
    sslHandshakeTimeoutMillis =
        positiveOrDefault(longProp(props, "sslHandshakeTimeout", DEFAULT_SSL_HANDSHAKE_TIMEOUT_SECS) * 1000,
            DEFAULT_SSL_HANDSHAKE_TIMEOUT_SECS * 1000);
    poolRequestHeaders = boolProp(props, "poolRequestHeaders", DEFAULT_POOL_REQUEST_HEADERS);
    webSocketAllowedOrigins = parseOrigins(props.getProperty(PREFIX + ".websocketAllowedOrigins"));
    webSocketAllowMissingOrigin = boolProp(props, "websocketAllowMissingOrigin", true);
  }

  /** Returns the process-wide snapshot used when no per-server config is supplied. */
  public static ServerConfig defaults() {
    return DEFAULT;
  }

  /**
   * Builds an independent snapshot from the current system properties with
   * the supplied overrides. Keys may be simple names ({@code bufferSize}) or
   * fully qualified ({@code com.beeico.httpserver.bufferSize}).
   */
  public static ServerConfig from(Properties overrides) {
    Properties merged = systemProperties();
    if (overrides != null) {
      for (String name : overrides.stringPropertyNames()) {
        merged.setProperty(name.startsWith(PREFIX + ".") ? name : PREFIX + "." + name, overrides.getProperty(name));
      }
    }
    return new ServerConfig(merged);
  }

  /** Returns the process-wide {@code com.beeico.httpserver.idleInterval} value. */
  public static long idleIntervalMillis() {
    return DEFAULT.idleIntervalMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.clockTick} value. */
  public static long idleTimerScheduleMillis() {
    return DEFAULT.idleTimerScheduleMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.idleReclaimQuiet} value, in millis. */
  public static long idleReclaimQuietMillis() {
    return DEFAULT.idleReclaimQuietMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.idleReclaimGcPause} value, in millis. */
  public static long idleReclaimGcPauseMillis() {
    return DEFAULT.idleReclaimGcPauseMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.idleReclaimGcMinReturnMb} value, in megabytes. */
  public static long idleReclaimGcMinReturnMb() {
    return DEFAULT.idleReclaimGcMinReturnMb;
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
   * past exchange close. Set the property to {@code false} to keep header
   * views uncached.
   */
  public static boolean poolRequestHeaders() {
    return DEFAULT.poolRequestHeaders;
  }

  // Per-instance view used by ServerBuilder.config(...). The static getters
  // above remain the process-wide default and are kept for compatibility.
  public long getIdleIntervalMillis() { return idleIntervalMillis; }

  public long getIdleTimerScheduleMillis() { return idleTimerScheduleMillis; }

  public long getIdleReclaimQuietMillis() { return idleReclaimQuietMillis; }

  public long getIdleReclaimGcPauseMillis() { return idleReclaimGcPauseMillis; }

  public long getIdleReclaimGcMinReturnMb() { return idleReclaimGcMinReturnMb; }

  public long getDrainAmount() { return drainAmount; }

  public int getMaxConnections() { return maxConnections; }

  public int getMaxIdleConnections() { return maxIdleConnections; }

  public int getMaxReqHeaders() { return maxReqHeaders; }

  public int getMaxReqHeaderSize() { return maxReqHeaderSize; }

  public long getMaxRequestBodySize() { return maxRequestBodySize; }

  public long getMaxReqTimeMillis() { return maxReqTimeMillis; }

  public boolean getNoDelay() { return noDelay; }

  public boolean getHttp2NoDelay() { return http2NoDelay; }

  public boolean getVirtualThreads() { return virtualThreads; }

  public boolean getHttp2PlatformReader() { return http2PlatformReader; }

  public int getBufferSize() { return bufferSize; }

  public boolean getHttp2DisablePreRenderedInline() { return http2DisablePreRenderedInline; }

  public int getMaxFormParams() { return maxFormParams; }

  public int getMaxFormBytes() { return maxFormBytes; }

  public int getMaxMultipartFieldBytes() { return maxMultipartFieldBytes; }

  public int getMaxBufferedWebSocketBytes() { return maxBufferedWebSocketBytes; }

  public boolean getHttp2OverSSL() { return http2OverSSL; }

  public boolean getHttp2OverNonSSL() { return http2OverNonSSL; }

  public int getHttp2MaxFrameSize() { return http2MaxFrameSize; }

  public int getHttp2InitialWindowSize() { return http2InitialWindowSize; }

  public int getHttp2ConnectionWindowSize() { return http2ConnectionWindowSize; }

  public int getHttp2MaxConcurrentStreams() { return http2MaxConcurrentStreams; }

  public boolean getHttp2DisableFlushDelay() { return http2DisableFlushDelay; }

  public int getHttp2AutoTuneMaxWindow() { return http2AutoTuneMaxWindow; }

  public int getHttp2MaxHeaderBlockSize() { return http2MaxHeaderBlockSize; }

  public int getHttp2HeaderTableSize() { return http2HeaderTableSize; }

  public int getHttp2MaxHeaderListSize() { return http2MaxHeaderListSize; }

  public long getHttp2PingIntervalMillis() { return http2PingIntervalMillis; }

  public int getMaxReqLineSize() { return maxReqLineSize; }

  public int getMaxWebSocketFrameSize() { return maxWebSocketFrameSize; }

  public int getMaxWebSocketMessageSize() { return maxWebSocketMessageSize; }

  public long getSslHandshakeTimeoutMillis() { return sslHandshakeTimeoutMillis; }

  public boolean getPoolRequestHeaders() { return poolRequestHeaders; }

  public List<String> getWebSocketAllowedOrigins() { return webSocketAllowedOrigins; }

  public boolean getWebSocketAllowMissingOrigin() { return webSocketAllowMissingOrigin; }

  /**
   * Whether a websocket handshake carrying {@code Origin: origin} may upgrade
   * (RFC 6455 10.2). An empty allow-list - the default - accepts every
   * handshake, which is the historical behaviour: a browser opens this socket
   * from any page, so an endpoint that trusts cookies or session state is
   * reachable cross-site unless a list is configured.
   * <p>{@code *} accepts any origin that is PRESENT; combined with
   * {@code websocketAllowMissingOrigin=false} that requires an Origin header
   * without restricting which one. A handshake with no Origin header is a
   * non-browser client and follows {@code websocketAllowMissingOrigin} (default
   * true). Comparison folds the whole token: an authoritative origin (RFC 6454)
   * is case-insensitive in scheme and host, and the rest of a well-formed origin
   * is already lowercase.
   */
  public boolean isWebSocketOriginAllowed(String origin) {
    if (webSocketAllowedOrigins.isEmpty()) {
      return true;
    }
    if (origin == null || origin.isBlank()) {
      return webSocketAllowMissingOrigin;
    }
    if (webSocketAllowedOrigins.contains("*")) {
      return true;
    }
    return webSocketAllowedOrigins.contains(origin.trim().toLowerCase(Locale.ROOT));
  }

}
