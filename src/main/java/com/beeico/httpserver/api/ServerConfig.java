package com.beeico.httpserver.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Immutable server settings. {@link #defaults()} snapshots the process-wide system properties;
 * {@link #from(Properties)} builds an independent snapshot with overrides, so each server can be
 * tuned separately via {@code ServerBuilder.config(...)}. Helpers without a server context
 * (WebSocket, h2 frame codec, multipart parser) continue to read {@link #defaults()}.
 * <p>Every key this class reads is declared once, in {@link ConfigKey}: its dotted path, what kind
 * of value it takes, which sentinels it honours, its bounds, its default and what it is for. The
 * table is the only place a key is named, so the grammar, the guidance in a startup error,
 * {@link #describe()} and the IDE metadata below cannot drift apart from what is actually read.
 * <p>A key's suffix selects its kind - {@code Size} is bytes, {@code Count} is a bare integer,
 * {@code Timeout}, {@code Interval} and {@code Duration} are milliseconds, {@code Enabled} is a
 * boolean - and the kind decides how the <i>value</i> is written: a magnitude carries its unit
 * ({@code 16kb}, {@code 5s}), while a count carries none ({@code 200}). Accessors therefore return
 * a base unit and never need a unit in their own name.
 */
public final class ServerConfig {

  private static final String PREFIX = ConfigKey.PREFIX;

  /** the one spelling of "no ceiling", accepted by every {@link ConfigKey.Role#LIMIT} key */
  public static final int UNLIMITED = -1;

  private static final ServerConfig DEFAULT = new ServerConfig();

  // connection

  private final int connectionBufferSize;

  private final long connectionDrainSize;

  private final int connectionMaxCount;

  private final int connectionMaxIdleCount;

  private final long connectionIdleInterval;

  private final long connectionCleanerInterval;

  private final boolean connectionTcpNoDelayEnabled;

  private final boolean connectionHeaderPoolingEnabled;

  // request

  private final long requestTimeout;

  private final long requestMaxBodySize;

  private final int requestMaxLineSize;

  private final int requestMaxHeaderCount;

  private final int requestMaxHeaderBlockSize;

  // form

  private final long formMaxSize;

  private final int formMaxParamCount;

  private final long formMaxMultipartFieldSize;

  // webSocket

  private final long webSocketMaxFrameSize;

  private final long webSocketMaxMessageSize;

  private final long webSocketMaxBufferedSize;

  private final List<String> webSocketAllowedOrigins;

  private final String webSocketOriginPolicy;

  // http2

  private final boolean http2OverSslEnabled;

  private final boolean http2OverPlaintextEnabled;

  private final int http2MaxFrameSize;

  private final int http2InitialWindowSize;

  private final int http2ConnectionWindowSize;

  private final int http2MaxConcurrentStreamCount;

  private final int http2MaxHeaderBlockSize;

  private final int http2MaxHeaderListSize;

  private final int http2HeaderTableSize;

  private final boolean http2AutoTuneEnabled;

  private final int http2AutoTuneMaxWindowSize;

  private final boolean http2PingEnabled;

  private final long http2PingInterval;

  private final boolean http2TcpNoDelayEnabled;

  private final boolean http2PlatformReaderEnabled;

  private final boolean http2FlushDelayEnabled;

  private final boolean http2PreRenderedInlineEnabled;

  // idleReclaim

  private final boolean idleReclaimEnabled;

  private final long idleReclaimQuietDuration;

  private final boolean idleReclaimGcEnabled;

  private final long idleReclaimGcPauseDuration;

  private final long idleReclaimMinReturnSize;

  // ssl and threading

  private final long sslHandshakeTimeout;

  private final boolean virtualThreadEnabled;

  /**
   * everything this snapshot refuses to honour: a value the grammar rejects, a number outside the
   * range the key can be used with, a pair of keys that contradict each other, a child set while its
   * parent switch is off, or a name under the prefix that no key answers to.
   * <p>Collecting rather than throwing is deliberate: these reads happen inside the static
   * initializer for {@link #DEFAULT}, where an uncaught exception became
   * {@code ExceptionInInitializerError} and took the library down for the whole JVM.
   * {@link #validate()} is where a refusal becomes a startup failure, and it names every mistake at
   * once instead of one per restart.
   */
  private final List<String> violations;

  private static Properties systemProperties() {
    Properties snapshot = new Properties();
    synchronized (System.getProperties()) {
      snapshot.putAll(System.getProperties());
    }
    return snapshot;
  }

  private ServerConfig() {
    this(systemProperties());
  }

  private ServerConfig(Properties props) {
    List<String> bad = new ArrayList<>();

    connectionBufferSize = (int) ConfigKey.CONNECTION_BUFFER_SIZE.read(props, bad);
    connectionDrainSize = ConfigKey.CONNECTION_DRAIN_SIZE.read(props, bad);
    connectionMaxCount = (int) ConfigKey.CONNECTION_MAX_COUNT.read(props, bad);
    connectionMaxIdleCount = (int) ConfigKey.CONNECTION_MAX_IDLE_COUNT.read(props, bad);
    connectionIdleInterval = ConfigKey.CONNECTION_IDLE_INTERVAL.read(props, bad);
    connectionCleanerInterval = ConfigKey.CONNECTION_CLEANER_INTERVAL.read(props, bad);
    connectionTcpNoDelayEnabled = ConfigKey.CONNECTION_TCP_NO_DELAY_ENABLED.readBoolean(props, bad);
    connectionHeaderPoolingEnabled = ConfigKey.CONNECTION_HEADER_POOLING_ENABLED.readBoolean(props, bad);

    requestTimeout = ConfigKey.REQUEST_TIMEOUT.read(props, bad);
    requestMaxBodySize = ConfigKey.REQUEST_MAX_BODY_SIZE.read(props, bad);
    requestMaxLineSize = (int) ConfigKey.REQUEST_MAX_LINE_SIZE.read(props, bad);
    requestMaxHeaderCount = (int) ConfigKey.REQUEST_MAX_HEADER_COUNT.read(props, bad);
    requestMaxHeaderBlockSize = (int) ConfigKey.REQUEST_MAX_HEADER_BLOCK_SIZE.read(props, bad);

    formMaxSize = ConfigKey.FORM_MAX_SIZE.read(props, bad);
    formMaxParamCount = (int) ConfigKey.FORM_MAX_PARAM_COUNT.read(props, bad);
    formMaxMultipartFieldSize = ConfigKey.FORM_MAX_MULTIPART_FIELD_SIZE.read(props, bad);

    webSocketMaxFrameSize = ConfigKey.WEBSOCKET_MAX_FRAME_SIZE.read(props, bad);
    webSocketMaxMessageSize = ConfigKey.WEBSOCKET_MAX_MESSAGE_SIZE.read(props, bad);
    webSocketMaxBufferedSize = ConfigKey.WEBSOCKET_MAX_BUFFERED_SIZE.read(props, bad);
    webSocketOriginPolicy = ConfigKey.WEBSOCKET_ORIGIN_POLICY.readPolicy(props, bad);
    webSocketAllowedOrigins = ConfigKey.WEBSOCKET_ALLOWED_ORIGINS.readList(props, bad);

    http2OverSslEnabled = ConfigKey.HTTP2_OVER_SSL_ENABLED.readBoolean(props, bad);
    http2OverPlaintextEnabled = ConfigKey.HTTP2_OVER_PLAINTEXT_ENABLED.readBoolean(props, bad);
    http2MaxFrameSize = (int) ConfigKey.HTTP2_MAX_FRAME_SIZE.read(props, bad);
    http2InitialWindowSize = (int) ConfigKey.HTTP2_INITIAL_WINDOW_SIZE.read(props, bad);
    http2ConnectionWindowSize = (int) ConfigKey.HTTP2_CONNECTION_WINDOW_SIZE.read(props, bad);
    http2MaxConcurrentStreamCount = (int) ConfigKey.HTTP2_MAX_CONCURRENT_STREAM_COUNT.read(props, bad);
    http2MaxHeaderBlockSize = (int) ConfigKey.HTTP2_MAX_HEADER_BLOCK_SIZE.read(props, bad);
    http2MaxHeaderListSize = (int) ConfigKey.HTTP2_MAX_HEADER_LIST_SIZE.read(props, bad);
    http2HeaderTableSize = (int) ConfigKey.HTTP2_HEADER_TABLE_SIZE.read(props, bad);
    http2AutoTuneEnabled = ConfigKey.HTTP2_AUTO_TUNE_ENABLED.readBoolean(props, bad);
    http2AutoTuneMaxWindowSize = (int) ConfigKey.HTTP2_AUTO_TUNE_MAX_WINDOW_SIZE.read(props, bad);
    http2PingEnabled = ConfigKey.HTTP2_PING_ENABLED.readBoolean(props, bad);
    http2PingInterval = ConfigKey.HTTP2_PING_INTERVAL.read(props, bad);
    http2TcpNoDelayEnabled = ConfigKey.HTTP2_TCP_NO_DELAY_ENABLED.readBoolean(props, bad);
    http2PlatformReaderEnabled = ConfigKey.HTTP2_PLATFORM_READER_ENABLED.readBoolean(props, bad);
    http2FlushDelayEnabled = ConfigKey.HTTP2_FLUSH_DELAY_ENABLED.readBoolean(props, bad);
    http2PreRenderedInlineEnabled = ConfigKey.HTTP2_PRE_RENDERED_INLINE_ENABLED.readBoolean(props, bad);

    idleReclaimEnabled = ConfigKey.IDLE_RECLAIM_ENABLED.readBoolean(props, bad);
    idleReclaimQuietDuration = ConfigKey.IDLE_RECLAIM_QUIET_DURATION.read(props, bad);
    idleReclaimGcEnabled = ConfigKey.IDLE_RECLAIM_GC_ENABLED.readBoolean(props, bad);
    idleReclaimGcPauseDuration = ConfigKey.IDLE_RECLAIM_GC_PAUSE_DURATION.read(props, bad);
    idleReclaimMinReturnSize = ConfigKey.IDLE_RECLAIM_MIN_RETURN_SIZE.read(props, bad);

    sslHandshakeTimeout = ConfigKey.SSL_HANDSHAKE_TIMEOUT.read(props, bad);
    virtualThreadEnabled = ConfigKey.VIRTUAL_THREAD_ENABLED.readBoolean(props, bad);

    checkPairs(props, bad);
    checkGates(props, bad);
    checkNames(props, bad);
    violations = List.copyOf(bad);
  }

  /**
   * keys that contradict each other, which no per-key range can see. only a pair the operator
   * actually wrote is refused: an untouched default that happens to exceed a lowered ceiling was
   * never a request, and rejecting it would turn every small deployment into an argument about a
   * number nobody set. a deployment that means something unusual can say so by raising the other key.
   * <p>A refused value is skipped for the same reason a refused gate is: the field already fell back
   * to its default, so the pair would be judged on a number nobody wrote, and one typo would arrive
   * as two problems.
   */
  private void checkPairs(Properties props, List<String> bad) {
    if (usable(props, ConfigKey.CONNECTION_MAX_IDLE_COUNT) && !ConfigKey.CONNECTION_MAX_COUNT.refused(props)
        && connectionMaxCount != UNLIMITED && connectionMaxIdleCount > connectionMaxCount) {
      bad.add(
          ConfigKey.CONNECTION_MAX_IDLE_COUNT.block(String.valueOf(connectionMaxIdleCount), "pools more idle connections than "
              + ConfigKey.CONNECTION_MAX_COUNT.fullName() + " = " + connectionMaxCount + " allows to exist"));
    }
    if (usable(props, ConfigKey.HTTP2_AUTO_TUNE_MAX_WINDOW_SIZE) && !ConfigKey.HTTP2_INITIAL_WINDOW_SIZE.refused(props)
        && http2AutoTuneEnabled && http2AutoTuneMaxWindowSize < http2InitialWindowSize) {
      bad.add(ConfigKey.HTTP2_AUTO_TUNE_MAX_WINDOW_SIZE.block(ConfigKey.render(http2AutoTuneMaxWindowSize, ConfigKey.Kind.SIZE),
          "is a ceiling below the window " + ConfigKey.HTTP2_INITIAL_WINDOW_SIZE.fullName()
              + " already starts every stream at, so tuning can only ever shrink it"));
    }
    if (usable(props, ConfigKey.WEBSOCKET_MAX_MESSAGE_SIZE) && !ConfigKey.WEBSOCKET_MAX_FRAME_SIZE.refused(props)
        && webSocketMaxMessageSize < webSocketMaxFrameSize) {
      bad.add(ConfigKey.WEBSOCKET_MAX_MESSAGE_SIZE.block(ConfigKey.render(webSocketMaxMessageSize, ConfigKey.Kind.SIZE),
          "is below one frame (" + ConfigKey.WEBSOCKET_MAX_FRAME_SIZE.fullName() + " = "
              + ConfigKey.render(webSocketMaxFrameSize, ConfigKey.Kind.SIZE)
              + "), so a single frame can outrun the reassembled budget"));
    }
  }

  private static boolean written(Properties props, ConfigKey key) {
    return props.containsKey(key.fullName());
  }

  /**
   * a value the operator wrote that this key accepted. a refused one is skipped because the field
   * already fell back to its default, and a contradiction between two defaults is not something
   * anybody asked for
   */
  private static boolean usable(Properties props, ConfigKey key) {
    return written(props, key) && !key.refused(props);
  }

  /**
   * a value set behind a switch that turns it off. this used to be the quietest mistake in the
   * table: the key parsed, validated and was then never consulted, so the operator believed a
   * deadline or a list was in force when nothing of the sort was.
   */
  private void checkGates(Properties props, List<String> bad) {
    for (ConfigKey key : ConfigKey.values()) {
      if (key.gatePath == null || !props.containsKey(key.fullName())) {
        continue;
      }
      ConfigKey gate = ConfigKey.lookup(PREFIX + "." + key.gatePath);
      String written = props.getProperty(key.fullName());
      // the gate is consulted as the value it resolves to, not as the text: a spelling it refused
      // already has its own violation, and blaming this key for it would report one mistake twice.
      // the same holds for this key's own refusal: a value that was never accepted cannot also be
      // dead behind the switch, and the second block only teaches the operator to distrust the first
      if (key.refused(props) || gate.refused(props) || !key.gatedOff(gate.resolved(props))) {
        continue;
      }
      bad.add(key.block(written,
          "has no effect while " + gate.fullName() + " = " + gate.resolved(props) + "; the switch is what turns this off"));
    }
  }

  /**
   * names under the prefix that no key reads. an unread key used to fall through to its default in
   * silence, which is how a deployment that renamed something kept serving on settings nobody
   * configured - the same failure a typo produces, and it gets the same answer.
   */
  private void checkNames(Properties props, List<String> bad) {
    List<ConfigKey> all = ConfigKey.values();
    for (String name : props.stringPropertyNames()) {
      if (name.startsWith(PREFIX + ".") && ConfigKey.lookup(name) == null) {
        bad.add(ConfigKey.unknown(name, all));
      }
    }
  }

  /** Returns the process-wide snapshot used when no per-server config is supplied. */
  public static ServerConfig defaults() {
    return DEFAULT;
  }

  /**
   * Builds an independent snapshot from the current system properties with the supplied overrides.
   * Keys may be simple names ({@code connection.bufferSize}) or fully qualified
   * ({@code com.beeico.httpserver.connection.bufferSize}).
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

  /**
   * Fail fast on settings this class refused to honour. Parsing keeps the process-wide
   * {@link #defaults()} snapshot alive rather than throwing - an uncaught throw in that static
   * initializer became {@code ExceptionInInitializerError} and took the whole JVM down with it - so
   * the check runs where a server is actually built.
   * @throws IllegalStateException if any {@code com.beeico.httpserver.*} property holds a value that
   *           cannot be honoured, or names a key that does not exist
   */
  public void validate() {
    if (violations.isEmpty()) {
      return;
    }
    throw new IllegalStateException("invalid " + PREFIX + " configuration (" + violations.size()
        + (violations.size() == 1 ? " problem" : " problems") + "):" + System.lineSeparator() + System.lineSeparator()
        + String.join(System.lineSeparator() + System.lineSeparator(), violations) + System.lineSeparator()
        + "every key and its units: ServerConfig.describe()");
  }

  /** The keys this snapshot rejects, empty when the configuration is usable. */
  public List<String> violations() {
    return violations;
  }

  /**
   * the whole table: every key, what it accepts, its range, its default and what it is for. This is
   * what a startup error points at, and what a release notes or an operator checklist is written
   * from - it cannot fall out of date with the code because it is generated from the same table the
   * code reads.
   */
  public static String describe() {
    StringBuilder text = new StringBuilder(8 * 1024);
    List<ConfigKey> keys = ConfigKey.values();
    text.append(PREFIX + ".* - ").append(keys.size()).append(" settings, each written as a unit-bearing value:")
        .append(System.lineSeparator())
        .append(
            "  16kb / 30s / 500ms are sizes and times; a Count is a bare integer; -1 means no ceiling where the range says so")
        .append(System.lineSeparator()).append(System.lineSeparator());
    for (ConfigKey key : keys) {
      text.append(key.fullName()).append(System.lineSeparator()).append(key.usage()).append(System.lineSeparator())
          .append(System.lineSeparator());
    }
    return text.toString();
  }

  /**
   * the table as editor metadata, in the one shape IDEA and VS Code look for on a classpath without
   * being told about it: {@code META-INF/spring-configuration-metadata.json}. Nothing here depends
   * on Spring; the file is a convention path an indexer happens to read, and it is what makes a key
   * and its unit autocomplete in an application.properties file.
   * <p>
   * the build writes exactly this text to {@code META-INF/spring-configuration-metadata.json} under
   * the output directory, from {@code src/generator/java/ConfigurationMetadata.java} at the
   * {@code process-classes} phase, so it ships inside the jar. it is a build output rather than a
   * checked-in resource, which is the only reason the packaged table cannot disagree with this one.
   */
  public static String schema() {
    StringBuilder text = new StringBuilder(8 * 1024);
    text.append("{\n  \"properties\": [\n");
    List<ConfigKey> keys = ConfigKey.values();
    for (int i = 0; i < keys.size(); i++) {
      ConfigKey key = keys.get(i);
      text.append("    {\"name\": \"").append(key.fullName()).append("\", \"type\": \"").append(jsonType(key.kind))
          .append("\", \"defaultValue\": \"").append(key.defaultValue).append("\", \"description\": \"")
          .append(escape(jsonDescription(key))).append('\"');
      if (key.kind == ConfigKey.Kind.POLICY) {
        text.append(", \"enum\": [").append(quoted(key.allowedValues())).append(']');
      }
      text.append('}').append(i + 1 < keys.size() ? ",\n" : "\n");
    }
    return text.append("  ]\n}\n").toString();
  }

  private static String jsonType(ConfigKey.Kind kind) {
    return kind == ConfigKey.Kind.SWITCH ? "java.lang.Boolean" : "java.lang.String";
  }

  /**
   * an indexer resolves {@code type} as a class and reads anything else as a plain string, so the
   * unit a value has to carry is said where it is actually shown: in the hover text.
   */
  private static String jsonDescription(ConfigKey key) {
    return key.kind.quantity() ? key.description + " Written as " + key.kind.units() + ", range " + key.rangeText() + "."
        : key.description;
  }

  private static String quoted(List<String> values) {
    StringBuilder text = new StringBuilder();
    for (int i = 0; i < values.size(); i++) {
      text.append('"').append(values.get(i)).append('"').append(i + 1 < values.size() ? ", " : "");
    }
    return text.toString();
  }

  private static String escape(String text) {
    return text.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  // connection

  /** Returns the process-wide {@code com.beeico.httpserver.connection.bufferSize} value, in bytes. */
  public static int connectionBufferSize() {
    return DEFAULT.connectionBufferSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.connection.drainSize} value, in bytes. */
  public static long connectionDrainSize() {
    return DEFAULT.connectionDrainSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.connection.maxCount} value. */
  public static int connectionMaxCount() {
    return DEFAULT.connectionMaxCount;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.connection.maxIdleCount} value. */
  public static int connectionMaxIdleCount() {
    return DEFAULT.connectionMaxIdleCount;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.connection.idleInterval} value, in millis. */
  public static long connectionIdleInterval() {
    return DEFAULT.connectionIdleInterval;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.connection.cleanerInterval} value, in millis. */
  public static long connectionCleanerInterval() {
    return DEFAULT.connectionCleanerInterval;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.connection.tcpNoDelayEnabled} value. */
  public static boolean connectionTcpNoDelayEnabled() {
    return DEFAULT.connectionTcpNoDelayEnabled;
  }

  /**
   * Returns the process-wide {@code com.beeico.httpserver.connection.headerPoolingEnabled} value.
   * Enabled by default in 5.0; handlers must not retain header views past exchange close.
   */
  public static boolean connectionHeaderPoolingEnabled() {
    return DEFAULT.connectionHeaderPoolingEnabled;
  }

  // request

  /** Returns the process-wide {@code com.beeico.httpserver.request.timeout} value, in millis. */
  public static long requestTimeout() {
    return DEFAULT.requestTimeout;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.request.maxBodySize} value, in bytes. */
  public static long requestMaxBodySize() {
    return DEFAULT.requestMaxBodySize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.request.maxLineSize} value, in bytes. */
  public static int requestMaxLineSize() {
    return DEFAULT.requestMaxLineSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.request.maxHeaderCount} value. */
  public static int requestMaxHeaderCount() {
    return DEFAULT.requestMaxHeaderCount;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.request.maxHeaderBlockSize} value, in bytes. */
  public static int requestMaxHeaderBlockSize() {
    return DEFAULT.requestMaxHeaderBlockSize;
  }

  // form

  /** Returns the process-wide {@code com.beeico.httpserver.form.maxSize} value, in bytes. */
  public static long formMaxSize() {
    return DEFAULT.formMaxSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.form.maxParamCount} value. */
  public static int formMaxParamCount() {
    return DEFAULT.formMaxParamCount;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.form.maxMultipartFieldSize} value, in bytes. */
  public static long formMaxMultipartFieldSize() {
    return DEFAULT.formMaxMultipartFieldSize;
  }

  // webSocket

  /** Returns the process-wide {@code com.beeico.httpserver.webSocket.maxFrameSize} value, in bytes. */
  public static long webSocketMaxFrameSize() {
    return DEFAULT.webSocketMaxFrameSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.webSocket.maxMessageSize} value, in bytes. */
  public static long webSocketMaxMessageSize() {
    return DEFAULT.webSocketMaxMessageSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.webSocket.maxBufferedSize} value, in bytes. */
  public static long webSocketMaxBufferedSize() {
    return DEFAULT.webSocketMaxBufferedSize;
  }

  // http2

  /** Returns the process-wide {@code com.beeico.httpserver.http2.overSslEnabled} value. */
  public static boolean http2OverSslEnabled() {
    return DEFAULT.http2OverSslEnabled;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2.overPlaintextEnabled} value. */
  public static boolean http2OverPlaintextEnabled() {
    return DEFAULT.http2OverPlaintextEnabled;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2.maxFrameSize} value, in bytes. */
  public static int http2MaxFrameSize() {
    return DEFAULT.http2MaxFrameSize;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2.maxConcurrentStreamCount} value. */
  public static int http2MaxConcurrentStreamCount() {
    return DEFAULT.http2MaxConcurrentStreamCount;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2.autoTuneEnabled} value. */
  public static boolean http2AutoTuneEnabled() {
    return DEFAULT.http2AutoTuneEnabled;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2.pingEnabled} value. */
  public static boolean http2PingEnabled() {
    return DEFAULT.http2PingEnabled;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.http2.pingInterval} value, in millis. */
  public static long http2PingInterval() {
    return DEFAULT.http2PingInterval;
  }

  /**
   * Whether h2 connection readers use a dedicated platform thread executor (default off). JFR shows
   * ForkJoinPool.deactivate/park dominating when connection readers park on socket reads. A platform
   * thread per live h2 connection avoids that scheduler churn; request handlers stay on the ordinary
   * executor.
   * <p><b>Keep this off for short-lived connections</b> (browser-style request-per-connection
   * bursts): the executor is thread-per-task, so every fresh connection pays an OS-thread
   * create/destroy, while a virtual thread is ~1us to create and parks for free. A 12-round A/B with
   * one request per new connection measured <b>-28.6% rps</b> with this on. It only pays off for
   * long-lived, high-throughput connections where one thread creation is amortized over many requests
   * (mux8 A/B: +9.3%).
   */
  public static boolean http2PlatformReaderEnabled() {
    return DEFAULT.http2PlatformReaderEnabled;
  }

  // idleReclaim

  /** Returns the process-wide {@code com.beeico.httpserver.idleReclaim.enabled} value. */
  public static boolean idleReclaimEnabled() {
    return DEFAULT.idleReclaimEnabled;
  }

  /** Returns the process-wide {@code com.beeico.httpserver.idleReclaim.gcEnabled} value. */
  public static boolean idleReclaimGcEnabled() {
    return DEFAULT.idleReclaimGcEnabled;
  }

  // ssl and threading

  /** Returns the process-wide {@code com.beeico.httpserver.virtualThreadEnabled} value. */
  public static boolean virtualThreadEnabled() {
    return DEFAULT.virtualThreadEnabled;
  }

  // Per-instance view used by ServerBuilder.config(...). The static accessors above remain the
  // process-wide default for helpers that have no server context; each returns a base unit, which
  // is what the key's kind promises.

  public int getConnectionBufferSize() { return connectionBufferSize; }

  public long getConnectionDrainSize() { return connectionDrainSize; }

  public int getConnectionMaxCount() { return connectionMaxCount; }

  public int getConnectionMaxIdleCount() { return connectionMaxIdleCount; }

  public long getConnectionIdleInterval() { return connectionIdleInterval; }

  public long getConnectionCleanerInterval() { return connectionCleanerInterval; }

  public boolean getConnectionTcpNoDelayEnabled() { return connectionTcpNoDelayEnabled; }

  public boolean getConnectionHeaderPoolingEnabled() { return connectionHeaderPoolingEnabled; }

  public long getRequestTimeout() { return requestTimeout; }

  public long getRequestMaxBodySize() { return requestMaxBodySize; }

  public int getRequestMaxLineSize() { return requestMaxLineSize; }

  public int getRequestMaxHeaderCount() { return requestMaxHeaderCount; }

  public int getRequestMaxHeaderBlockSize() { return requestMaxHeaderBlockSize; }

  public long getFormMaxSize() { return formMaxSize; }

  public int getFormMaxParamCount() { return formMaxParamCount; }

  public long getFormMaxMultipartFieldSize() { return formMaxMultipartFieldSize; }

  public long getWebSocketMaxFrameSize() { return webSocketMaxFrameSize; }

  public long getWebSocketMaxMessageSize() { return webSocketMaxMessageSize; }

  public long getWebSocketMaxBufferedSize() { return webSocketMaxBufferedSize; }

  public List<String> getWebSocketAllowedOrigins() { return webSocketAllowedOrigins; }

  public String getWebSocketOriginPolicy() { return webSocketOriginPolicy; }

  public boolean getHttp2OverSslEnabled() { return http2OverSslEnabled; }

  public boolean getHttp2OverPlaintextEnabled() { return http2OverPlaintextEnabled; }

  public int getHttp2MaxFrameSize() { return http2MaxFrameSize; }

  public int getHttp2InitialWindowSize() { return http2InitialWindowSize; }

  public int getHttp2ConnectionWindowSize() { return http2ConnectionWindowSize; }

  public int getHttp2MaxConcurrentStreamCount() { return http2MaxConcurrentStreamCount; }

  public int getHttp2MaxHeaderBlockSize() { return http2MaxHeaderBlockSize; }

  public int getHttp2MaxHeaderListSize() { return http2MaxHeaderListSize; }

  public int getHttp2HeaderTableSize() { return http2HeaderTableSize; }

  public boolean getHttp2AutoTuneEnabled() { return http2AutoTuneEnabled; }

  public int getHttp2AutoTuneMaxWindowSize() { return http2AutoTuneMaxWindowSize; }

  public boolean getHttp2PingEnabled() { return http2PingEnabled; }

  public long getHttp2PingInterval() { return http2PingInterval; }

  public boolean getHttp2TcpNoDelayEnabled() { return http2TcpNoDelayEnabled; }

  public boolean getHttp2PlatformReaderEnabled() { return http2PlatformReaderEnabled; }

  public boolean getHttp2FlushDelayEnabled() { return http2FlushDelayEnabled; }

  public boolean getHttp2PreRenderedInlineEnabled() { return http2PreRenderedInlineEnabled; }

  public boolean getIdleReclaimEnabled() { return idleReclaimEnabled; }

  public long getIdleReclaimQuietDuration() { return idleReclaimQuietDuration; }

  public boolean getIdleReclaimGcEnabled() { return idleReclaimGcEnabled; }

  public long getIdleReclaimGcPauseDuration() { return idleReclaimGcPauseDuration; }

  public long getIdleReclaimMinReturnSize() { return idleReclaimMinReturnSize; }

  public long getSslHandshakeTimeout() { return sslHandshakeTimeout; }

  public boolean getVirtualThreadEnabled() { return virtualThreadEnabled; }

  /**
   * Whether a websocket handshake carrying {@code Origin: origin} may upgrade (RFC 6455 10.2).
   * <p>{@code ignore} - the default - accepts every handshake, which is the historical behaviour: a
   * browser opens this socket from any page, so an endpoint that trusts cookies or session state is
   * reachable cross-site unless a policy is configured. {@code requireMatch} needs the Origin to be
   * present and named by the allow-list; {@code requireMatchOrMissing} treats an absent Origin as
   * the non-browser client it is. {@code *} in the list accepts any origin that is PRESENT, so
   * paired with {@code requireMatch} it requires an Origin header without restricting which one.
   * Comparison folds the whole token: an authoritative origin (RFC 6454) is case-insensitive in
   * scheme and host, and the rest of a well-formed origin is already lowercase.
   */
  public boolean isWebSocketOriginAllowed(String origin) {
    if (ConfigKey.ORIGIN_IGNORE.equals(webSocketOriginPolicy)) {
      return true;
    }
    if (origin == null || origin.isBlank()) {
      return ConfigKey.ORIGIN_REQUIRE_MATCH_OR_MISSING.equals(webSocketOriginPolicy);
    }
    return webSocketAllowedOrigins.contains("*") || webSocketAllowedOrigins.contains(origin.trim().toLowerCase(Locale.ROOT));
  }

}
