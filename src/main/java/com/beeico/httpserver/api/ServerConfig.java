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

  private static final int DEFAULT_CLEANER_INTERVAL_MILLIS = 10000;

  private static final long DEFAULT_IDLE_INTERVAL_SECONDS = 30;

  /**
   * how long this server must be entirely quiet - nothing in flight and no request
   * dispatched - before its one-shot deep-idle reclaim pass runs. 0 disables the pass
   */
  private static final long DEFAULT_IDLE_RECLAIM_QUIET_SECONDS = 300;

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

  private static final int DEFAULT_MAX_CONNECTION_COUNT = -1;

  private static final int DEFAULT_MAX_IDLE_CONNECTION_COUNT = 200;

  private static final long DEFAULT_MAX_REQ_TIME_SECONDS = -1;

  private static final int DEFAULT_MAX_REQ_HEADER_COUNT = 200;

  /**
   * default request header block budget: 8KB matches Tomcat/Jetty/Netty
   * and covers browser-sized blocks (15-20 fields plus a normal cookie)
   */
  private static final int DEFAULT_MAX_REQ_HEADER_BLOCK_BYTES = 8 * 1024;

  private static final long DEFAULT_MAX_REQUEST_BODY_BYTES = -1;

  private static final long DEFAULT_DRAIN_BYTES = 64 * 1024;

  private static final int DEFAULT_HTTP2_MAX_FRAME_BYTES = 16384;

  private static final int DEFAULT_HTTP2_INITIAL_WINDOW_BYTES = 65535;

  private static final int DEFAULT_HTTP2_CONNECTION_WINDOW_BYTES = 65535;

  private static final int DEFAULT_HTTP2_MAX_CONCURRENT_STREAM_COUNT = 100;

  private static final int DEFAULT_HTTP2_MAX_HEADER_BLOCK_BYTES = 128 * 1024;

  /** RFC 9113 SETTINGS_HEADER_TABLE_SIZE (HPACK decoder table at the peer) */
  private static final int DEFAULT_HTTP2_HEADER_TABLE_BYTES = 4096;

  /** RFC 9113 SETTINGS_MAX_HEADER_LIST_SIZE advertised to peers */
  private static final int DEFAULT_HTTP2_MAX_HEADER_LIST_BYTES = 64 * 1024;

  private static final long DEFAULT_HTTP2_PING_INTERVAL_MILLIS = 5000;

  private static final int DEFAULT_HTTP2_AUTO_TUNE_MAX_WINDOW_BYTES = 512 * 1024;

  private static final int DEFAULT_MAX_REQ_LINE_BYTES = 64 * 1024;

  private static final int DEFAULT_MAX_WEBSOCKET_FRAME_BYTES = 4 * 1024 * 1024;

  private static final int DEFAULT_MAX_WEBSOCKET_MESSAGE_BYTES = 4 * 1024 * 1024;

  private static final long DEFAULT_SSL_HANDSHAKE_TIMEOUT_SECONDS = 30;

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

  private final long cleanerIntervalMillis;

  private final long idleReclaimQuietMillis;

  private final long idleReclaimGcPauseMillis;

  private final long idleReclaimGcMinReturnMb;

  private final long drainBytes;

  private final int maxConnectionCount;

  private final int maxIdleConnectionCount;

  private final int maxReqHeaderCount;

  private final int maxReqHeaderBlockBytes;

  private final long maxRequestBodyBytes;

  private final long maxReqTimeMillis;

  private final boolean noDelay;

  private final boolean http2NoDelay;

  private final boolean virtualThreads;

  /** h2 connection reader runs on a platform thread instead of the server VT executor. */
  private final boolean http2PlatformReader;

  private final boolean http2DisablePreRenderedInline;

  private final int maxFormParamCount;

  private final int maxFormBytes;

  private final int maxMultipartFieldBytes;

  private final int bufferBytes;

  private final int maxBufferedWebSocketBytes;

  private final boolean http2OverSSL;

  private final boolean http2OverNonSSL;

  private final int http2MaxFrameBytes;

  private final int http2InitialWindowBytes;

  private final int http2ConnectionWindowBytes;

  private final int http2MaxConcurrentStreamCount;

  private final boolean http2DisableFlushDelay;

  private final int http2AutoTuneMaxWindowBytes;

  private final int http2MaxHeaderBlockBytes;

  private final int http2HeaderTableBytes;

  private final int http2MaxHeaderListBytes;

  private final long http2PingIntervalMillis;

  private final int maxReqLineBytes;

  private final int maxWebSocketFrameBytes;

  private final int maxWebSocketMessageBytes;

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
    idleIntervalMillis = positiveOrDefault(longProp(props, "idleIntervalSeconds", DEFAULT_IDLE_INTERVAL_SECONDS) * 1000,
        DEFAULT_IDLE_INTERVAL_SECONDS * 1000);
    cleanerIntervalMillis = positiveOrDefault(longProp(props, "cleanerIntervalMillis", DEFAULT_CLEANER_INTERVAL_MILLIS),
        DEFAULT_CLEANER_INTERVAL_MILLIS);
    maxConnectionCount = intProp(props, "maxConnectionCount", DEFAULT_MAX_CONNECTION_COUNT);
    idleReclaimQuietMillis = Math.max(longProp(props, "idleReclaimQuietSeconds", DEFAULT_IDLE_RECLAIM_QUIET_SECONDS) * 1000, 0);
    idleReclaimGcPauseMillis = Math.max(longProp(props, "idleReclaimGcPauseMillis", DEFAULT_IDLE_RECLAIM_GC_PAUSE_MILLIS), 0);
    idleReclaimGcMinReturnMb = Math.max(longProp(props, "idleReclaimGcMinReturnMb", DEFAULT_IDLE_RECLAIM_GC_MIN_RETURN_MB), 0);
    maxIdleConnectionCount = intProp(props, "maxIdleConnectionCount", DEFAULT_MAX_IDLE_CONNECTION_COUNT);
    drainBytes = Math.max(longProp(props, "drainBytes", DEFAULT_DRAIN_BYTES), 0);
    maxReqHeaderCount =
        positiveOrDefault(intProp(props, "maxReqHeaderCount", DEFAULT_MAX_REQ_HEADER_COUNT), DEFAULT_MAX_REQ_HEADER_COUNT);
    maxReqHeaderBlockBytes = Math.max(intProp(props, "maxReqHeaderBlockBytes", DEFAULT_MAX_REQ_HEADER_BLOCK_BYTES), 0);
    maxRequestBodyBytes = longProp(props, "maxRequestBodyBytes", DEFAULT_MAX_REQUEST_BODY_BYTES);
    long maxReqTimeSeconds = longProp(props, "maxReqTimeSeconds", DEFAULT_MAX_REQ_TIME_SECONDS);
    // only -1 is the "unlimited" sentinel; a 0 (or negative-but-non-sentinel)
    // value used to land on maxReqTimeMillis=0, which the cleaner compares
    // against -1 and therefore closed EVERY busy connection on every sweep
    maxReqTimeMillis = maxReqTimeSeconds <= 0 ? -1 : Math.min(maxReqTimeSeconds, Long.MAX_VALUE / 1000) * 1000;
    noDelay = boolProp(props, "noDelay", true);
    http2NoDelay = boolProp(props, "http2NoDelay", false);
    virtualThreads = boolProp(props, "virtualThreads", true);
    http2PlatformReader = boolProp(props, "http2PlatformReader");
    http2DisablePreRenderedInline = boolProp(props, "http2DisablePreRenderedInline");
    maxFormParamCount = Math.max(intProp(props, "maxFormParamCount", 1000), 0);
    maxFormBytes = Math.max(intProp(props, "maxFormBytes", 10 * 1024 * 1024), 0);
    maxMultipartFieldBytes = Math.max(intProp(props, "maxMultipartFieldBytes", 1024 * 1024), 0);
    bufferBytes = Math.max(intProp(props, "bufferBytes", 16384), 512);
    maxBufferedWebSocketBytes = intProp(props, "maxBufferedWebSocketBytes", 16 * 1024 * 1024);
    http2OverSSL = boolProp(props, "http2OverSSL");
    http2OverNonSSL = boolProp(props, "http2OverNonSSL");
    http2MaxFrameBytes =
        Math.min(Math.max(intProp(props, "http2MaxFrameBytes", DEFAULT_HTTP2_MAX_FRAME_BYTES), 16384), 16_777_215);
    http2InitialWindowBytes =
        Math.min(Math.max(intProp(props, "http2InitialWindowBytes", DEFAULT_HTTP2_INITIAL_WINDOW_BYTES), 0), Integer.MAX_VALUE);
    http2ConnectionWindowBytes =
        Math.max(intProp(props, "http2ConnectionWindowBytes", DEFAULT_HTTP2_CONNECTION_WINDOW_BYTES), 65535);
    http2MaxConcurrentStreamCount =
        Math.max(intProp(props, "http2MaxConcurrentStreamCount", DEFAULT_HTTP2_MAX_CONCURRENT_STREAM_COUNT), -1);
    http2DisableFlushDelay = boolProp(props, "http2DisableFlushDelay");
    http2AutoTuneMaxWindowBytes =
        Math.max(intProp(props, "http2AutoTuneMaxWindowBytes", DEFAULT_HTTP2_AUTO_TUNE_MAX_WINDOW_BYTES), 0);
    http2PingIntervalMillis = longProp(props, "http2PingIntervalMillis", DEFAULT_HTTP2_PING_INTERVAL_MILLIS);
    http2MaxHeaderBlockBytes = positiveOrDefault(
        intProp(props, "http2MaxHeaderBlockBytes", DEFAULT_HTTP2_MAX_HEADER_BLOCK_BYTES), DEFAULT_HTTP2_MAX_HEADER_BLOCK_BYTES);
    http2HeaderTableBytes = Math.max(intProp(props, "http2HeaderTableBytes", DEFAULT_HTTP2_HEADER_TABLE_BYTES), 0);
    http2MaxHeaderListBytes = Math.max(intProp(props, "http2MaxHeaderListBytes", DEFAULT_HTTP2_MAX_HEADER_LIST_BYTES), 0);
    maxReqLineBytes =
        positiveOrDefault(intProp(props, "maxReqLineBytes", DEFAULT_MAX_REQ_LINE_BYTES), DEFAULT_MAX_REQ_LINE_BYTES);
    maxWebSocketFrameBytes = positiveOrDefault(intProp(props, "maxWebSocketFrameBytes", DEFAULT_MAX_WEBSOCKET_FRAME_BYTES),
        DEFAULT_MAX_WEBSOCKET_FRAME_BYTES);
    maxWebSocketMessageBytes = positiveOrDefault(
        intProp(props, "maxWebSocketMessageBytes", DEFAULT_MAX_WEBSOCKET_MESSAGE_BYTES), DEFAULT_MAX_WEBSOCKET_MESSAGE_BYTES);
    sslHandshakeTimeoutMillis =
        positiveOrDefault(longProp(props, "sslHandshakeTimeoutSeconds", DEFAULT_SSL_HANDSHAKE_TIMEOUT_SECONDS) * 1000,
            DEFAULT_SSL_HANDSHAKE_TIMEOUT_SECONDS * 1000);
    poolRequestHeaders = boolProp(props, "poolRequestHeaders", DEFAULT_POOL_REQUEST_HEADERS);
    webSocketAllowedOrigins = parseOrigins(props.getProperty(PREFIX + ".webSocketAllowedOrigins"));
    webSocketAllowMissingOrigin = boolProp(props, "webSocketAllowMissingOrigin", true);
  }

  /** Returns the process-wide snapshot used when no per-server config is supplied. */
  public static ServerConfig defaults() {
    return DEFAULT;
  }

  /**
   * Builds an independent snapshot from the current system properties with
   * the supplied overrides. Keys may be simple names ({@code bufferBytes}) or
   * fully qualified ({@code com.beeico.httpserver.bufferBytes}).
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

  /** Returns the process-wide {@code com.beeico.httpserver.idleIntervalSeconds} value, in millis. */
  public static long idleIntervalMillis() {
    return DEFAULT.idleIntervalMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.cleanerIntervalMillis} value. */
  public static long cleanerIntervalMillis() {
    return DEFAULT.cleanerIntervalMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.idleReclaimQuietSeconds} value, in millis. */
  public static long idleReclaimQuietMillis() {
    return DEFAULT.idleReclaimQuietMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.idleReclaimGcPauseMillis} value, in millis. */
  public static long idleReclaimGcPauseMillis() {
    return DEFAULT.idleReclaimGcPauseMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.idleReclaimGcMinReturnMb} value, in megabytes. */
  public static long idleReclaimGcMinReturnMb() {
    return DEFAULT.idleReclaimGcMinReturnMb;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.drainBytes} value. */
  public static long drainBytes() {
    return DEFAULT.drainBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxConnectionCount} value. */
  public static int maxConnectionCount() {
    return DEFAULT.maxConnectionCount;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxIdleConnectionCount} value. */
  public static int maxIdleConnectionCount() {
    return DEFAULT.maxIdleConnectionCount;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxReqHeaderCount} value. */
  public static int maxReqHeaderCount() {
    return DEFAULT.maxReqHeaderCount;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxReqHeaderBlockBytes} value. */
  public static int maxReqHeaderBlockBytes() {
    return DEFAULT.maxReqHeaderBlockBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxRequestBodyBytes} value. */
  public static long maxRequestBodyBytes() {
    return DEFAULT.maxRequestBodyBytes;
  }

  /**
   * Returns the request processing timeout in milliseconds. The
   * {@code com.beeico.httpserver.maxReqTimeSeconds} property is expressed in seconds;
   * -1 means unlimited.
   */
  public static long maxReqTimeMillis() {
    return DEFAULT.maxReqTimeMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.noDelay} value. */
  public static boolean noDelay() {
    return DEFAULT.noDelay;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2NoDelay} value. */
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

  /** Returns the process-wide {@code com.beeico.httpserver.bufferBytes} value. */
  public static int bufferBytes() {
    return DEFAULT.bufferBytes;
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

  /** Returns the process-wide {@code com.beeico.httpserver.http2MaxFrameBytes} value. */
  public static int http2MaxFrameBytes() {
    return DEFAULT.http2MaxFrameBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2InitialWindowBytes} value. */
  public static int http2InitialWindowBytes() {
    return DEFAULT.http2InitialWindowBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2ConnectionWindowBytes} value. */
  public static int http2ConnectionWindowBytes() {
    return DEFAULT.http2ConnectionWindowBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2MaxConcurrentStreamCount} value. */
  public static int http2MaxConcurrentStreamCount() {
    return DEFAULT.http2MaxConcurrentStreamCount;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2DisableFlushDelay} value. */
  public static boolean http2DisableFlushDelay() {
    return DEFAULT.http2DisableFlushDelay;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2AutoTuneMaxWindowBytes} value. */
  public static int http2AutoTuneMaxWindowBytes() {
    return DEFAULT.http2AutoTuneMaxWindowBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2MaxHeaderBlockBytes} value. */
  public static int http2MaxHeaderBlockBytes() {
    return DEFAULT.http2MaxHeaderBlockBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2HeaderTableBytes} value. */
  public static int http2HeaderTableBytes() {
    return DEFAULT.http2HeaderTableBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2MaxHeaderListBytes} value. */
  public static int http2MaxHeaderListBytes() {
    return DEFAULT.http2MaxHeaderListBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2PingIntervalMillis} value. */
  public static long http2PingIntervalMillis() {
    return DEFAULT.http2PingIntervalMillis;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxReqLineBytes} value. */
  public static int maxReqLineBytes() {
    return DEFAULT.maxReqLineBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxWebSocketFrameBytes} value. */
  public static int maxWebSocketFrameBytes() {
    return DEFAULT.maxWebSocketFrameBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.maxWebSocketMessageBytes} value. */
  public static int maxWebSocketMessageBytes() {
    return DEFAULT.maxWebSocketMessageBytes;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.sslHandshakeTimeoutSeconds} value, in millis. */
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

  public long getCleanerIntervalMillis() { return cleanerIntervalMillis; }

  public long getIdleReclaimQuietMillis() { return idleReclaimQuietMillis; }

  public long getIdleReclaimGcPauseMillis() { return idleReclaimGcPauseMillis; }

  public long getIdleReclaimGcMinReturnMb() { return idleReclaimGcMinReturnMb; }

  public long getDrainBytes() { return drainBytes; }

  public int getMaxConnectionCount() { return maxConnectionCount; }

  public int getMaxIdleConnectionCount() { return maxIdleConnectionCount; }

  public int getMaxReqHeaderCount() { return maxReqHeaderCount; }

  public int getMaxReqHeaderBlockBytes() { return maxReqHeaderBlockBytes; }

  public long getMaxRequestBodyBytes() { return maxRequestBodyBytes; }

  public long getMaxReqTimeMillis() { return maxReqTimeMillis; }

  public boolean getNoDelay() { return noDelay; }

  public boolean getHttp2NoDelay() { return http2NoDelay; }

  public boolean getVirtualThreads() { return virtualThreads; }

  public boolean getHttp2PlatformReader() { return http2PlatformReader; }

  public int getBufferBytes() { return bufferBytes; }

  public boolean getHttp2DisablePreRenderedInline() { return http2DisablePreRenderedInline; }

  public int getMaxFormParamCount() { return maxFormParamCount; }

  public int getMaxFormBytes() { return maxFormBytes; }

  public int getMaxMultipartFieldBytes() { return maxMultipartFieldBytes; }

  public int getMaxBufferedWebSocketBytes() { return maxBufferedWebSocketBytes; }

  public boolean getHttp2OverSSL() { return http2OverSSL; }

  public boolean getHttp2OverNonSSL() { return http2OverNonSSL; }

  public int getHttp2MaxFrameBytes() { return http2MaxFrameBytes; }

  public int getHttp2InitialWindowBytes() { return http2InitialWindowBytes; }

  public int getHttp2ConnectionWindowBytes() { return http2ConnectionWindowBytes; }

  public int getHttp2MaxConcurrentStreamCount() { return http2MaxConcurrentStreamCount; }

  public boolean getHttp2DisableFlushDelay() { return http2DisableFlushDelay; }

  public int getHttp2AutoTuneMaxWindowBytes() { return http2AutoTuneMaxWindowBytes; }

  public int getHttp2MaxHeaderBlockBytes() { return http2MaxHeaderBlockBytes; }

  public int getHttp2HeaderTableBytes() { return http2HeaderTableBytes; }

  public int getHttp2MaxHeaderListBytes() { return http2MaxHeaderListBytes; }

  public long getHttp2PingIntervalMillis() { return http2PingIntervalMillis; }

  public int getMaxReqLineBytes() { return maxReqLineBytes; }

  public int getMaxWebSocketFrameBytes() { return maxWebSocketFrameBytes; }

  public int getMaxWebSocketMessageBytes() { return maxWebSocketMessageBytes; }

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
   * {@code webSocketAllowMissingOrigin=false} that requires an Origin header
   * without restricting which one. A handshake with no Origin header is a
   * non-browser client and follows {@code webSocketAllowMissingOrigin} (default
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
