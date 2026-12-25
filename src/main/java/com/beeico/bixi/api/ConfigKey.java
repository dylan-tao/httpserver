package com.beeico.bixi.api;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The whole description of every {@code beeico.bixi.*} setting: its path, what kind of
 * quantity it holds, the range it can be honoured in, its default, and the sentence a mistaken
 * setting is answered with.
 * <p>A key is {@code <domain>.<leaf>} and the leaf ends in the suffix its {@link Kind} requires.
 * The suffix is not decoration - it <em>is</em> the validator: a {@link Kind#SIZE} key cannot be
 * handed a bare number, a {@link Kind#COUNT} key cannot be handed a unit, and no kind accepts a value
 * outside its declared range. What a number may <em>mean</em> at its boundaries is a second, separate
 * promise carried by the key's {@link Role}: {@code -1} is a ceiling only where that role is
 * {@link Role#LIMIT}, so an {@link Kind#INTERVAL} key reads as "never repeat" only there. The grammar,
 * the sentinel policy and the range together follow from the declared kind and role, so
 * {@link ServerConfig#validate()}, {@link ServerConfig#describe()}, the generated editor
 * metadata and the README table are four renderings of one table rather than four copies of one
 * decision.
 */
public final class ConfigKey {

  /** TIME_UNITS_TEXT. */
  private static final String TIME_UNITS_TEXT = "ms | s | m | h | d";

  /** DEFAULT_FALSE. */
  private static final String DEFAULT_FALSE = "false";

  /** DEFAULT_TRUE. */
  private static final String DEFAULT_TRUE = "true";

  /** MIN_TIMEOUT. */
  private static final String MIN_TIMEOUT = "1ms";

  /** MAX_SIZE_1MB. */
  private static final String MAX_SIZE_1MB = "1mb";

  /** VALUE_NONE. */
  private static final String VALUE_NONE = "none";

  /** DEFAULT_30S. */
  private static final String DEFAULT_30S = "30s";

  /** IDLE_RECLAIM_ENABLED_KEY. */
  private static final String IDLE_RECLAIM_ENABLED_KEY = "idleReclaim.enabled";

  /** IDLE_RECLAIM_GC_ENABLED_KEY. */
  private static final String IDLE_RECLAIM_GC_ENABLED_KEY = "idleReclaim.gcEnabled";

  /**
   * every key sits under this prefix, and every message prints the prefix. It is the package root
   * without the reverse-DNS head: {@code com.beeico.bixi} becomes {@code beeico.bixi.}, so the name
   * an operator types is the name a developer imports with {@code com.} dropped. The brand segments
   * carry the uniqueness that keeps a JVM-wide property table unambiguous, and the domain segment
   * carries ownership of each key - the product word lives in the artifact name instead of in all
   * 59 keys
   */
  public static final String PREFIX = "beeico.bixi";

  /** the only spelling of "no ceiling", legal only where the role says so */
  static final long UNLIMITED = -1;

  /**
   * a unit is something a value says about itself; a key that repeats it can disagree with the value
   * it never reads, so a name carrying one is refused at declaration
   */
  private static final Pattern UNIT_IN_A_NAME = Pattern.compile("(?i)(millis|second|minute|hour|day|byte|kb|mb|gb)");

  /** compile. */
  private static final Pattern UNIT_NAME_SUFFIX = Pattern.compile("(?i)(ms|secs?|mins?)$");

  /** upgrade every handshake, which is what a socket that carries no authority wants */
  public static final String ORIGIN_IGNORE = "ignore";

  /** the handshake must carry an Origin the allow-list names */
  public static final String ORIGIN_REQUIRE_MATCH = "requireMatch";

  /** the allow-list decides for a present Origin, and an absent one is a non-browser client */
  public static final String ORIGIN_REQUIRE_MATCH_OR_MISSING = "requireMatchOrMissing";

  /** the closed set for {@code webSocket.originPolicy} */
  public static final List<String> ORIGIN_POLICIES =
      List.of(ORIGIN_IGNORE, ORIGIN_REQUIRE_MATCH, ORIGIN_REQUIRE_MATCH_OR_MISSING);

  /** SETTINGS_MAX_FRAME_SIZE floor, 2^14, RFC 9113 6.5.2 */
  private static final String RFC_FRAME_MIN = "16384b";

  /** SETTINGS_MAX_FRAME_SIZE ceiling, the 24 bit frame length field minus one */
  private static final String RFC_FRAME_MAX = "16777215b";

  /** the flow control window both peers start with, 2^16 - 1, RFC 9113 6.9.1 */
  private static final String RFC_WINDOW_INITIAL = "65535b";

  /** the int ceiling, for keys whose value ends up in an int field or on the wire as one */
  private static final String MAX_INT = "2147483647";

  /** the same ceiling for a millis valued key, which is what a socket timeout is handed as */
  private static final String MAX_MILLIS = "2147483647ms";

  /** String. */
  private static final Map<String, ConfigKey> BY_PATH = new LinkedHashMap<>();

  /** TABLE. */
  private static final List<ConfigKey> TABLE = new ArrayList<>();

  // connection: sockets, the cleaner, and what one connection may cost

  /** the buffer one connection moves bytes through; allocated as new byte[], so its floor is an allocation floor */
  public static final ConfigKey CONNECTION_BUFFER_SIZE =
      entry("connection.bufferSize", Role.AMOUNT, Kind.SIZE).range("512b", MAX_INT + "b").value("16kb")
          .doc("buffer allocated per connection for reading and writing: the h1 I/O buffers, the pooled h2 "
              + "arrays, leftover-body draining, multipart pre-read, and every proxy transfer copy")
          .build();

  /** leftover request body bytes a connection may discard and still be reused */
  public static final ConfigKey CONNECTION_DRAIN_SIZE =
      entry("connection.drainSize", Role.ZERO_OK, Kind.SIZE).range("0b", null).value("64kb")
          .doc("byte budget for unread request body a keep-alive connection may discard instead of closing: a budget, not a "
              + "buffer, so it takes no size relationship from connection.bufferSize, which only sets the chunk granularity")
          .build();

  /** the connection ceiling for the server holding this config */
  public static final ConfigKey CONNECTION_MAX_COUNT = entry("connection.maxCount", Role.LIMIT, Kind.COUNT).range("1", MAX_INT)
      .value("-1").doc("most connections one server serves at once; each server counts its own").build();

  /** pooled idle keep-alive connections */
  public static final ConfigKey CONNECTION_MAX_IDLE_COUNT = entry("connection.maxIdleCount", Role.LIMIT, Kind.COUNT)
      .range("1", MAX_INT).value("100").doc("most idle keep-alive connections held open for reuse").build();

  /** how long a connection must carry no traffic to count as idle */
  public static final ConfigKey CONNECTION_IDLE_DURATION = entry("connection.idleDuration", Role.AMOUNT, Kind.DURATION)
      .value("60s").doc("traffic-free time after which a connection is considered idle").build();

  /** connection.drainSize is a setting, so the wait that goes with it cannot be a constant */
  public static final ConfigKey CONNECTION_DRAIN_TIMEOUT =
      entry("connection.drainTimeout", Role.AMOUNT, Kind.TIMEOUT).range(MIN_TIMEOUT, MAX_MILLIS).value("5s")
          .note("the wait for bytes a client still owes; the drain on a connection already closing is a fixed "
              + "250ms and is not this key, because there the peer promised to send nothing further")
          .doc("how long draining a leftover request body waits for straggling bytes before giving up on keep-alive").build();

  /** how often the sweep runs, which is also the resolution of every deadline it enforces */
  public static final ConfigKey CONNECTION_CLEANER_INTERVAL = entry("connection.cleanerInterval", Role.AMOUNT, Kind.INTERVAL)
      .range(MIN_TIMEOUT, null).value("10s").doc("how often idle, expired and oversized connections are swept").build();

  /**
   * per-write bound: a single socket write call (about one connection.bufferSize
   * or response slice) taking longer than this means the peer stopped reading
   * and the connection is closed to unblock the writer. silent by default:
   * request.timeout already bounds an ordinary exchange, and this covers tunnels
   * and responses that outlive it
   */
  public static final ConfigKey CONNECTION_WRITE_TIMEOUT =
      entry("connection.writeTimeout", Role.LIMIT, Kind.TIMEOUT).range(MIN_TIMEOUT, MAX_MILLIS).value("-1")
          .doc("how long one socket write call may take before the cleaner closes the connection (the whole "
              + "write call, not byte-level silence); -1 disables the bound")
          .build();

  /** socket option, spelled positively */
  public static final ConfigKey CONNECTION_TCP_NO_DELAY_ENABLED = entry("connection.tcpNoDelayEnabled", Role.NONE, Kind.SWITCH)
      .value(DEFAULT_TRUE).doc("TCP_NODELAY on accepted sockets: what an h1 connection keeps, and the starting value an h2 "
          + "connection is re-set from once the protocol is known")
      .build();

  /** the 5.0 behaviour change: header tables are recycled unless this is off */
  public static final ConfigKey CONNECTION_HEADER_POOLING_ENABLED =
      entry("connection.headerPoolingEnabled", Role.NONE, Kind.SWITCH).value(DEFAULT_TRUE)
          .doc("recycle request AND response header tables when an exchange closes; handlers must not retain them past close")
          .build();

  // request: what one request may look like

  /** how long one exchange may take */
  public static final ConfigKey REQUEST_TIMEOUT = entry("request.timeout", Role.LIMIT, Kind.TIMEOUT).value("60s")
      .doc("time one exchange may occupy its connection and worker").build();

  /** declared body ceiling */
  public static final ConfigKey REQUEST_MAX_BODY_SIZE = entry("request.maxBodySize", Role.LIMIT, Kind.SIZE).value(MAX_SIZE_1MB)
      .doc("largest request body accepted; a declared oversize body gets 413").build();

  /**
   * request line ceiling. an amount, not a ceiling: the parser sizes a line buffer as
   * {@code 2 * limit + 2}, so the value is consumed as a working budget rather than tested for
   * "unlimited", and the bound keeps that arithmetic inside an int
   */
  public static final ConfigKey REQUEST_MAX_LINE_SIZE = entry("request.maxLineSize", Role.AMOUNT, Kind.SIZE)
      .range("64b", MAX_SIZE_1MB).value("8kb").doc("per-line byte cap: the longest request line (over it answers 414) and the "
          + "longest single header line, name or value (over it answers 431)")
      .build();

  /** header field count ceiling, consumed as a direct comparison */
  public static final ConfigKey REQUEST_MAX_HEADER_COUNT = entry("request.maxHeaderCount", Role.AMOUNT, Kind.COUNT)
      .range("1", MAX_INT).value("200").doc("most header fields in one request; beyond it the request gets 400").build();

  /** header block byte budget, consumed as a direct comparison */
  public static final ConfigKey REQUEST_MAX_HEADER_BLOCK_SIZE =
      entry("request.maxHeaderBlockSize", Role.AMOUNT, Kind.SIZE).range("128b", MAX_INT + "b").value("8kb")
          .doc("total bytes of one request header block, in line with Tomcat, Jetty and Netty").build();

  // form: parser budgets

  /** form body */
  public static final ConfigKey FORM_MAX_SIZE = entry("form.maxSize", Role.LIMIT, Kind.SIZE).value(MAX_SIZE_1MB)
      .doc("largest urlencoded or multipart request body the parsers will read").build();

  /** form field count */
  public static final ConfigKey FORM_MAX_PARAM_COUNT = entry("form.maxParamCount", Role.LIMIT, Kind.COUNT).range("1", MAX_INT)
      .value("1000").doc("most parameters an urlencoded form may carry or parts a multipart one may include").build();

  /** one multipart field */
  public static final ConfigKey FORM_MAX_MULTIPART_FIELD_SIZE = entry("form.maxMultipartFieldSize", Role.LIMIT, Kind.SIZE)
      .value(MAX_SIZE_1MB).doc("largest non-file field value inside one multipart request").build();

  /** part header lines are assembled one line at a time, so a long line is the flood */
  public static final ConfigKey FORM_MAX_PART_HEADER_LINE_SIZE =
      entry("form.maxPartHeaderLineSize", Role.AMOUNT, Kind.SIZE).range("128b", MAX_SIZE_1MB).value("64kb")
          .doc("largest single header line inside one multipart part, read before any part body is parsed").build();

  /** a part's headers are one line each, so the count is the other half of the length cap */
  public static final ConfigKey FORM_MAX_PART_HEADER_COUNT =
      entry("form.maxPartHeaderCount", Role.AMOUNT, Kind.COUNT).range("1", MAX_INT).value("100")
          .note("AMOUNT, not a ceiling: millions of short lines per part OOM the parser the way one long line "
              + "does, so -1 would lift the guard the key exists to install")
          .doc("most header lines one multipart part may carry").build();

  /** every uploaded file is a temp file this parser must delete */
  public static final ConfigKey FORM_MAX_TRACKED_FILE_COUNT =
      entry("form.maxTrackedFileCount", Role.AMOUNT, Kind.COUNT).range("1", MAX_INT).value("10000")
          .note("bounds the shared exit-cleanup registry, not one upload: past it a file is simply left "
              + "untracked and survives on disk, which is what the parse's own abort cleanup already deletes "
              + "regardless. form.maxParamCount decides how many parts a request may carry")
          .doc("most uploaded files the parser remembers for best-effort deletion at JVM exit").build();

  // webSocket: framing limits and the Origin policy

  /** one frame's payload */
  public static final ConfigKey WEBSOCKET_MAX_FRAME_SIZE = entry("webSocket.maxFrameSize", Role.AMOUNT, Kind.SIZE)
      .range("1b", null).value("4mb").doc("largest single websocket frame payload accepted").build();

  /** one reassembled message */
  public static final ConfigKey WEBSOCKET_MAX_MESSAGE_SIZE = entry("webSocket.maxMessageSize", Role.AMOUNT, Kind.SIZE)
      .range("1b", null).value("4mb").doc("largest fragmented websocket message accepted").build();

  /** what a buffering websocket may hold */
  public static final ConfigKey WEBSOCKET_MAX_BUFFERED_SIZE =
      entry("webSocket.maxBufferedSize", Role.LIMIT, Kind.SIZE).value("16mb")
          .doc("bytes AbstractBufferedWebSocket queues per socket; a send past the cap is rejected with TRY_AGAIN_LATER (1013) "
              + "while the session stays open")
          .build();

  /** the queue depth behind that byte bound */
  public static final ConfigKey WEBSOCKET_MAX_PENDING_FRAME_COUNT =
      entry("webSocket.maxPendingFrameCount", Role.AMOUNT, Kind.COUNT).range("1", MAX_INT).value("1024")
          .note("a frame-count bound alongside webSocket.maxBufferedSize: the byte cap alone still let a "
              + "stalled consumer hold one retained frame object per queue slot")
          .doc("most frames AbstractBufferedWebSocket queues for one socket before a send waits for room").build();

  /** close() waits this long for the drain task to flush what is queued */
  public static final ConfigKey WEBSOCKET_DRAIN_TIMEOUT =
      entry("webSocket.drainTimeout", Role.AMOUNT, Kind.TIMEOUT).range(MIN_TIMEOUT, MAX_MILLIS).value("6s")
          .note("the bound has to cover a backpressured socket under load, not an isolated flush: a full queue "
              + "through a contended connection runs past 2s once GC and CPU contention join in")
          .doc("how long closing an AbstractBufferedWebSocket waits for its drain task before cancelling it").build();

  /** RFC 6455 8.1 leaves the close-handshake timeout to the endpoint, so it belongs to the server */
  public static final ConfigKey WEBSOCKET_CLOSE_HANDSHAKE_TIMEOUT =
      entry("webSocket.closeHandshakeTimeout", Role.AMOUNT, Kind.TIMEOUT).range(MIN_TIMEOUT, MAX_MILLIS).value("10s")
          .note("a close waiting on an AbstractBufferedWebSocket drain task is bounded by webSocket.drainTimeout, so a "
              + "value below that lets this watchdog end the socket while the drain is still running")
          .doc("how long the peer is given to echo a close frame before the socket is torn down").build();

  /** the Origin handshake policy: a boolean cannot say whether an absent Origin is acceptable */
  public static final ConfigKey WEBSOCKET_ORIGIN_POLICY = entry("webSocket.originPolicy", Role.NONE, Kind.POLICY)
      .value(ORIGIN_IGNORE).originChoices()

      .note("requireMatch rejects an absent Origin as well as an unmatched one; a client that sends no Origin - any "
          + "non-browser one - needs requireMatchOrMissing")
      .doc(
          "ignore upgrades every origin, requireMatch needs the allow-list, requireMatchOrMissing also admits an absent Origin")
      .build();

  /** the Origin allow-list, gated by the policy because a list means nothing while the policy ignores it */
  public static final ConfigKey WEBSOCKET_ALLOWED_ORIGINS =
      entry("webSocket.allowedOrigins", Role.NONE, Kind.LIST).value(VALUE_NONE).gate("webSocket.originPolicy", ORIGIN_IGNORE)
          .doc("origins compared case-insensitively against the handshake Origin header").build();

  // http2: the SETTINGS we advertise and the framing we accept

  /** h2 over TLS */
  public static final ConfigKey HTTP2_OVER_SSL_ENABLED = entry("http2.overSslEnabled", Role.NONE, Kind.SWITCH)
      .value(DEFAULT_FALSE).doc("negotiate h2 through ALPN on TLS listeners").build();

  /** h2 over plaintext */
  public static final ConfigKey HTTP2_OVER_PLAINTEXT_ENABLED = entry("http2.overPlaintextEnabled", Role.NONE, Kind.SWITCH)
      .value(DEFAULT_FALSE).doc("accept the h2 connection preface on non-TLS listeners").build();

  /** SETTINGS_MAX_FRAME_SIZE: an RFC domain, so the ceiling is declared and -1 is not meaningful */
  public static final ConfigKey HTTP2_MAX_FRAME_SIZE =
      entry("http2.maxFrameSize", Role.AMOUNT, Kind.SIZE).range(RFC_FRAME_MIN, RFC_FRAME_MAX).value("16kb")
          .doc("SETTINGS_MAX_FRAME_SIZE advertised to peers; RFC 9113 bounds it to the 24 bit frame length field").build();

  /** SETTINGS_INITIAL_WINDOW_SIZE */
  public static final ConfigKey HTTP2_INITIAL_WINDOW_SIZE =
      entry("http2.initialWindowSize", Role.AMOUNT, Kind.SIZE).range("1b", MAX_INT + "b").value(RFC_WINDOW_INITIAL)
          .doc("SETTINGS_INITIAL_WINDOW_SIZE per stream; 2^16-1 is what a peer starts with")
          .note("0 is refused, not merely discouraged: the advertised window is the only credit the "
              + "stream replenisher ever grants, so 0 leaves every request body stalled")
          .build();

  /** the connection control window, which the per-stream setting deliberately does not move */
  public static final ConfigKey HTTP2_CONNECTION_WINDOW_SIZE = entry("http2.connectionWindowSize", Role.AMOUNT, Kind.SIZE)
      .range(RFC_WINDOW_INITIAL, MAX_INT + "b").value(RFC_WINDOW_INITIAL)
      .doc("stream 0 flow control window; RFC 9113 6.9.2 leaves it to an explicit WINDOW_UPDATE").build();

  /** SETTINGS_MAX_CONCURRENT_STREAMS */
  public static final ConfigKey HTTP2_MAX_CONCURRENT_STREAM_COUNT =
      entry("http2.maxConcurrentStreamCount", Role.LIMIT, Kind.COUNT).range("1", MAX_INT).value("128")

          .doc("SETTINGS_MAX_CONCURRENT_STREAMS advertised to peers").build();

  /** decoded h2 header block */
  public static final ConfigKey HTTP2_MAX_HEADER_BLOCK_SIZE =
      entry("http2.maxHeaderBlockSize", Role.AMOUNT, Kind.SIZE).range("1b", MAX_INT + "b").value("128kb")
          .note("a budget, not a ceiling: the accumulated block is compared against this directly, so 0 or "
              + "-1 would reject every HEADERS frame rather than lift the limit")
          .doc("largest HPACK header block accepted on one stream").build();

  /** SETTINGS_MAX_HEADER_LIST_SIZE */
  public static final ConfigKey HTTP2_MAX_HEADER_LIST_SIZE =
      entry("http2.maxHeaderListSize", Role.LIMIT, Kind.SIZE).range("1b", MAX_INT + "b").value("64kb")
          .doc("SETTINGS_MAX_HEADER_LIST_SIZE advertised to peers, in decoded octets").build();

  /** SETTINGS_HEADER_TABLE_SIZE, where 0 legitimately means a dynamic table is not wanted */
  public static final ConfigKey HTTP2_HEADER_TABLE_SIZE =
      entry("http2.headerTableSize", Role.ZERO_OK, Kind.SIZE).range("0b", MAX_INT + "b").value("4kb")
          .doc("SETTINGS_HEADER_TABLE_SIZE advertised to peers; RFC 7541 4.1 charges 32 octets per entry").build();

  /** auto-tuning ceiling, in bytes; 0 turns tuning off */
  public static final ConfigKey HTTP2_AUTO_TUNE_MAX_WINDOW_SIZE =
      entry("http2.autoTuneMaxWindowSize", Role.ZERO_OK, Kind.SIZE).range("0b", MAX_INT + "b").value("512kb")
          .note("0b is off, not a tiny ceiling: windows stay at the configured sizes and never grow")
          .doc("largest receive window auto-tuning may reach; 0b leaves tuning off").build();

  /** keepalive probing: the cadence carries the switch, -1 means never */
  public static final ConfigKey HTTP2_PING_INTERVAL = entry("http2.pingInterval", Role.LIMIT, Kind.INTERVAL).value("5s")
      .note("-1 sends no PING at all: a dead peer then surfaces only through the idle cleaner, as on h1")
      .doc("how often an idle h2 connection is probed; a dead peer surfaces within twice this, -1 turns probing off").build();

  /** h2 socket option */
  public static final ConfigKey HTTP2_TCP_NO_DELAY_ENABLED =
      entry("http2.tcpNoDelayEnabled", Role.NONE, Kind.SWITCH).value(DEFAULT_FALSE)
          .doc("TCP_NODELAY on h2 connections, overriding connection.tcpNoDelayEnabled once h2 is negotiated "
              + "over ALPN or a prior-knowledge preface; left off, Nagle coalesces small frames")
          .note("this is not independent of connection.tcpNoDelayEnabled: a connection accepted with that switch on is "
              + "switched back off here when it turns out to be h2")
          .build();

  /** reader threading model */
  public static final ConfigKey HTTP2_PLATFORM_READER_ENABLED = entry("http2.platformReaderEnabled", Role.NONE, Kind.SWITCH)
      .value(DEFAULT_FALSE).doc("run the h2 connection reader on a platform thread instead of a virtual one").build();

  /** response flush timing */
  public static final ConfigKey HTTP2_FLUSH_DELAY_ENABLED = entry("http2.flushDelayEnabled", Role.NONE, Kind.SWITCH)
      .value(DEFAULT_TRUE).note("false flushes each frame as it is written: first byte lands sooner, small writes multiply "
          + "(an SSE stream wants false)")
      .doc("defer the flush so pipelined responses coalesce").build();

  /** inline pre-rendered responses on the h2 connection reader thread */
  public static final ConfigKey HTTP2_PRE_RENDERED_INLINE_ENABLED =
      entry("http2.preRenderedInlineEnabled", Role.NONE, Kind.SWITCH).value(DEFAULT_TRUE)
          .note("false dispatches pre-rendered requests through the ordinary executor path instead of the "
              + "connection reader thread, which is the shape a two-path comparison needs")
          .doc("serve pre-rendered HTTP/2 responses on the connection reader thread without a per-stream virtual thread")
          .build();

  // idleReclaim: giving heap back when a server goes quiet

  /** parent switch for the whole reclaim path */
  public static final ConfigKey IDLE_RECLAIM_ENABLED = entry(IDLE_RECLAIM_ENABLED_KEY, Role.NONE, Kind.SWITCH)
      .value(DEFAULT_TRUE).doc("run the deep-idle reclaim pass when a server goes quiet").build();

  /** quiet period */
  public static final ConfigKey IDLE_RECLAIM_QUIET_DURATION =
      entry("idleReclaim.quietDuration", Role.AMOUNT, Kind.DURATION).value("360s").gate(IDLE_RECLAIM_ENABLED_KEY, DEFAULT_FALSE)
          .doc(
              "how long a server must be entirely quiet - nothing in flight, nothing dispatched - before its reclaim pass runs")
          .build();

  /** child switch: the reclaim pass may ask for a collection */
  public static final ConfigKey IDLE_RECLAIM_GC_ENABLED = entry(IDLE_RECLAIM_GC_ENABLED_KEY, Role.NONE, Kind.SWITCH)
      .value(DEFAULT_TRUE).gate(IDLE_RECLAIM_ENABLED_KEY, DEFAULT_FALSE)
      .doc(
          "allow the deep-idle pass to ask the JVM for one heap-shrinking collection; set false to keep System.gc() out of this library")
      .build();

  /** pause budget for that collection */
  public static final ConfigKey IDLE_RECLAIM_GC_PAUSE_DURATION =
      entry("idleReclaim.gcPauseDuration", Role.AMOUNT, Kind.DURATION).value("6s")
          .gate(IDLE_RECLAIM_GC_ENABLED_KEY, DEFAULT_FALSE)
          .doc("wall-clock ceiling the reclaim pass may pay for one collection").build();

  /** heap growth that has to be at stake before a pause is worth it */
  public static final ConfigKey IDLE_RECLAIM_MIN_RETURN_SIZE = entry("idleReclaim.minReturnSize", Role.ZERO_OK, Kind.SIZE)
      .range("0b", null).value("64mb").gate(IDLE_RECLAIM_GC_ENABLED_KEY, DEFAULT_FALSE)
      .doc("committed-heap growth, measured against what the last collection left standing, that justifies a pause").build();

  // proxy: the sockets ProxyHandler dials on behalf of a server

  /** dialing an upstream, which no client-facing deadline covers */
  public static final ConfigKey PROXY_CONNECT_TIMEOUT =
      entry("proxy.connectTimeout", Role.AMOUNT, Kind.TIMEOUT).range(MIN_TIMEOUT, MAX_MILLIS).value(DEFAULT_30S)
          .doc("how long connecting to an upstream target may take before the forward fails").build();

  /** the socket option on the upstream side of a forward */
  public static final ConfigKey PROXY_TCP_NO_DELAY_ENABLED =
      entry("proxy.tcpNoDelayEnabled", Role.NONE, Kind.SWITCH).value(DEFAULT_TRUE)
          .doc("TCP_NODELAY on every socket the proxy dials to an upstream target, forwarded request and CONNECT "
              + "tunnel alike; left off, Nagle holds the head of a request or response behind an acknowledgement "
              + "instead of sending it")
          .note("a different socket from the one connection.tcpNoDelayEnabled governs: that one is the client-facing "
              + "accepted socket, this one the upstream side of the same request")
          .build();

  /** waiting for the upstream to start answering a bodyless request */
  public static final ConfigKey PROXY_UPSTREAM_RESPONSE_TIMEOUT =
      entry("proxy.upstreamResponseTimeout", Role.AMOUNT, Kind.TIMEOUT).range(MIN_TIMEOUT, MAX_MILLIS).value("60s")
          .doc("how long the upstream may stay silent per read once the forwarded request - body included - is fully "
              + "sent; a per-read idle bound, not a response deadline, so slow uploads and slow live downloads are "
              + "never cut by it")
          .build();

  /** how long a tunneled CONNECT may go quiet after the client half-closes before the proxy tears it down */
  public static final ConfigKey PROXY_TUNNEL_SILENCE_DURATION = entry("proxy.tunnelSilenceDuration", Role.AMOUNT, Kind.DURATION)
      .value(DEFAULT_30S).doc("traffic-free time after the client half-closes before a tunnel's remaining drain is torn down; "
          + "the watchdog wakes on this same period, and any read or write progress restarts it")
      .build();

  /** idle upstream sockets remembered per target */
  public static final ConfigKey PROXY_MAX_IDLE_PER_HOST_COUNT =
      entry("proxy.maxIdlePerHostCount", Role.AMOUNT, Kind.COUNT).range("1", MAX_INT).value("8")
          .doc("most idle keep-alive sockets held per upstream host and port; the oldest is closed past it").build();

  /** distinct targets remembered */
  public static final ConfigKey PROXY_MAX_IDLE_HOST_COUNT =
      entry("proxy.maxIdleHostCount", Role.AMOUNT, Kind.COUNT).range("1", MAX_INT).value("64")
          .doc("most distinct upstream targets pooled at once; the whole idle pool is dropped past it").build();

  /** how stale a pooled socket may be and still be reused */
  public static final ConfigKey PROXY_IDLE_RETENTION_DURATION =
      entry("proxy.idleRetentionDuration", Role.AMOUNT, Kind.DURATION).value(DEFAULT_30S)
          .doc("age past which a pooled upstream socket is closed instead of reused, and what the idle sweep expires").build();

  /** the ceiling ProxyHandler puts on what it reads back from an upstream */
  public static final ConfigKey PROXY_MAX_HEADER_BLOCK_SIZE = entry("proxy.maxHeaderBlockSize", Role.AMOUNT, Kind.SIZE)
      .range("1b", MAX_INT + "b").value("256kb")
      .doc("decoded bytes of one upstream response header block before the forward is abandoned; deliberately wider than any "
          + "inbound ceiling, because an origin is not the client being policed")
      .build();

  // ssl

  /** TLS handshake deadline */
  public static final ConfigKey SSL_HANDSHAKE_TIMEOUT =
      entry("ssl.handshakeTimeout", Role.AMOUNT, Kind.TIMEOUT).range(MIN_TIMEOUT, MAX_MILLIS).value(DEFAULT_30S)
          .doc("how long a TLS handshake may take before the socket is closed").build();

  // dispatch: which threads run a handler

  /** threading model */
  public static final ConfigKey DISPATCH_VIRTUAL_THREAD_ENABLED = entry("dispatch.virtualThreadEnabled", Role.NONE, Kind.SWITCH)
      .value(DEFAULT_TRUE).doc("dispatch exchanges on virtual threads instead of the platform-thread executor").build();

  /** the dot separated key, without the prefix */
  public final String path;

  /** the value grammar, and the leaf suffix that promises it */
  public final Kind kind;

  /** whether -1 and 0 are legal here; {@code null} for kinds with no numbers */
  public final Role role;

  /** the lowest honoured value in the base unit, or null when the kind has no range */
  public final Long min;

  /** the highest honoured value in the base unit, or null when the kind has no range */
  public final Long max;

  /** the default, written the way this key's own grammar demands */
  public final String defaultValue;

  /** the normalized default, so a reader never reparses it */
  public final long defaultBase;

  /** what the key is for, in the message a mistaken value is answered with */
  public final String description;

  /** the switch this key only matters while enabled */
  public final String gatePath;

  /** the gate value that makes this key dead */
  public final String gateOffValue;

  /**
   * the pitfall this row's accepts / range / default lines cannot carry: a spelling that reads
   * backwards, or a value that really means switching something else off. null when the row needs
   * no warning
   */
  public final String note;

  /** allowed. */
  private final List<String> allowed;

  /**
   * what a key measures. {@link #suffix()} is the leaf spelling that promises it, {@link #units()}
   * is what the value must then carry
   */
  public enum Kind {

    /** a number of things */
    COUNT("Count", "an integer without a unit; 0 and -1 only where the role allows", false),
    /** a number of bytes; kb, mb and gb are 1024 based */
    SIZE("Size", "b | kb | mb | gb (1024 based)", true),
    /** how long a caller may be waited for before it is given up on */
    TIMEOUT("Timeout", TIME_UNITS_TEXT, true),
    /** how often something repeats */
    INTERVAL("Interval", TIME_UNITS_TEXT, true),
    /** how long a condition must hold before it counts */
    DURATION("Duration", TIME_UNITS_TEXT, true),
    /** true or false, nothing else */
    SWITCH("Enabled", "true | false", false),
    /** one of a closed set of names */
    POLICY("Policy", "one of the listed values", false),
    /** a comma separated set */
    LIST("origins", "comma separated origins, or none", false);

    /** suffix. */
    private final String suffix;

    /** units. */
    private final String units;

    /** quantity. */
    private final boolean quantity;

    Kind(final String suffix, final String units, final boolean quantity) {
      this.suffix = suffix;
      this.units = units;
      this.quantity = quantity;
    }

    /**
     * the spelling the last path segment must end in
     * @return the required suffix
     */
    public String suffix() {
      return suffix;
    }

    /**
     * how to say what units are supported, for errors and generated docs
     * @return the accepted unit spellings
     */
    public String units() {
      return units;
    }

    /**
     * whether values are parsed as a magnitude with a unit
     * @return {@code true} when values carry a unit
     */
    public boolean quantity() {
      return quantity;
    }

    /**
     * what a value normalizes to: bytes, millis, or the count itself
     * @return the base unit name
     */
    public String baseUnit() {
      return switch (this) {
        case SIZE -> "bytes";
        case TIMEOUT, INTERVAL, DURATION -> "millis";
        default -> "value";
      };
    }

    /**
     * the same unit as a value can be written in, which is not its prose name: {@code 0bytes} is
     * something a reader is shown, {@code 0b} is something a reader can copy back
     * @return the base unit symbol
     */
    public String baseSymbol() {
      return switch (this) {
        case SIZE -> "b";
        case TIMEOUT, INTERVAL, DURATION -> "ms";
        default -> "";
      };
    }

  }

  /** whether the sentinels are legal, which is the one thing the leaf prefix cannot express */
  public enum Role {

    /** a ceiling: {@code -1} means no ceiling, and {@code 0} is a typo rather than a way to say off */
    LIMIT(true, false),
    /** a quantity: at least 1, and neither sentinel is meaningful */
    AMOUNT(false, false),
    /** a quantity that may be exactly 0, which is a real setting rather than a way of saying off */
    ZERO_OK(false, true),
    /** a kind with no numbers at all: a switch, a policy or a list */
    NONE(false, false);

    /** unlimited. */
    private final boolean unlimited;

    /** zero. */
    private final boolean zero;

    Role(final boolean unlimited, final boolean zero) {
      this.unlimited = unlimited;
      this.zero = zero;
    }

    /**
     * whether {@code -1} may be written
     * @return {@code true} when {@code -1} is legal
     */
    public boolean allowsUnlimited() {
      return unlimited;
    }

    /**
     * whether {@code 0} may be written
     * @return {@code true} when {@code 0} is legal
     */
    public boolean allowsZero() {
      return zero;
    }

  }

  private ConfigKey(final Builder row) {
    this.path = row.path;
    this.kind = row.kind;
    this.role = row.role;
    this.min = row.min == null ? null : parseBase(row.min, row.kind);
    this.max = row.max == null ? null : parseBase(row.max, row.kind);
    this.defaultValue = row.value;
    this.defaultBase = row.kind.quantity() || row.kind == Kind.COUNT ? parseBase(row.value, row.kind) : 0;
    this.description = row.doc;
    this.gatePath = row.gatePath;
    this.gateOffValue = row.gateOffValue;
    this.note = row.note;
    this.allowed = row.allowed == null ? List.of() : List.copyOf(row.allowed);
    checkRow();
    if (BY_PATH.put(fullName(path), this) != null) {
      throw new IllegalStateException("duplicate config key " + path);
    }
    TABLE.add(this);
  }

  /**
   * the row is checked against itself before it registers. every check below
   * catches a mistake that would otherwise surface only as a wrong message or
   * a silently inert key at some reader's first startup, since a
   * broken row is a programming error, not a value somebody wrote, so - unlike a refused property
   * value, which {@link #read} records and moves on from - it fails here
   */
  private void checkRow() {
    final String leaf = path.substring(path.lastIndexOf('.') + 1);
    checkRowSuffix(leaf);
    final boolean numeric = kind.quantity() || kind == Kind.COUNT;
    checkRowPolicyAndSwitch(numeric);
    checkRowNumeric(numeric);
    checkRowGate();
  }

  private void checkRowSuffix(final String leaf) {
    if (kind == Kind.LIST) {
      if (!leaf.equals("allowedOrigins")) {
        throw new IllegalStateException(
            path + " is a list, and a list is the one kind whose leaf is fixed: " + "allowedOrigins");
      }
    } else if (!leaf.toLowerCase(Locale.ROOT).endsWith(kind.suffix().toLowerCase(Locale.ROOT))) {
      throw new IllegalStateException(path + " is declared " + kind + " and must end in " + kind.suffix()
          + ", because that suffix is the grammar its value is read with");
    }
    if (UNIT_IN_A_NAME.matcher(path).find() || UNIT_NAME_SUFFIX.matcher(path).find()) {
      throw new IllegalStateException(path + " spells a unit in its name; the unit lives in the value");
    }
  }

  private void checkRowPolicyAndSwitch(final boolean numeric) {
    if (kind == Kind.POLICY && allowed.isEmpty()) {
      throw new IllegalStateException(path + " is a policy with no choices");
    }
    if (kind == Kind.POLICY && !allowed.contains(defaultValue)) {
      throw new IllegalStateException(path + " defaults to " + defaultValue + ", which it does not accept");
    }
    if (kind == Kind.SWITCH && !isSwitchText(defaultValue)) {
      throw new IllegalStateException(path + " is a switch and its default must read true or false, not " + defaultValue);
    }
    if (numeric && role == Role.NONE) {
      throw new IllegalStateException(
          path + " holds a number but is Role.NONE, and check() reads that role as a key with no sentinels "
              + "and no range to enforce");
    }
  }

  private void checkRowNumeric(final boolean numeric) {
    if (!numeric && (min != null || max != null)) {
      throw new IllegalStateException(path + " declares a range, but " + kind + " values are not read as numbers");
    }
    if (min != null && max != null && min > max) {
      throw new IllegalStateException(path + " ranges from " + render(min, kind) + " down to " + render(max, kind));
    }
    if (numeric) {
      final String refusal = check(defaultBase);
      if (refusal != null) {
        throw new IllegalStateException(path + " defaults to " + defaultValue + ", which it refuses: " + refusal);
      }
    }
  }

  private void checkRowGate() {
    if (gatePath == null) {
      return;
    }
    final ConfigKey gate = BY_PATH.get(fullName(gatePath));
    if (gate == null) {
      throw new IllegalStateException(path + " gates on " + gatePath + ", which no earlier row declares");
    }
    if (gate.kind != Kind.SWITCH && gate.kind != Kind.POLICY) {
      throw new IllegalStateException(path + " gates on " + gatePath + ", which is a " + gate.kind);
    }
    final boolean offIsOneOfTheirs =
        gate.kind == Kind.SWITCH ? isSwitchText(gateOffValue) : gate.allowed.contains(gateOffValue);
    if (gateOffValue == null || !offIsOneOfTheirs) {
      throw new IllegalStateException(
          path + " names " + gatePath + " as its gate but spells the off value " + gateOffValue + ", which that key is not");
    }
  }

  private static boolean isSwitchText(final String text) {
    return DEFAULT_TRUE.equalsIgnoreCase(text) || DEFAULT_FALSE.equalsIgnoreCase(text);
  }

  /**
   * the value this key resolves to under its own grammar, in the spelling a gate compares against.
   * a gate reads the written text otherwise, which lets a value that was refused still decide a
   * child's fate, and lets {@code TRUE} and {@code true } count as different answers
   */
  String resolved(final Properties source) {
    final List<String> ignored = new ArrayList<>(1);
    return switch (kind) {
      case SWITCH -> String.valueOf(readBoolean(source, ignored));
      case POLICY -> readPolicy(source, ignored);
      default -> effective(source);
    };
  }

  /** whether writing this key drew a refusal, so a gate that was itself refused does not blame its children */
  boolean refused(final Properties source) {
    final List<String> probe = new ArrayList<>(1);
    switch (kind) {
      case SWITCH -> readBoolean(source, probe);
      case POLICY -> readPolicy(source, probe);
      case LIST -> readList(source, probe);
      default -> read(source, probe);
    }
    return !probe.isEmpty();
  }

  /**
   * every key, in table order
   * @return all declared keys in declaration order
   */
  public static List<ConfigKey> values() {
    return List.copyOf(TABLE);
  }

  /** the key spelled exactly {@code beeico.bixi.<path>}, or null if nothing is called that */
  static ConfigKey lookup(final String qualified) {
    return BY_PATH.get(qualified);
  }

  /**
   * a name under the prefix that no key answers to, described well enough to be fixed. letting
   * an unregistered key fall through in silence is how a renamed
   * deployment keeps serving on settings nobody configured
   */
  static String unknown(final String qualified, final List<ConfigKey> all) {
    final ConfigKey closest = closest(qualified, all);
    return qualified + " matches no setting\n  reason   not a registered key; every key is listed by ServerConfig.describe()"
        + (closest == null ? "" : "\n  did you mean  " + closest.fullName())
        + "\n  note     a key nobody reads silently keeps its default, which is why this is a startup failure";
  }

  /** the nearest registered name, so a typo gets a suggestion rather than a shrug */
  private static ConfigKey closest(final String qualified, final List<ConfigKey> all) {
    final String target = normalize(qualified);
    ConfigKey best = null;
    int distance = Integer.MAX_VALUE;
    for (final ConfigKey key : all) {
      final int candidate = distance(normalize(key.fullName()), target);
      if (candidate < distance) {
        distance = candidate;
        best = key;
      }
    }
    return distance <= 3 ? best : sameWords(qualified, all);
  }

  /**
   * a name too far from every key for an edit distance to bridge, which is what a key from this
   * library's earlier spelling looks like: {@code maxConnectonCount} is nowhere near three edits from
   * {@code maxCount}, but it is the same two words with one of them misspelt
   */
  private static ConfigKey sameWords(final String qualified, final List<ConfigKey> all) {
    final Set<String> target = words(qualified);
    if (target.size() < 2) {
      return null;
    }
    ConfigKey best = null;
    int shared = 0;
    for (final ConfigKey key : all) {
      final Set<String> mine = words(key.fullName());
      if (mine.isEmpty() || !(mine.containsAll(target) || target.containsAll(mine))) {
        continue;
      }
      final int overlap = Math.min(mine.size(), target.size());
      if (overlap > shared) {
        shared = overlap;
        best = key;
      }
    }
    return best;
  }

  /** the words a name is built from, with dots and camel case boundaries both treated as spaces */
  private static Set<String> words(final String name) {
    final String tail =
        name.regionMatches(true, 0, PREFIX + ".", 0, PREFIX.length() + 1) ? name.substring(PREFIX.length() + 1) : name;
    final Set<String> out = new LinkedHashSet<>();
    for (final String segment : tail.split("\\.")) {
      for (final String word : segment.split("(?<!^)(?=[A-Z])")) {
        if (!word.isBlank()) {
          out.add(word.toLowerCase(Locale.ROOT));
        }
      }
    }
    return out;
  }

  /** dots and case carry no meaning in a typo, so neither is allowed to hide a near match */
  private static String normalize(final String name) {
    return name.toLowerCase(Locale.ROOT).replace(".", "");
  }

  private static int distance(final String a, final String b) {
    int[] previous = new int[b.length() + 1];
    int[] current = new int[b.length() + 1];
    for (int j = 0; j <= b.length(); j++) {
      previous[j] = j;
    }
    for (int i = 1; i <= a.length(); i++) {
      current[0] = i;
      for (int j = 1; j <= b.length(); j++) {
        final int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
        current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), previous[j - 1] + cost);
      }
      final int[] swap = previous;
      previous = current;
      current = swap;
    }
    return previous[b.length()];
  }

  /**
   * the closed set of a policy key, empty for every other kind
   * @return the closed set of values, or an empty list
   */
  public List<String> allowedValues() {
    return allowed;
  }

  /**
   * the full property name, prefix included, which is what every message must print
   * @return the fully qualified property name
   */
  public String fullName() {
    return fullName(path);
  }

  /**
   * the last path segment
   * @return the last path segment
   */
  public String leaf() {
    final int dot = path.lastIndexOf('.');
    return dot < 0 ? path : path.substring(dot + 1);
  }

  /**
   * how the accessor for this key must be named: the path with the dots folded away
   * @return the ServerConfig getter name for this key
   */
  public String accessor() {
    final StringBuilder text = new StringBuilder();
    for (final String segment : path.split("\\.")) {
      text.append(Character.toUpperCase(segment.charAt(0))).append(segment.substring(1));
    }
    return text.toString();
  }

  /**
   * what this key resolves to as written text: the configured value when there is one, else the default
   * @param source properties to inspect
   * @return the raw value actually in effect
   */
  public String effective(final Properties source) {
    final String raw = source.getProperty(fullName());
    return raw == null ? defaultValue : raw.trim();
  }

  /** whether the given switch value means this key cannot have any effect */
  boolean gatedOff(final String parentValue) {
    return gatePath != null && parentValue.equalsIgnoreCase(gateOffValue);
  }

  /**
   * the gate spelling that lets this key take effect. a refusal has to name one: "set it to
   * something other than {@code ignore}" leaves the operator guessing, and a reader checking that
   * every default survives its own grammar needs the same answer
   * @return the value that switches the gate on
   */
  public String gateOnValue() {
    if (gatePath == null) {
      return null;
    }
    final ConfigKey gate = BY_PATH.get(fullName(gatePath));
    if (gate.kind != Kind.POLICY) {
      return gateOffValue.equalsIgnoreCase(DEFAULT_TRUE) ? DEFAULT_FALSE : DEFAULT_TRUE;
    }
    return gate.allowed.stream().filter(choice -> !choice.equalsIgnoreCase(gateOffValue)).findFirst().orElseThrow();
  }

  private static String fullName(final String name) {
    return PREFIX + "." + name;
  }

  /**
   * reads this key out of a property source.
   * <p>A value that cannot be honoured is recorded and the default is returned instead: these reads
   * happen inside the snapshot that {@link ServerConfig} builds in a static initializer, and an
   * uncaught throw there became {@code ExceptionInInitializerError} and took the library down for
   * the whole JVM. {@link ServerConfig#validate()} is where a refusal becomes a startup failure.
   * @param source the merged system properties and per-server overrides
   * @param bad where refusals accumulate
   * @return the normalized number, or the default when the written value was refused
   */
  public long read(final Properties source, final List<String> bad) {
    final String raw = source.getProperty(fullName());
    if (raw == null) {
      return defaultBase;
    }
    try {
      final long value = parseBase(raw, kind);
      final String refusal = check(value);
      if (refusal != null) {
        bad.add(block(raw, refusal));
        return defaultBase;
      }
      return value;
    } catch (IllegalArgumentException e) {
      bad.add(block(raw, e.getMessage()));
      return defaultBase;
    }
  }

  /**
   * the boolean a {@link Kind#SWITCH} key holds
   * @param source properties to read from
   * @param bad collector for rejected values
   * @return the parsed boolean, or the default when rejected or absent
   */
  public boolean readBoolean(final Properties source, final List<String> bad) {
    final String raw = source.getProperty(fullName());
    if (raw == null) {
      return Boolean.parseBoolean(defaultValue);
    }
    final String text = raw.trim();
    if (text.equalsIgnoreCase(DEFAULT_TRUE)) {
      return true;
    }
    if (text.equalsIgnoreCase(DEFAULT_FALSE)) {
      return false;
    }
    bad.add(block(raw, "a switch is spelled true or false; \"" + text + "\" is not supported, and neither is yes / on / 1"));
    return Boolean.parseBoolean(defaultValue);
  }

  /**
   * the name a {@link Kind#POLICY} key holds, from its closed set
   * @param source properties to read from
   * @param bad collector for rejected values
   * @return the parsed policy name, or the default when rejected or absent
   */
  public String readPolicy(final Properties source, final List<String> bad) {
    final String raw = source.getProperty(fullName());
    if (raw == null) {
      return defaultValue;
    }
    final String text = raw.trim();
    for (final String candidate : allowed) {
      if (candidate.equalsIgnoreCase(text)) {
        return candidate;
      }
    }
    bad.add(block(raw, "not one of " + String.join(" | ", allowed)));
    return defaultValue;
  }

  /**
   * the entries a {@link Kind#LIST} key holds, folded because an origin compares case-insensitively
   * @param source properties to read from
   * @param bad collector for rejected values
   * @return the parsed list, or the default when rejected or absent
   */
  public List<String> readList(final Properties source, final List<String> bad) {
    final String raw = source.getProperty(fullName());
    if (raw == null) {
      return parseList(defaultValue, bad);
    }
    return parseList(raw, bad);
  }

  private List<String> parseList(final String text, final List<String> bad) {
    final String trimmed = text.trim();
    if (trimmed.isEmpty()) {
      bad.add(block(text,
          "an empty list reads as no entries or as no policy depending on who reads it; write none to say no entries"));
      return List.of();
    }
    final String[] tokens = trimmed.split(",", -1);
    if (tokens.length == 1) {
      return trimmed.equalsIgnoreCase(VALUE_NONE) ? List.of() : List.of(trimmed.toLowerCase(Locale.ROOT));
    }
    final List<String> entries = new ArrayList<>();
    final List<String> standAlone = new ArrayList<>(2);
    int empty = 0;
    for (final String token : tokens) {
      empty = classifyListToken(token.trim().toLowerCase(Locale.ROOT), entries, standAlone, empty);
    }
    rejectStandAloneTokens(text, standAlone, empty, bad);
    return List.copyOf(entries);
  }

  private void rejectStandAloneTokens(final String text, final List<String> standAlone, final int empty,
      final List<String> bad) {
    if (empty > 0) {
      standAlone.add(empty == 1 ? "an empty entry" : empty + " empty entries");
    }
    if (!standAlone.isEmpty()) {
      bad.add(block(text, "none and an empty entry each stand alone; a comma separated list mixes origins only, "
          + "and this one has " + String.join(" and ", standAlone)));
    }
  }

  private static int classifyListToken(final String entry, final List<String> entries, final List<String> standAlone,
      final int empty) {
    if (entry.isEmpty()) {
      return empty + 1;
    }
    if (entry.equals(VALUE_NONE)) {
      if (!standAlone.contains(VALUE_NONE)) {
        standAlone.add(VALUE_NONE);
      }
      return empty;
    }
    if (!entries.contains(entry)) {
      entries.add(entry);
    }
    return empty;
  }

  /** the refusal for a number that parses but cannot be honoured, or null when it can */
  private String check(final long value) {
    if (role == Role.NONE) {
      return null;
    }
    if (value == UNLIMITED) {
      return role.allowsUnlimited() ? null : "-1 is a ceiling, and this key is not one";
    }
    if (value == 0) {
      return checkZero();
    }
    if (value < 0) {
      return "-1 is the only negative value, and it means no ceiling";
    }
    if (min != null && value < min) {
      return "below " + render(min, kind) + " this key cannot be honoured";
    }
    if (max != null && value > max) {
      return "above " + render(max, kind) + " this key cannot be honoured";
    }
    return null;
  }

  private String checkZero() {
    if (role.allowsZero()) {
      return null;
    }
    if (role.allowsUnlimited()) {
      return "0 is refused: -1 is the spelling of no ceiling here";
    }
    if (gatePath != null) {
      return "0 is refused: " + fullName(gatePath) + " = " + gateOffValue + " is how this is switched off";
    }
    return "0 is refused: this key holds an amount and has no off state, the smallest it takes is "
        + render(min == null ? 1 : min, kind);
  }

  /**
   * the message a refused value gets: the full name, what was written, why it was refused, and then
   * everything needed to write it correctly.
   */
  String block(final String raw, final String reason) {
    return fullName() + " = \"" + raw + "\"\n  reason   " + reason + '\n' + usage();
  }

  /**
   * what a key accepts, in the same shape a refusal prints, so {@link ServerConfig#describe()} and
   * a startup error never state the rule two different ways
   * @return the multi-line usage text
   */
  public String usage() {
    final List<String> lines = new ArrayList<>(6);
    lines.add("  accepts  " + kind.units());
    lines.add("  range    " + rangeText());
    lines.add("  default  " + (kind.quantity() ? defaultValue + " (" + kind.baseUnit() + ")" : defaultValue));
    lines.add("  meaning  " + description);
    if (gatePath != null) {
      lines.add("  needs    " + PREFIX + '.' + gatePath + " = " + gateOnValue() + ", not " + gateOffValue);
    }
    if (note != null) {
      lines.add("  note     " + note);
    }
    return String.join("\n", lines);
  }

  /**
   * how the range reads in an error: sentinels first, then the declared bounds
   * @return the human-readable range
   */
  public String rangeText() {
    if (kind == Kind.SWITCH) {
      return "true | false";
    }
    if (kind == Kind.POLICY) {
      return String.join(" | ", allowed);
    }
    if (kind == Kind.LIST) {
      return "comma separated origins, or none";
    }
    final List<String> parts = new ArrayList<>(3);
    if (role.allowsUnlimited()) {
      parts.add("-1 (no ceiling)");
    }
    final boolean floored = min != null && min == 0;
    if (role.allowsZero() && !floored) {
      parts.add("0");
    }
    parts.add(min == null ? ">= 1" + unitHint() : ">= " + render(min, kind));
    if (max != null) {
      parts.add("<= " + render(max, kind));
    }
    return String.join(", ", parts);
  }

  /** the unit a bound written without one would have been in */
  private String unitHint() {
    if (kind == Kind.SIZE) {
      return "b";
    }
    return kind == Kind.COUNT ? "" : "ms";
  }

  /**
   * turns a written value into the base unit of its kind.
   * @param text the raw property value
   * @param kind the grammar the leaf suffix promised
   * @return the normalized number
   * @throws IllegalArgumentException with the reason a value was refused
   */
  static long parseBase(final String text, final Kind kind) {
    final String raw = text.trim();
    if (raw.isEmpty()) {
      throw new IllegalArgumentException("value is empty");
    }
    if (!kind.quantity() && kind != Kind.COUNT) {
      throw new IllegalArgumentException(kind + " values are not parsed as a magnitude");
    }
    if (kind == Kind.COUNT) {
      try {
        return Long.parseLong(raw);
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("\"" + raw + "\" is not an integer; a count carries no unit", e);
      }
    }
    if (raw.equals("-1") || raw.equals("0")) {
      return Long.parseLong(raw);
    }
    final String lower = raw.toLowerCase(Locale.ROOT);
    final long scale = magnitude(lower, kind);
    if (scale == 0) {
      throw new IllegalArgumentException(unitRefusal(lower, kind, raw));
    }
    final String digits = raw.substring(0, raw.length() - unitLength(lower, kind));
    final long number;
    try {
      number = Long.parseLong(digits);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("\"" + digits + "\" before the unit is not an integer", e);
    }
    if (number < 0) {
      throw new IllegalArgumentException(
          "\"" + raw + "\" puts a unit on the sentinel: -1 is written bare, " + "and only where this key is a ceiling");
    }
    try {
      return Math.multiplyExact(number, scale);
    } catch (ArithmeticException e) {
      throw new IllegalArgumentException("\"" + raw + "\" is too large to represent", e);
    }
  }

  /**
   * why a magnitude was not readable: a unit from the other family is a different mistake than no
   * unit at all, and telling them apart is the difference between "add a unit" and "wrong unit".
   * Sizes always spell the unit with a trailing b, which is what leaves m free to mean minutes
   */
  private static String unitRefusal(final String lower, final Kind kind, final String raw) {
    final boolean timeLike =
        lower.endsWith("ms") || lower.endsWith("s") || lower.endsWith("m") || lower.endsWith("h") || lower.endsWith("d");
    final boolean sizeLike = lower.endsWith("b");
    if (kind == Kind.SIZE && timeLike) {
      return "\"" + raw + "\" carries a time unit; a Size key measures bytes: " + kind.units();
    }
    if (kind != Kind.SIZE && sizeLike) {
      return "\"" + raw + "\" carries a size unit; this key measures time: " + kind.units();
    }
    if (!lower.isEmpty() && Character.isLetter(lower.charAt(lower.length() - 1))) {
      return "\"" + raw + "\" spells a unit this key does not accept: " + kind.units();
    }
    if (lower.startsWith("-")) {
      return "\"" + raw
          + "\" is neither a value nor a sentinel: -1 is no ceiling where the range allows it, and a magnitude is written with one of "
          + kind.units();
    }
    return "\"" + raw + "\" carries no unit; this key needs one of " + kind.units() + ", or -1 / 0 written bare";
  }

  private static long magnitude(final String lower, final Kind kind) {
    if (kind == Kind.SIZE) {
      if (lower.endsWith("kb")) {
        return 1024;
      }
      if (lower.endsWith("mb")) {
        return 1024L * 1024;
      }
      if (lower.endsWith("gb")) {
        return 1024L * 1024 * 1024;
      }
      return lower.endsWith("b") ? 1 : 0;
    }
    if (lower.endsWith("ms")) {
      return 1;
    }
    if (lower.endsWith("d")) {
      return 86_400_000L;
    }
    if (lower.endsWith("h")) {
      return 3_600_000L;
    }
    if (lower.endsWith("m")) {
      return 60_000L;
    }
    return lower.endsWith("s") ? 1000 : 0;
  }

  private static int unitLength(final String lower, final Kind kind) {
    if (kind == Kind.SIZE) {
      return lower.endsWith("kb") || lower.endsWith("mb") || lower.endsWith("gb") ? 2 : 1;
    }
    return lower.endsWith("ms") ? 2 : 1;
  }

  /** the canonical spelling of a base-unit value, in the coarsest unit that divides it exactly */
  static String render(final long base, final Kind kind) {
    if (base == UNLIMITED) {
      return "-1";
    }
    if (kind == Kind.COUNT) {
      return Long.toString(base);
    }
    if (base == 0) {
      return "0" + kind.baseSymbol();
    }
    final String[][] table = kind == Kind.SIZE
        ? new String[][] {{Long.toString(1024L * 1024 * 1024), "gb"}, {"1048576", "mb"}, {"1024", "kb"}, {"1", "b"}}
        : new String[][] {{Long.toString(86_400_000L), "d"}, {"3600000", "h"}, {"60000", "m"}, {"1000", "s"}, {"1", "ms"}};
    for (final String[] row : table) {
      final long unit = Long.parseLong(row[0]);
      if (base % unit == 0) {
        return base / unit + row[1];
      }
    }
    return Long.toString(base);
  }

  /** starts a table row; {@link Builder} fills in the rest and {@code build()} registers it */
  private static Builder entry(final String path, final Role role, final Kind kind) {
    return new Builder(path, role, kind);
  }

  @Override
  public String toString() {
    return fullName();
  }

  /** the fill-in half of a table row, so the table reads as aligned columns */
  private static final class Builder {

    /** path. */
    private final String path;

    /** role. */
    private final Role role;

    /** kind. */
    private final Kind kind;

    /** min. */
    private String min;

    /** max. */
    private String max;

    /** value. */
    private String value;

    /** doc. */
    private String doc = "";

    /** gatePath. */
    private String gatePath;

    /** gateOffValue. */
    private String gateOffValue;

    /** note. */
    private String note;

    /** allowed. */
    private List<String> allowed;

    private Builder(final String path, final Role role, final Kind kind) {
      this.path = path;
      this.role = role;
      this.kind = kind;
    }

    Builder range(final String low, final String high) {
      this.min = low;
      this.max = high;
      return this;
    }

    Builder value(final String canonical) {
      this.value = canonical;
      return this;
    }

    Builder doc(final String text) {
      this.doc = text;
      return this;
    }

    Builder gate(final String parent, final String offValue) {
      this.gatePath = parent;
      this.gateOffValue = offValue;
      return this;
    }

    /** the closed set a {@link Kind#POLICY} key accepts */
    Builder originChoices() {
      this.allowed = List.of(ORIGIN_IGNORE, ORIGIN_REQUIRE_MATCH, ORIGIN_REQUIRE_MATCH_OR_MISSING);
      return this;
    }

    /** a warning the value grammar has no way to express */
    Builder note(final String text) {
      this.note = text;
      return this;
    }

    ConfigKey build() {
      return new ConfigKey(this);
    }

  }

}
