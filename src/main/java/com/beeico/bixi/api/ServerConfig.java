package com.beeico.bixi.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Immutable server settings. {@link #defaults()} snapshots the process-wide system properties;
 * {@link #from(Properties)} builds an independent snapshot with overrides, so each server can be
 * tuned separately via {@code ServerBuilder.config(...)}. Nothing in this class exposes a key as a
 * {@code static}: a process-wide read answers "which setting?" with "whichever server started
 * first", so a handler asks the exchange it is serving. {@link #defaults()} stays for a caller that
 * genuinely has no server - a standalone parser run outside any server - and is never what a
 * running server reads.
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

  /** PREFIX. */
  private static final String PREFIX = ConfigKey.PREFIX;

  /** EQ_SEP. */
  private static final String EQ_SEP = " = ";

  /** the one spelling of "no ceiling", accepted by every {@link ConfigKey.Role#LIMIT} key */
  public static final int UNLIMITED = -1;

  /** ServerConfig. */
  private static final ServerConfig DEFAULT = new ServerConfig();

  /**
   * the first path segment of every registered key. A bare {@code connection.bufferSize} is the
   * shorthand {@link #from} documents, so a name wearing one of these segments belongs to this library
   * even when its leaf is misspelled - which is what lets {@link #checkNames} report the typo. Every
   * other name is somebody else's setting arriving in the same bag
   */
  private static final java.util.Set<String> NAMESPACES = ConfigKey.values().stream()
      .map(key -> key.path.substring(0, key.path.indexOf('.') + 1)).collect(java.util.stream.Collectors.toUnmodifiableSet());

  // connection

  /** connectionBufferSize. */
  private final int connectionBufferSize;

  /** connectionDrainSize. */
  private final long connectionDrainSize;

  /** connectionDrainTimeout. */
  private final long connectionDrainTimeout;

  /** connectionMaxCount. */
  private final int connectionMaxCount;

  /** connectionMaxIdleCount. */
  private final int connectionMaxIdleCount;

  /** connectionIdleDuration. */
  private final long connectionIdleDuration;

  /** connectionCleanerInterval. */
  private final long connectionCleanerInterval;

  /** connectionWriteTimeout. */
  private final long connectionWriteTimeout;

  /** connectionTcpNoDelayEnabled. */
  private final boolean connectionTcpNoDelayEnabled;

  /** connectionHeaderPoolingEnabled. */
  private final boolean connectionHeaderPoolingEnabled;

  // request

  /** requestTimeout. */
  private final long requestTimeout;

  /** requestMaxBodySize. */
  private final long requestMaxBodySize;

  /** requestMaxLineSize. */
  private final int requestMaxLineSize;

  /** requestMaxHeaderCount. */
  private final int requestMaxHeaderCount;

  /** requestMaxHeaderBlockSize. */
  private final int requestMaxHeaderBlockSize;

  // form

  /** formMaxSize. */
  private final long formMaxSize;

  /** formMaxParamCount. */
  private final int formMaxParamCount;

  /** formMaxMultipartFieldSize. */
  private final long formMaxMultipartFieldSize;

  /** formMaxPartHeaderLineSize. */
  private final int formMaxPartHeaderLineSize;

  /** formMaxPartHeaderCount. */
  private final int formMaxPartHeaderCount;

  /** formMaxTrackedFileCount. */
  private final int formMaxTrackedFileCount;

  // webSocket

  /** webSocketMaxFrameSize. */
  private final long webSocketMaxFrameSize;

  /** webSocketMaxMessageSize. */
  private final long webSocketMaxMessageSize;

  /** webSocketMaxBufferedSize. */
  private final long webSocketMaxBufferedSize;

  /** webSocketMaxPendingFrameCount. */
  private final int webSocketMaxPendingFrameCount;

  /** webSocketDrainTimeout. */
  private final long webSocketDrainTimeout;

  /** webSocketCloseHandshakeTimeout. */
  private final long webSocketCloseHandshakeTimeout;

  /** webSocketAllowedOrigins. */
  private final List<String> webSocketAllowedOrigins;

  /** webSocketOriginPolicy. */
  private final String webSocketOriginPolicy;

  // http2

  /** http2OverSslEnabled. */
  private final boolean http2OverSslEnabled;

  /** http2OverPlaintextEnabled. */
  private final boolean http2OverPlaintextEnabled;

  /** http2MaxFrameSize. */
  private final int http2MaxFrameSize;

  /** http2InitialWindowSize. */
  private final int http2InitialWindowSize;

  /** http2ConnectionWindowSize. */
  private final int http2ConnectionWindowSize;

  /** http2MaxConcurrentStreamCount. */
  private final int http2MaxConcurrentStreamCount;

  /** http2MaxHeaderBlockSize. */
  private final int http2MaxHeaderBlockSize;

  /** http2MaxHeaderListSize. */
  private final int http2MaxHeaderListSize;

  /** http2HeaderTableSize. */
  private final int http2HeaderTableSize;

  /** http2AutoTuneMaxWindowSize. */
  private final int http2AutoTuneMaxWindowSize;

  /** http2PingInterval. */
  private final long http2PingInterval;

  /** http2TcpNoDelayEnabled. */
  private final boolean http2TcpNoDelayEnabled;

  /** http2PlatformReaderEnabled. */
  private final boolean http2PlatformReaderEnabled;

  /** http2FlushDelayEnabled. */
  private final boolean http2FlushDelayEnabled;

  /** http2PreRenderedInlineEnabled. */
  private final boolean http2PreRenderedInlineEnabled;

  // idleReclaim

  /** idleReclaimEnabled. */
  private final boolean idleReclaimEnabled;

  /** idleReclaimQuietDuration. */
  private final long idleReclaimQuietDuration;

  /** idleReclaimGcEnabled. */
  private final boolean idleReclaimGcEnabled;

  /** idleReclaimGcPauseDuration. */
  private final long idleReclaimGcPauseDuration;

  /** idleReclaimMinReturnSize. */
  private final long idleReclaimMinReturnSize;

  // proxy

  /** proxyConnectTimeout. */
  private final long proxyConnectTimeout;

  /** proxyTcpNoDelayEnabled. */
  private final boolean proxyTcpNoDelayEnabled;

  /** proxyUpstreamResponseTimeout. */
  private final long proxyUpstreamResponseTimeout;

  /** proxyTunnelSilenceDuration. */
  private final long proxyTunnelSilenceDuration;

  /** proxyMaxIdlePerHostCount. */
  private final int proxyMaxIdlePerHostCount;

  /** proxyMaxIdleHostCount. */
  private final int proxyMaxIdleHostCount;

  /** proxyIdleRetentionDuration. */
  private final long proxyIdleRetentionDuration;

  /** proxyMaxHeaderBlockSize. */
  private final int proxyMaxHeaderBlockSize;

  // ssl

  /** sslHandshakeTimeout. */
  private final long sslHandshakeTimeout;

  // dispatch

  /** dispatchVirtualThreadEnabled. */
  private final boolean dispatchVirtualThreadEnabled;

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
    final Properties snapshot = new Properties();
    synchronized (System.getProperties()) {
      snapshot.putAll(System.getProperties());
    }
    return snapshot;
  }

  private ServerConfig() {
    this(systemProperties());
  }

  private ServerConfig(final Properties props) {
    final List<String> bad = new ArrayList<>();

    connectionBufferSize = (int) ConfigKey.CONNECTION_BUFFER_SIZE.read(props, bad);
    connectionDrainSize = ConfigKey.CONNECTION_DRAIN_SIZE.read(props, bad);
    connectionDrainTimeout = ConfigKey.CONNECTION_DRAIN_TIMEOUT.read(props, bad);
    connectionMaxCount = (int) ConfigKey.CONNECTION_MAX_COUNT.read(props, bad);
    connectionMaxIdleCount = (int) ConfigKey.CONNECTION_MAX_IDLE_COUNT.read(props, bad);
    connectionIdleDuration = ConfigKey.CONNECTION_IDLE_DURATION.read(props, bad);
    connectionCleanerInterval = ConfigKey.CONNECTION_CLEANER_INTERVAL.read(props, bad);
    connectionWriteTimeout = ConfigKey.CONNECTION_WRITE_TIMEOUT.read(props, bad);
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
    formMaxPartHeaderLineSize = (int) ConfigKey.FORM_MAX_PART_HEADER_LINE_SIZE.read(props, bad);
    formMaxPartHeaderCount = (int) ConfigKey.FORM_MAX_PART_HEADER_COUNT.read(props, bad);
    formMaxTrackedFileCount = (int) ConfigKey.FORM_MAX_TRACKED_FILE_COUNT.read(props, bad);

    webSocketMaxFrameSize = ConfigKey.WEBSOCKET_MAX_FRAME_SIZE.read(props, bad);
    webSocketMaxMessageSize = ConfigKey.WEBSOCKET_MAX_MESSAGE_SIZE.read(props, bad);
    webSocketMaxBufferedSize = ConfigKey.WEBSOCKET_MAX_BUFFERED_SIZE.read(props, bad);
    webSocketMaxPendingFrameCount = (int) ConfigKey.WEBSOCKET_MAX_PENDING_FRAME_COUNT.read(props, bad);
    webSocketDrainTimeout = ConfigKey.WEBSOCKET_DRAIN_TIMEOUT.read(props, bad);
    webSocketCloseHandshakeTimeout = ConfigKey.WEBSOCKET_CLOSE_HANDSHAKE_TIMEOUT.read(props, bad);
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
    http2AutoTuneMaxWindowSize = (int) ConfigKey.HTTP2_AUTO_TUNE_MAX_WINDOW_SIZE.read(props, bad);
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

    proxyConnectTimeout = ConfigKey.PROXY_CONNECT_TIMEOUT.read(props, bad);
    proxyTcpNoDelayEnabled = ConfigKey.PROXY_TCP_NO_DELAY_ENABLED.readBoolean(props, bad);
    proxyUpstreamResponseTimeout = ConfigKey.PROXY_UPSTREAM_RESPONSE_TIMEOUT.read(props, bad);
    proxyTunnelSilenceDuration = ConfigKey.PROXY_TUNNEL_SILENCE_DURATION.read(props, bad);
    proxyMaxIdlePerHostCount = (int) ConfigKey.PROXY_MAX_IDLE_PER_HOST_COUNT.read(props, bad);
    proxyMaxIdleHostCount = (int) ConfigKey.PROXY_MAX_IDLE_HOST_COUNT.read(props, bad);
    proxyIdleRetentionDuration = ConfigKey.PROXY_IDLE_RETENTION_DURATION.read(props, bad);
    proxyMaxHeaderBlockSize = (int) ConfigKey.PROXY_MAX_HEADER_BLOCK_SIZE.read(props, bad);

    sslHandshakeTimeout = ConfigKey.SSL_HANDSHAKE_TIMEOUT.read(props, bad);
    dispatchVirtualThreadEnabled = ConfigKey.DISPATCH_VIRTUAL_THREAD_ENABLED.readBoolean(props, bad);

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
  private void checkPairs(final Properties props, final List<String> bad) {
    if (usable(props, ConfigKey.CONNECTION_MAX_IDLE_COUNT) && !ConfigKey.CONNECTION_MAX_COUNT.refused(props)
        && connectionMaxCount != UNLIMITED && connectionMaxIdleCount > connectionMaxCount) {
      bad.add(
          ConfigKey.CONNECTION_MAX_IDLE_COUNT.block(String.valueOf(connectionMaxIdleCount), "pools more idle connections than "
              + ConfigKey.CONNECTION_MAX_COUNT.fullName() + EQ_SEP + connectionMaxCount + " allows to exist"));
    }
    if (usable(props, ConfigKey.HTTP2_AUTO_TUNE_MAX_WINDOW_SIZE) && !ConfigKey.HTTP2_INITIAL_WINDOW_SIZE.refused(props)
        && http2AutoTuneMaxWindowSize > 0 && http2AutoTuneMaxWindowSize < http2InitialWindowSize) {
      bad.add(ConfigKey.HTTP2_AUTO_TUNE_MAX_WINDOW_SIZE.block(ConfigKey.render(http2AutoTuneMaxWindowSize, ConfigKey.Kind.SIZE),
          "is a ceiling below the window " + ConfigKey.HTTP2_INITIAL_WINDOW_SIZE.fullName()
              + " already starts every stream at, so tuning can only ever shrink it"));
    }
    if (usable(props, ConfigKey.WEBSOCKET_MAX_MESSAGE_SIZE) && !ConfigKey.WEBSOCKET_MAX_FRAME_SIZE.refused(props)
        && webSocketMaxMessageSize < webSocketMaxFrameSize) {
      bad.add(ConfigKey.WEBSOCKET_MAX_MESSAGE_SIZE.block(ConfigKey.render(webSocketMaxMessageSize, ConfigKey.Kind.SIZE),
          "is below one frame (" + ConfigKey.WEBSOCKET_MAX_FRAME_SIZE.fullName() + EQ_SEP
              + ConfigKey.render(webSocketMaxFrameSize, ConfigKey.Kind.SIZE)
              + "), so a single frame can outrun the reassembled budget"));
    }
  }

  private static boolean written(final Properties props, final ConfigKey key) {
    return props.containsKey(key.fullName());
  }

  /**
   * a value the operator wrote that this key accepted. a refused one is skipped because the field
   * already fell back to its default, and a contradiction between two defaults is not something
   * anybody asked for
   */
  private static boolean usable(final Properties props, final ConfigKey key) {
    return written(props, key) && !key.refused(props);
  }

  /**
   * a value set behind a switch that turns it off. this is the quietest mistake in the
   * table: a gated key parses, validates, and is then never consulted, so the operator believes a
   * deadline or a list is in force when nothing of the sort is.
   */
  private void checkGates(final Properties props, final List<String> bad) {
    for (final ConfigKey key : ConfigKey.values()) {
      if (key.gatePath == null || !props.containsKey(key.fullName()) || key.refused(props)) {
        continue;
      }
      final ConfigKey offGate = findOffGate(key, props);
      if (offGate != null) {
        final String written = props.getProperty(key.fullName());
        bad.add(key.block(written, "has no effect while " + offGate.fullName() + EQ_SEP + offGate.resolved(props)
            + "; the switch is what turns this off"));
      }
    }
  }

  private static ConfigKey findOffGate(final ConfigKey key, final Properties props) {
    ConfigKey current = key;
    while (current.gatePath != null) {
      final ConfigKey gate = ConfigKey.lookup(PREFIX + "." + current.gatePath);
      if (gate == null || gate.refused(props)) {
        return null;
      }
      if (current.gatedOff(gate.resolved(props))) {
        return gate;
      }
      current = gate;
    }
    return null;
  }

  /**
   * names under the prefix that no key reads. an unread key that falls through to its default in
   * silence is how a deployment that renamed something keeps serving on settings nobody
   * configured - the same failure a typo produces, and it gets the same answer.
   */
  private void checkNames(final Properties props, final List<String> bad) {
    final List<ConfigKey> all = ConfigKey.values();
    for (final String name : props.stringPropertyNames()) {
      if (name.startsWith(PREFIX + ".") && ConfigKey.lookup(name) == null) {
        bad.add(ConfigKey.unknown(name, all));
      }
    }
  }

  /**
   * Returns the process-wide snapshot used when no per-server config is supplied.
   * @return the default snapshot
   */
  public static ServerConfig defaults() {
    return DEFAULT;
  }

  /**
   * Builds an independent snapshot from the current system properties with the supplied overrides.
   * Keys may be simple names ({@code connection.bufferSize}) or fully qualified
   * ({@code beeico.bixi.connection.bufferSize}). A name in neither form is not this library's to
   * interpret: a caller that hands over an application-wide property bag - the Spring kind, where
   * {@code server.port} sits beside the settings it does mean - gets the unrelated names left alone
   * rather than reported as unread.
   * @param overrides overrides applied on top of the current system properties, may be {@code null}
   * @return the immutable snapshot
   */
  public static ServerConfig from(final Properties overrides) {
    final Properties merged = systemProperties();
    if (overrides != null) {
      for (final String name : overrides.stringPropertyNames()) {
        final String qualified;
        if (name.startsWith(PREFIX + ".")) {
          qualified = name;
        } else {
          qualified = isOurs(name) ? PREFIX + "." + name : null;
        }
        if (qualified != null) {
          merged.setProperty(qualified, overrides.getProperty(name));
        }
      }
    }
    return new ServerConfig(merged);
  }

  /** whether a name written without the prefix is one this library's keyspace, by its leading segment */
  private static boolean isOurs(final String name) {
    for (final String namespace : NAMESPACES) {
      if (name.startsWith(namespace)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Fail fast on settings this class refused to honour. Parsing keeps the process-wide
   * {@link #defaults()} snapshot alive rather than throwing - an uncaught throw in that static
   * initializer became {@code ExceptionInInitializerError} and took the whole JVM down with it - so
   * the check runs where a server is actually built.
   * @throws IllegalStateException if any {@code beeico.bixi.*} property holds a value that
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

  /**
   * The keys this snapshot rejects, empty when the configuration is usable.
   * @return unmodifiable list of rejection messages
   */
  public List<String> violations() {
    return violations;
  }

  /**
   * the whole table: every key, what it accepts, its range, its default and what it is for. This is
   * what a startup error points at, and what a release notes or an operator checklist is written
   * from - it cannot fall out of date with the code because it is generated from the same table the
   * code reads.
   * @return the complete generated key table
   */
  public static String describe() {
    final StringBuilder text = new StringBuilder(8 * 1024);
    final List<ConfigKey> keys = ConfigKey.values();
    text.append(PREFIX).append(".* - ").append(keys.size()).append(" settings, each written as a unit-bearing value:")
        .append(System.lineSeparator())
        .append(
            "  16kb / 30s / 500ms are sizes and times; a Count is a bare integer; -1 means no ceiling where the range says so")
        .append(System.lineSeparator()).append(System.lineSeparator());
    for (final ConfigKey key : keys) {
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
   * the output directory, from {@code src/generator/java/ConfigurationMetadataGenerator.java} at the
   * {@code process-classes} phase, so it ships inside the jar. it is a build output rather than a
   * checked-in resource, which is the only reason the packaged table cannot disagree with this one.
   * @return the editor metadata JSON
   */
  public static String schema() {
    final StringBuilder text = new StringBuilder(8 * 1024);
    text.append("{\n  \"properties\": [\n");
    final List<ConfigKey> keys = ConfigKey.values();
    for (int i = 0; i < keys.size(); i++) {
      final ConfigKey key = keys.get(i);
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

  private static String jsonType(final ConfigKey.Kind kind) {
    return kind == ConfigKey.Kind.SWITCH ? "java.lang.Boolean" : "java.lang.String";
  }

  /**
   * an indexer resolves {@code type} as a class and reads anything else as a plain string, so the
   * unit a value has to carry is said where it is actually shown: in the hover text.
   */
  private static String jsonDescription(final ConfigKey key) {
    final StringBuilder text = new StringBuilder(key.description);
    if (!key.description.endsWith(".")) {
      text.append('.');
    }
    if (key.kind.quantity()) {
      text.append(" Written as ").append(key.kind.units()).append(", range ").append(key.rangeText()).append('.');
    }
    if (key.gatePath != null) {
      text.append(" Requires ").append(PREFIX).append('.').append(key.gatePath).append(EQ_SEP).append(key.gateOnValue())
          .append(", not ").append(key.gateOffValue).append('.');
    }
    if (key.note != null) {
      text.append(" Note: ").append(key.note);
      if (!key.note.endsWith(".")) {
        text.append('.');
      }
    }
    return text.toString();
  }

  private static String quoted(final List<String> values) {
    final StringBuilder text = new StringBuilder();
    for (int i = 0; i < values.size(); i++) {
      text.append('"').append(values.get(i)).append('"').append(i + 1 < values.size() ? ", " : "");
    }
    return text.toString();
  }

  private static String escape(final String text) {
    return text.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  // One view per server, which is what ServerBuilder.config(...) installs and what an exchange
  // hands to its handlers. There is deliberately no process-wide accessor: a static read makes a
  // per-server setting depend on which server started first, and every helper that once asked the
  // JVM had a server in reach and ignored it. Each accessor below returns a base unit, which is
  // what the key's kind promises.

  /**
   * Configured {@link ConfigKey#CONNECTION_BUFFER_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public int getConnectionBufferSize() { return connectionBufferSize; }

  /**
   * Configured {@link ConfigKey#CONNECTION_DRAIN_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public long getConnectionDrainSize() { return connectionDrainSize; }

  /**
   * Configured {@link ConfigKey#CONNECTION_MAX_COUNT} count.
   * @return the configured value
   */
  public int getConnectionMaxCount() { return connectionMaxCount; }

  /**
   * Configured {@link ConfigKey#CONNECTION_MAX_IDLE_COUNT} count.
   * @return the configured value
   */
  public int getConnectionMaxIdleCount() { return connectionMaxIdleCount; }

  /**
   * Configured {@link ConfigKey#CONNECTION_IDLE_DURATION} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getConnectionIdleDuration() { return connectionIdleDuration; }

  /**
   * Configured {@link ConfigKey#CONNECTION_CLEANER_INTERVAL} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getConnectionCleanerInterval() { return connectionCleanerInterval; }

  /**
   * Configured {@link ConfigKey#CONNECTION_WRITE_TIMEOUT} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getConnectionWriteTimeout() { return connectionWriteTimeout; }

  /**
   * Configured {@link ConfigKey#CONNECTION_DRAIN_TIMEOUT} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getConnectionDrainTimeout() { return connectionDrainTimeout; }

  /**
   * Whether {@link ConfigKey#CONNECTION_TCP_NO_DELAY_ENABLED} is enabled.
   * @return whether the setting is enabled
   */
  public boolean getConnectionTcpNoDelayEnabled() { return connectionTcpNoDelayEnabled; }

  /**
   * Whether {@link ConfigKey#CONNECTION_HEADER_POOLING_ENABLED} is enabled.
   * @return whether the setting is enabled
   */
  public boolean getConnectionHeaderPoolingEnabled() { return connectionHeaderPoolingEnabled; }

  /**
   * Configured {@link ConfigKey#REQUEST_TIMEOUT} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getRequestTimeout() { return requestTimeout; }

  /**
   * Configured {@link ConfigKey#REQUEST_MAX_BODY_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public long getRequestMaxBodySize() { return requestMaxBodySize; }

  /**
   * Configured {@link ConfigKey#REQUEST_MAX_LINE_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public int getRequestMaxLineSize() { return requestMaxLineSize; }

  /**
   * Configured {@link ConfigKey#REQUEST_MAX_HEADER_COUNT} count.
   * @return the configured value
   */
  public int getRequestMaxHeaderCount() { return requestMaxHeaderCount; }

  /**
   * Configured {@link ConfigKey#REQUEST_MAX_HEADER_BLOCK_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public int getRequestMaxHeaderBlockSize() { return requestMaxHeaderBlockSize; }

  /**
   * Configured {@link ConfigKey#FORM_MAX_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public long getFormMaxSize() { return formMaxSize; }

  /**
   * Configured {@link ConfigKey#FORM_MAX_PARAM_COUNT} count.
   * @return the configured value
   */
  public int getFormMaxParamCount() { return formMaxParamCount; }

  /**
   * Configured {@link ConfigKey#FORM_MAX_MULTIPART_FIELD_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public long getFormMaxMultipartFieldSize() { return formMaxMultipartFieldSize; }

  /**
   * Configured {@link ConfigKey#FORM_MAX_PART_HEADER_LINE_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public int getFormMaxPartHeaderLineSize() { return formMaxPartHeaderLineSize; }

  /**
   * Configured {@link ConfigKey#FORM_MAX_PART_HEADER_COUNT} count.
   * @return the configured value
   */
  public int getFormMaxPartHeaderCount() { return formMaxPartHeaderCount; }

  /**
   * Configured {@link ConfigKey#FORM_MAX_TRACKED_FILE_COUNT} count.
   * @return the configured value
   */
  public int getFormMaxTrackedFileCount() { return formMaxTrackedFileCount; }

  /**
   * Configured {@link ConfigKey#WEBSOCKET_MAX_FRAME_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public long getWebSocketMaxFrameSize() { return webSocketMaxFrameSize; }

  /**
   * Configured {@link ConfigKey#WEBSOCKET_MAX_MESSAGE_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public long getWebSocketMaxMessageSize() { return webSocketMaxMessageSize; }

  /**
   * Configured {@link ConfigKey#WEBSOCKET_MAX_BUFFERED_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public long getWebSocketMaxBufferedSize() { return webSocketMaxBufferedSize; }

  /**
   * Configured {@link ConfigKey#WEBSOCKET_MAX_PENDING_FRAME_COUNT} count.
   * @return the configured value
   */
  public int getWebSocketMaxPendingFrameCount() { return webSocketMaxPendingFrameCount; }

  /**
   * Configured {@link ConfigKey#WEBSOCKET_DRAIN_TIMEOUT} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getWebSocketDrainTimeout() { return webSocketDrainTimeout; }

  /**
   * Allowed AbstractWebSocket origins configured by {@link ConfigKey#WEBSOCKET_ALLOWED_ORIGINS}.
   * @return the configured allowed origins
   */
  public List<String> getWebSocketAllowedOrigins() { return webSocketAllowedOrigins; }

  /**
   * AbstractWebSocket origin policy configured by {@link ConfigKey#WEBSOCKET_ORIGIN_POLICY}.
   * @return the configured policy name
   */
  public String getWebSocketOriginPolicy() { return webSocketOriginPolicy; }

  /**
   * Configured {@link ConfigKey#WEBSOCKET_CLOSE_HANDSHAKE_TIMEOUT} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getWebSocketCloseHandshakeTimeout() { return webSocketCloseHandshakeTimeout; }

  /**
   * Whether {@link ConfigKey#HTTP2_OVER_SSL_ENABLED} is enabled.
   * @return whether the setting is enabled
   */
  public boolean getHttp2OverSslEnabled() { return http2OverSslEnabled; }

  /**
   * Whether {@link ConfigKey#HTTP2_OVER_PLAINTEXT_ENABLED} is enabled.
   * @return whether the setting is enabled
   */
  public boolean getHttp2OverPlaintextEnabled() { return http2OverPlaintextEnabled; }

  /**
   * Configured {@link ConfigKey#HTTP2_MAX_FRAME_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public int getHttp2MaxFrameSize() { return http2MaxFrameSize; }

  /**
   * Configured {@link ConfigKey#HTTP2_INITIAL_WINDOW_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public int getHttp2InitialWindowSize() { return http2InitialWindowSize; }

  /**
   * Configured {@link ConfigKey#HTTP2_CONNECTION_WINDOW_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public int getHttp2ConnectionWindowSize() { return http2ConnectionWindowSize; }

  /**
   * Configured {@link ConfigKey#HTTP2_MAX_CONCURRENT_STREAM_COUNT} count.
   * @return the configured value
   */
  public int getHttp2MaxConcurrentStreamCount() { return http2MaxConcurrentStreamCount; }

  /**
   * Configured {@link ConfigKey#HTTP2_MAX_HEADER_BLOCK_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public int getHttp2MaxHeaderBlockSize() { return http2MaxHeaderBlockSize; }

  /**
   * Configured {@link ConfigKey#HTTP2_MAX_HEADER_LIST_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public int getHttp2MaxHeaderListSize() { return http2MaxHeaderListSize; }

  /**
   * Configured {@link ConfigKey#HTTP2_HEADER_TABLE_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public int getHttp2HeaderTableSize() { return http2HeaderTableSize; }

  /**
   * Configured {@link ConfigKey#HTTP2_AUTO_TUNE_MAX_WINDOW_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public int getHttp2AutoTuneMaxWindowSize() { return http2AutoTuneMaxWindowSize; }

  /**
   * Configured {@link ConfigKey#HTTP2_PING_INTERVAL} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getHttp2PingInterval() { return http2PingInterval; }

  /**
   * Whether {@link ConfigKey#HTTP2_TCP_NO_DELAY_ENABLED} is enabled.
   * @return whether the setting is enabled
   */
  public boolean getHttp2TcpNoDelayEnabled() { return http2TcpNoDelayEnabled; }

  /**
   * Whether {@link ConfigKey#HTTP2_PLATFORM_READER_ENABLED} is enabled.
   * @return whether the setting is enabled
   */
  public boolean getHttp2PlatformReaderEnabled() { return http2PlatformReaderEnabled; }

  /**
   * Whether {@link ConfigKey#HTTP2_FLUSH_DELAY_ENABLED} is enabled.
   * @return whether the setting is enabled
   */
  public boolean getHttp2FlushDelayEnabled() { return http2FlushDelayEnabled; }

  /**
   * Whether {@link ConfigKey#HTTP2_PRE_RENDERED_INLINE_ENABLED} is enabled.
   * @return whether the setting is enabled
   */
  public boolean getHttp2PreRenderedInlineEnabled() { return http2PreRenderedInlineEnabled; }

  /**
   * Whether {@link ConfigKey#IDLE_RECLAIM_ENABLED} is enabled.
   * @return whether the setting is enabled
   */
  public boolean getIdleReclaimEnabled() { return idleReclaimEnabled; }

  /**
   * Configured {@link ConfigKey#IDLE_RECLAIM_QUIET_DURATION} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getIdleReclaimQuietDuration() { return idleReclaimQuietDuration; }

  /**
   * Whether {@link ConfigKey#IDLE_RECLAIM_GC_ENABLED} is enabled.
   * @return whether the setting is enabled
   */
  public boolean getIdleReclaimGcEnabled() { return idleReclaimGcEnabled; }

  /**
   * Configured {@link ConfigKey#IDLE_RECLAIM_GC_PAUSE_DURATION} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getIdleReclaimGcPauseDuration() { return idleReclaimGcPauseDuration; }

  /**
   * Configured {@link ConfigKey#IDLE_RECLAIM_MIN_RETURN_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public long getIdleReclaimMinReturnSize() { return idleReclaimMinReturnSize; }

  /**
   * Configured {@link ConfigKey#PROXY_CONNECT_TIMEOUT} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getProxyConnectTimeout() { return proxyConnectTimeout; }

  /**
   * Whether {@link ConfigKey#PROXY_TCP_NO_DELAY_ENABLED} is enabled.
   * @return whether the setting is enabled
   */
  public boolean getProxyTcpNoDelayEnabled() { return proxyTcpNoDelayEnabled; }

  /**
   * Configured {@link ConfigKey#PROXY_UPSTREAM_RESPONSE_TIMEOUT} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getProxyUpstreamResponseTimeout() { return proxyUpstreamResponseTimeout; }

  /**
   * Configured {@link ConfigKey#PROXY_TUNNEL_SILENCE_DURATION} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getProxyTunnelSilenceDuration() { return proxyTunnelSilenceDuration; }

  /**
   * Configured {@link ConfigKey#PROXY_MAX_IDLE_PER_HOST_COUNT} count.
   * @return the configured value
   */
  public int getProxyMaxIdlePerHostCount() { return proxyMaxIdlePerHostCount; }

  /**
   * Configured {@link ConfigKey#PROXY_MAX_IDLE_HOST_COUNT} count.
   * @return the configured value
   */
  public int getProxyMaxIdleHostCount() { return proxyMaxIdleHostCount; }

  /**
   * Configured {@link ConfigKey#PROXY_IDLE_RETENTION_DURATION} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getProxyIdleRetentionDuration() { return proxyIdleRetentionDuration; }

  /**
   * Configured {@link ConfigKey#PROXY_MAX_HEADER_BLOCK_SIZE} in bytes.
   * @return the configured value in bytes
   */
  public int getProxyMaxHeaderBlockSize() { return proxyMaxHeaderBlockSize; }

  /**
   * Configured {@link ConfigKey#SSL_HANDSHAKE_TIMEOUT} in milliseconds.
   * @return the configured value in milliseconds
   */
  public long getSslHandshakeTimeout() { return sslHandshakeTimeout; }

  /**
   * Whether {@link ConfigKey#DISPATCH_VIRTUAL_THREAD_ENABLED} is enabled.
   * @return whether the setting is enabled
   */
  public boolean getDispatchVirtualThreadEnabled() { return dispatchVirtualThreadEnabled; }

  /**
   * Whether a websocket handshake carrying {@code Origin: origin} may upgrade (RFC 6455 10.2).
   * <p>{@code ignore} - the default - accepts every handshake, which is what an unconfigured policy
   * means: a browser opens this socket from any page, so an endpoint that trusts cookies or session state is
   * reachable cross-site unless a policy is configured. {@code requireMatch} needs the Origin to be
   * present and named by the allow-list; {@code requireMatchOrMissing} treats an absent Origin as
   * the non-browser client it is. {@code *} in the list accepts any origin that is PRESENT, so
   * paired with {@code requireMatch} it requires an Origin header without restricting which one.
   * Comparison folds the whole token: an authoritative origin (RFC 6454) is case-insensitive in
   * scheme and host, and the rest of a well-formed origin is already lowercase.
   * @param origin the Origin header value, or {@code null} when absent
   * @return {@code true} when the handshake may upgrade
   */
  public boolean isWebSocketOriginAllowed(final String origin) {
    if (ConfigKey.ORIGIN_IGNORE.equals(webSocketOriginPolicy)) {
      return true;
    }
    if (origin == null || origin.isBlank()) {
      return ConfigKey.ORIGIN_REQUIRE_MATCH_OR_MISSING.equals(webSocketOriginPolicy);
    }
    return webSocketAllowedOrigins.contains("*") || webSocketAllowedOrigins.contains(origin.trim().toLowerCase(Locale.ROOT));
  }

}
