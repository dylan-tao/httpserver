# Changelog

All notable changes to this project are documented in this file.
The format is based on [Keep a Changelog](https://keepachangelog.com/).

## [5.0.0] - unreleased

A performance-focused major release: the h2 flow-control rewrite (parse-site
stream credit), the allocation campaign (writev, HPACK interning, per-request
scratch reuse, frame header pooling), and structural cleanup of the God class.

### Added
- `ServerListener` (`ServerBuilder.listener(...)`) observes connection open/close
  and request start/completion/failure on both h1 and h2 paths.
- Per-server configuration: `ServerConfig.from(Properties)` plus
  `ServerBuilder.config(...)`. A server's own snapshot is what every handler and connection reads,
  through `server.config()` or `exchange.config()`; `ServerConfig.defaults()` remains for a caller
  with no server at all, such as a parser run outside any server.
- Self-reclaiming idle pass: `com.beeico.httpserver.idleReclaim.enabled` (default `true`)
  switches the pass on and `com.beeico.httpserver.idleReclaim.quietDuration` (default 300s)
  is how long a server must stay quiet before it runs. It is armed by the last
  connection closing and by a cleaner pass
  that found nothing in flight, and cancelled by the next request, so it runs
  once per idle entry and never on a recurring timer. The pass releases state
  that outlives connections: the HPACK first-char case memos
  (`Http2HeaderField.clearCaseCaches()`, bounded but previously never released)
  and every registered handler implementing the new `Reclaimable` SPI.
  `ProxyHandler` implements it, which closes a real leak: pooled upstream
  sockets were only expired inside `acquire()`, so a target that stopped
  receiving traffic kept its sockets - and their descriptors - for the life of
  the process. `ServerListener.idleQueued` / `idleReclaimed(IdleReclaimReport)`
  report the outcome (`ProxyIdleSweepTest`, `HeaderCaseCacheTest`,
  `IdleReclaimTest`).
- The same pass can hand the freed memory back to the operating system, off by
  default: `com.beeico.httpserver.idleReclaim.gcEnabled` (`false`) is the switch,
  `com.beeico.httpserver.idleReclaim.gcPauseDuration` (`500ms`) is the pause
  ceiling the pass may pay for one explicit collection when it is on, and
  `com.beeico.httpserver.idleReclaim.minReturnSize` (`64mb`) is how much
  committed heap has to have grown since the pass last settled it before that
  pause is worth asking for - the figure a 256MB heap can never reach and a
  several-gigabyte heap should not settle for. `IdleHeapReclaim` drives
  G1 only, re-reads the server's idle state immediately before asking (the memo
  clear and the handler sweeps run in between and cost time), and gives up for the
  whole process the first time the request is
  swallowed (`-XX:+DisableExplicitGC`) or the measured pause overruns the budget.
  It needs nothing beyond `java.management`, so it works on a `java.se` runtime
  image; `module-info` declares that one `requires`. The outcome is the `heap`
  component of `IdleReclaimReport` (`IdleHeapReclaimTest`, `IdleReclaimTest`).
- Opt-in websocket Origin policy (RFC 6455 10.2):
  `com.beeico.httpserver.webSocket.allowedOrigins` (comma separated, case folded,
  `*` accepts any origin that is present) answers a handshake from an unlisted
  origin with 403 instead of 101, and
  `com.beeico.httpserver.webSocket.originPolicy` - `ignore` (the default, which
  upgrades every origin and never reads the list), `requireMatch`, which also
  refuses a handshake that carries no Origin header, or `requireMatchOrMissing`,
  which admits an absent Origin as the non-browser client it is - says how strictly
  that list is applied. Writing the list while the policy stays `ignore` is refused:
  it is config that cannot take effect (`WebSocketOriginPolicyTest`).
- Four enable switches so "is this on" is a boolean and never a magic number:
  `com.beeico.httpserver.idleReclaim.enabled` (`true`),
  `com.beeico.httpserver.idleReclaim.gcEnabled` (`false`),
  `com.beeico.httpserver.http2.autoTuneEnabled` (`true`) and
  `com.beeico.httpserver.http2.pingEnabled` (`true`). Each one replaces a
  value that used to double as an off switch - a quiet window of 0, a pause
  budget of 0, a window cap of 0, a ping interval of -1 - so the interval can now
  carry only a real interval.
- `ServerConfig.validate()` collects every `com.beeico.httpserver.*` value the
  snapshot refused to silently repair and names them all in one
  `IllegalStateException`; `ServerImpl`'s constructor calls it, so a stale or
  mistyped deployment fails when the server is built instead of quietly running on
  defaults. Each refusal prints the full dotted key, what the value was, why it was
  rejected and the guidance that fixes it: accepted units, the legal range, the
  default and what the setting is for - plus, for a child behind a disabled switch,
  the switch to flip and its on value, and for a name no key answers to the nearest registered
  key it probably meant plus a pointer to `ServerConfig.describe()`. A key that was never written
  takes its declared default and nothing else: there is no path where a written value is repaired,
  rounded, or accepted and then ignored.
  Validation covers five layers a per-key range check cannot see on its own:
  unit-against-suffix, hard and functional ranges, contradicting pairs written
  together, a value set behind a switch that turns the feature off, and a key nobody
  reads. Parsing itself still never throws - an uncaught throw inside the static
  `DEFAULT` initializer used to become `ExceptionInInitializerError` and take the
  whole JVM down - every refusal is recorded instead
  (`ServerConfigHardeningTest`). `ServerConfigNamingTest` guards the naming from the
  `ConfigKey` registry, so a new key is covered the moment it is declared: a leaf
  whose suffix contradicts its kind, a key that spells its unit in its name again, a
  negative-form `Enabled`, an accessor that does not match the collapsed path, an
  `int` accessor over an unbounded key, a gate that names nothing, and a suffix whose
  validator does not actually refuse the wrong unit family all fail the build.

- the `ProxyHandler` upstream bounds are settings: `proxy.connectTimeout` (`30s`),
  `proxy.upstreamResponseTimeout` (`60s`), `proxy.tunnelSilenceDuration` (`30s`),
  `proxy.maxIdlePerHostCount` (`8`), `proxy.maxIdleHostCount` (`64`),
  `proxy.idleRetentionDuration` (`30s`) and `proxy.maxHeaderBlockSize` (`256kb`). Every default is the
  constant it replaces, so an unconfigured proxy behaves exactly as before; what changes is that two
  servers mounting one `ProxyHandler` now bound their own forwards and sweeps, and a test shrinks a
  bound by configuring its own server instead of writing a static field. The proxy copy buffers read
  the same `connection.bufferSize` as the rest of the connection layer, so the forward no longer keeps
  a second, unrelated buffer size.

- two waits that lived as private constants are per-server settings:
  `connection.drainTimeout` (`1s`) bounds how long draining an unread request body waits for
  straggling bytes before the connection is given up on, and
  `webSocket.closeHandshakeTimeout` (`10s`) is how long a peer is given to echo a Close frame before
  the socket is torn down. RFC 6455 8.1 deliberately leaves that second number to the endpoint, which
  is an argument for it being a setting, not for it being one constant shared by every server in the
  JVM - a silent peer used to hold its socket, and the watchdog slot behind it, for ten seconds no
  matter what the server was otherwise configured to do.

### Removed
- `ServerConfig`'s 30 process-wide key accessors (`ServerConfig.requestMaxHeaderCount()` and the
  rest). A static read answers "which server's setting?" with "whichever one started first", which is
  the defect behind three shipped bugs on this branch; every key is now reached through the server it
  belongs to. `defaults()`, `from()`, `describe()` and `schema()` are the only remaining statics, and
  none of them returns a single setting.
- the superseded property-name table (`ConfigKey.legacy`, its builder, and the lookup that fed the
  refusal message). This branch keeps no mapping from a pre-rename spelling to a current key, so an
  old name is not translated or hinted at as a rename - it is an unread key, refused at startup like
  any other, and the refusal sends the operator to the key list. The rename map was a second source
  of truth for names nothing reads (`ServerConfigNamingTest.noKeyKeepsAnEarlierSpelling`).
- JDK-compatibility leftovers: `AccessController` wrapper, `jdk.httpserver.connection.maxCount`
  property (renamed to `com.beeico.httpserver.connection.maxCount`), JDK logger names,
  jtreg `@modules` metadata, the compile-only `test_mains` corpus, and the
  built-in `/__stats` / `/__debug` endpoints with their `ServerStats` /
  `Http2Stats` counter chains.
- Public entry points now go through `ServerBuilder` only: `ServerFactory`,
  `HttpServer.create(...)`, `HttpsServer.create(...)`, mutable
  `HttpContext.getFilters()` and the `HttpsParameters` per-item setter/getter
  family are gone.
- Legacy aliases: `ResponseBody.of(...)`, `ResponseBody.chunked()`,
  `Middleware`, and `HttpExchange.getRequestTarget()`.
- The last deprecated exchange API: `HttpExchange.getRequestURI()` and the
  String-keyed `getAttribute` / `setAttribute` pair. Those methods wrote into
  the *context* attribute map, so a value set by one exchange was visible to
  every other exchange on the same context. Use `getRequestPath()` /
  `getRequestRawPath()` / `getRequestQuery()` or `target()` for the URI, and
  the typed exchange-scoped `getAttribute(AttributeKey)` /
  `setAttribute(AttributeKey, T)` / `attributes()` store for attributes.
- Tracked `.pyc` / `.iml` build artifacts; CI now triggers for `5.*` branches.

### Changed
- `Reclaimable.reclaimIdle()` takes the config of the server running the pass:
  `reclaimIdle(ServerConfig config)`. The idle pass is a per-server event, so the retention it
  enforces is that server's setting; a handler registered on two servers with different
  `proxy.idleRetentionDuration` values no longer expires by whichever snapshot it read last.

- `HeaderMap` is no longer a `Map`: hot paths use normalized direct accessors
  (`getFirstNormalized`, `setNormalized`, `countNormalized`, `forEachRaw`);
  `AbstractMap` views, `compute/merge/replace` and `Map.Entry` allocation are gone.
- Package root renamed from `robaho.net.httpserver` to `com.beeico.httpserver`;
  the JPMS module and all `robaho.net.httpserver.*` system properties were
  renamed to `com.beeico.httpserver` / `com.beeico.httpserver.*`.
- **Breaking:** every `com.beeico.httpserver.*` property key, its `ServerConfig`
  field, its static accessor and its instance getter were renamed onto one grammar:
  a key is `<domain>.<leaf>` in lowerCamelCase (`connection.idleDuration`,
  `request.timeout`, `webSocket.maxFrameSize`), and the leaf ends in the suffix of
  what it measures - `Size`, `Count`, `Timeout`, `Interval`, `Duration`, `Enabled`,
  plus `Policy` and the one list key. The suffix is the validator: it selects the
  value grammar (`16kb`, `30s`, `200`, `true`), the sentinel policy and the range,
  so the unit moved out of the key name and into the value. Both halves are required:
  the domain groups a key with the settings it belongs to, so a bare leaf -
  `virtualThreadEnabled` was the last one - is now refused at startup rather than
  accepted as a process-wide setting, and two leaves that read as "30 seconds" are
  distinguished by their kind rather than by their name: `connection.idleDuration`
  is how long a connection must be quiet before it counts as idle, `connection.cleanerInterval`
  is how often the sweep runs, and `ssl.handshakeTimeout` is when a caller is given up on.
  Flat legacy names
  (`idleInterval`, `bufferBytes`, `maxReqTimeSeconds`, `max_form_bytes`) no longer
  parse and no aliases are kept: an unregistered key is a startup failure naming the
  key it probably meant, not a silent fall back to a default, so every deployment
  must rename its `-D` arguments and `Properties` overrides against the MIGRATION.md
  table. `ConfigKey` is the single registry the parser, the refusal text,
  `ServerConfig.describe()`, `ServerConfig.schema()` and the README table all render
  from, and `ServerConfigNamingTest` fails the build when a declared key does not
  keep its suffix, its accessor or its gate honest.
- The jar now ships the same table as
  `META-INF/spring-configuration-metadata.json`, so an IDE autocompletes every
  `com.beeico.httpserver.*` key with its type, its unit-bearing default and, for a
  policy key, its closed set of choices while `.properties` is being written. No
  Spring dependency is involved - the path is a convention some indexers read - and
  the file is rendered from `ServerConfig.schema()` by a build hook instead of being
  checked in, so it cannot outlive a rename. The hook is an `exec` execution bound to
  `process-classes` running `src/generator/java/ConfigurationMetadata.java` through the JDK's
  single-file source mode: after the main classes exist, before `maven-jar-plugin`
  collects `target/classes`, and outside the test lifecycle, so a jar built with
  `-DskipTests` or `-Dmaven.test.skip` contains it too. The generator itself refuses
  to write a table that is missing a key or a policy's choices.
- **Breaking:** the unlimited sentinel is `-1` everywhere and `0` is a protected
  value. A ceiling key (`connection.maxCount`, `connection.maxIdleCount`,
  `request.maxHeaderBlockSize`, `request.maxBodySize`, `request.timeout`,
  `form.maxParamCount`, `form.maxSize`, `form.maxMultipartFieldSize`,
  `webSocket.maxBufferedSize`, `http2.maxConcurrentStreamCount`) that used to read
  `0` - or any negative - as "no limit" now rejects it at startup; anything below
  `-1` is rejected too, and `-1` itself is only accepted where a ceiling means
  something - writing it to a rate or a working budget (`connection.bufferSize`,
  `connection.idleDuration`, `http2.pingInterval`) is a refusal rather than a
  surprise. Consumers that tested `> 0` / `!= 0` test
  `!= ServerConfig.UNLIMITED` instead. Byte ceilings that a client can push past
  `2GB` (`form.maxSize`, `form.maxMultipartFieldSize`, `webSocket.maxBufferedSize`,
  `webSocket.maxFrameSize`, `webSocket.maxMessageSize`) are now `long`;
  `connection.bufferSize` deliberately stays `int` because every consumer allocates a
  `new byte[]` with it, which is also why every `int`-typed key declares a ceiling at
  `2147483647` - an unbounded size key read as an int would wrap. Hard ranges are
  enforced rather than clamped:
  `connection.bufferSize >= 512b`, `http2.maxFrameSize` within RFC 9113's
  `16384b..16777215b`, `http2.connectionWindowSize >= 65535b`.
- Request headers are ownership-swapped from the parse table into the exchange
  instead of copied per request.
- `Filter.Chain` allocates one cursor per exchange instead of one chain object
  per filter invocation.
- `ServerConfig` is a per-server immutable snapshot built from the
  `com.beeico.httpserver.*` system properties: `ServerConfig.from(Properties)`
  plus `ServerBuilder.config(...)` tune one server without a JVM restart, and
  `ServerConfig.defaults()` remains for context-free helpers.
  `ServerOptions.withConfig(...)` is gone.
- Middleware registration moved to `ServerBuilder.middleware(path, filter)` and
  `HttpContext.addFilter(filter)`; `ServerConfig` moved to the exported `api`
  package, and `com.beeico.httpserver` is no longer exported by the module.
- Authentication uses the sealed `AuthResult` (`Authenticated` / `Retry` /
  `Rejected`) instead of the JDK `Authenticator.Result` family.
- `java.logging` and `java.net.http` module dependencies are gone: JUL call sites
  use `System.Logger`, and `ProxyHandler` forwards with raw sockets.
- `verify-jre25.sh` now asserts no `requires`, `jdeps = java.base`, no SPI,
  no `Main-Class`, and no deleted types before the jlink smoke test; CI runs
  it as a dedicated `JRE25 decoupling gate`.
- Hot request paths no longer allocate `List` views for header lookup:
  `HeaderMap.containsTokenNormalized` / `forEachRawValue` back h1/h2 Connection,
  Transfer-Encoding and Content-Length checks, `bodyWrappers` is lazy, and
  low-level TRACE/DEBUG logs are `isLoggable`-gated.
- h2 request headers decode straight into the validated `HeaderFieldList`
  (no raw-list-plus-copy), trailers reuse the raw scratch, and the idle
  sweeper keeps a bounded min-heap instead of sorting every candidate.
- Hot-path allocation pass: normalized `HeaderMap` accessors replace repeated
  key folding; HPACK encoding/copying use index loops; h2 header fields come
  from a per-connection pool; h1 interns common header names; `ProxyHandler`
  avoids split, temporary collections and case-fold churn.
- Protocol/scheduling pass: h2 connection and stream replenish thresholds are
  cached until the window target grows; ALPN selectors are prebuilt per
  process; `Response` flyweights the fixed status/length shapes; context
  protocol matching no longer allocates a lowercased string.
- Test/build cleanup: the vendored `jdk.test.lib` harness was reduced to three
  local helpers under `com.beeico.httpserver.testutil`; dead test mains, stale
  jtreg headers and the empty `java_default/HttpExchange` source root were
  removed. `AutoCloseableHttpExchange` is now a TestNG regression test.
- FrameParser's FRAME_SIZE_ERROR now reports the raw 9 header bytes hex
  (was an empty message that hid the diagnosis of stream corruption).
- The default h2 keepalive ping interval is `5s` (was 1000ms): each
  idle h2 connection cost ~2-4 syscalls plus a reader wake per second;
  5s cuts that idle traffic 80% while dead-peer detection stays within
  ~10s. Restore the old cadence with
  `-Dcom.beeico.httpserver.http2.pingInterval=1s`; the interval no longer reads a
  non-positive number as "off" - `-Dcom.beeico.httpserver.http2.pingEnabled=false` is.
- Quiet websocket/CONNECT tunnel connections now count toward
  `connection.maxIdleCount` (default 200) once quiet for connection.idleDuration/2:
  their permanent "busy" mark (inRequest stays true for the tunnel's
  lifetime) previously exempted them from the idle cap, making the
  retained population unbounded. Active tunnels (any traffic within
  the window) never count; the deliberate idle-close exemption for
  websockets (a quiet session is legal) is unchanged.

- `com.beeico.httpserver.request.timeout` is parsed as seconds and exposed in milliseconds;
  structural cleanup shares response-body mechanics in `AbstractResponseBody`
  and merges the HTTPS facade into `HttpServerImpl`.

Request acceptance is stricter on every protocol, because a lax server and a
strict proxy in front of it read the same bytes as two different messages:
- h1 requires exactly one `Host` on an HTTP/1.1 request and, for an
  absolute-form target, one that matches the target authority
  (`HostHeaderValidationTest`); `Transfer-Encoding` on a pre-1.1 request is
  rejected instead of being framed by interpretation (`H1HardeningTest`).
- h2 keeps a malformed REQUEST stream-scoped (RST, not GOAWAY) so one hostile
  stream cannot drop every multiplexed stream, rejects a duplicated
  `:authority` and a `:path` that is not origin-form, advertises
  `SETTINGS_ENABLE_PUSH=0`, and answers a client-originated `PUSH_PROMISE`
  with a connection error instead of skipping its undecoded header block
  (which desynced the connection-wide HPACK table).
- the websocket handshake must be an HTTP/1.1 GET, an `upgrade` token split
  across several `Connection` lines is accepted, and a close code outside
  1000-4999 is answered with 1002 rather than written to the wire
  (`WebSocketHandshakeStrictnessTest`, `WebSocketInvalidCloseCodeTest`).
- `AuthFilter` treats an `Authenticator` that returns `null` as a legal
  "no opinion" and continues the chain; the unhandled case previously sent
  zero bytes on a connection that stayed marked reusable.
- `ServerConfig` no longer aborts JVM startup on a malformed numeric
  `-Dcom.beeico.httpserver.*` property: it warns and falls back to the default, and
  a `request.timeout` the cleaner used to read as a live 0 second budget - which
  closed every busy connection per sweep - is now a refused value at build time.

### Fixed
- the `Keep-Alive: timeout=` an HTTP/1.0 keep-alive response advertises is clamped to whole seconds
  the client can act on. It was a bare `int` cast of `connection.idleDuration / 1000`, so the
  sub-second windows the key permits advertised `timeout=0` - hang up now - on a connection the
  server fully intends to keep, and a window past ~68 years wrapped to a negative timeout. A
  millisecond window now reads `timeout=1` and an absurd one saturates at `Integer.MAX_VALUE`, while
  the ordinary `30s` still advertises `30` (`KeepAliveTimeoutHeaderTest`).
- four settings still read the JVM-wide snapshot instead of the server they belong to, so a
  per-server override applied to whichever server happened to start first:
  `ProxyHandler` capped an upstream response by the process-wide `request.maxHeaderCount` (a server
  set to 10 fields forwarded 200), `BufferedWebSocket` built its single static drain executor from
  the process-wide `dispatch.virtualThreadEnabled`, `DataFrameBodyPool` kept one bucket sized from the
  process-wide `http2.maxFrameSize` (any other size never hit the pool, and a size above the
  retention cap retained an oversized array anyway), and `FrameParser` had an overload that bounded
  a frame by that same process-wide value. All three values now come from the connection's own
  `ServerConfig`, the unused overload is gone, and the body pool is bucketed per frame size.
  `ServerConfigNamingTest.noMainCodeReadsTheProcessWideAccessors` fails the build if any main-source
  call outside `ServerConfig` reads a static accessor again
  (`ProxyUpstreamHeaderCapTest`, `BufferedWebSocketTest`, `H2DataFrameBucketTest`, `H2DataInPoolDrainTest`).
- a refused `0` now says how *this* key is switched off, or that it cannot be. The wording was
  shared by every key, so a ceiling was told to blame a switch it does not have and an ungated
  amount was offered `-1`. Bare `0` and unit-bearing `0b` / `0ms` are refused the same way, while
  a key whose role really means zero (`connection.drainSize`, `http2.initialWindowSize`,
  `http2.headerTableSize`, `idleReclaim.minReturnSize`) keeps accepting both.
- a `Switch` reads `true` or `false` and nothing else: `yes`, `on` and `1` are refused as not
  supported instead of quietly becoming `false`.
- `-0` no longer draws the unit-less refusal, which ends by naming the bare sentinels and so reads as
  though `-0` were one character from legal. A negative that is not the unlimited sentinel is refused
  for being negative (`ServerConfigNamingTest.aNegativeIsRefusedForBeingNegative`).
- the generated editor metadata states a real class in `"type"` (`java.lang.String` /
  `java.lang.Boolean`). It used to emit `java.lang.String (unit-bearing value)`, which an indexer
  resolves as a class named nothing, so the row autocompleted without its grammar; the units and the
  range now ride in `"description"`, the field the hover shows
  (`ServerConfigNamingTest.editorMetadataTypesResolveAndUnitBearingRowsSayTheirUnits`).
- the Origin list refuses `none` beside an origin, an empty entry and a trailing comma, because
  each of those reads as "no origins" to one parser and "a broken origin" to another.
- one mistake is reported once. A child sitting behind a gate that was itself refused, or a value
  that was refused at all, no longer also draws a `has no effect while ...` block; a list with two
  bad tokens draws one block naming them (`a,b,,` said it twice), and a pair rule skips a value that
  was refused, so `connection.maxIdleCount=0` no longer reports the default it fell back to as if
  somebody had written it.
- `ConfigKey` checks its own row while the table is being built: a policy with no choices or a
  default outside them, a switch default that is not `true`/`false`, `min` above `max`, a default
  the key would refuse, a gate on a key that does not exist or is not a switch, an off value that
  gate does not accept, a numeric key shipped as `Role.NONE` (whose range no check would ever reach)
  and a non-numeric key shipped with a range all fail the build instead of shipping a table that
  lies to readers.
- rename guidance says what the rename alone cannot. `http2AutoTuneMaxWindow` is an alias of
  `http2.autoTuneMaxWindowSize` again - it held bytes, and `0` meant off - and the inverted keys
  (`http2DisableFlushDelay`, `http2DisablePreRenderedInline`, `websocketAllowMissingOrigin`) print
  the spelling that reproduces the old behaviour. `render()` spells zero as `0b` / `0ms` so a bound
  a reader is shown is a value the same key accepts.
- `ServerConfigNamingTest` and `ServerConfigHardeningTest` now fail on a refusal that names a
  switch the row lacks, on a default its own key rejects, on a unit-less bound, on a `@link` that
  targets a key path rather than an accessor, and on a zero rejected only because a gate is off.
- h1 `Connection: close` and rejected requests no longer skip the pre-close
  input drain when the request still has unread body bytes in flight: closing
  over queued data sends RST, which purges the response the client had not
  read yet (RFC 9112 9.6).
- the h2 keepalive ping takes the connection write lock with `tryLock` and
  skips a busy connection: one Timer thread serves every h2 connection, so a
  stalled frame writer used to park the whole keepalive loop.
- `request.timeout` on h2 now also measures each stream's own age. The connection
  activity clock moves with every frame, so a peer that kept sending PINGs (or
  window updates) while one stream sat parked in a handler held that stream, the
  connection and its worker alive past the limit indefinitely
  (`H2StreamMaxReqTimeTest`).
- `ProxyHandler` bounds an upstream response header block at 256KB and at this
  server's own `request.maxHeaderCount` field count. A single header LINE was capped at
  16KB and nothing else, so an endless sequence of legal-sized lines allocated
  as much as the origin liked before the body started
  (`ProxyUpstreamHeaderCapTest`).
- a sendfile transfer to a client that stopped reading is bounded by the idle
  interval instead of parking in the `transferTo` loop forever, and transferred
  progress stamps the connection activity clock that the bypass left stale, so
  the idle budget can actually see the transfer.
- graceful `stop(Duration)` keeps dispatching through the drain window. The
  executor was shut down BEFORE the wait, and every h2 stream dispatches
  through it: a stream opened during the drain threw
  `RejectedExecutionException` into its connection's reader loop and tore down
  every other in-flight stream on that connection.
- `ProxyHandler` replays an idempotent request when a pooled upstream socket
  was closed by the far end; the replay branch caught `EOFException` while the
  status-line reader throws plain `IOException`, so it was unreachable.
- a websocket `close()` that arrives between the 101 and the read loop (session
  cap, revoked auth) is no longer dropped: the refused session came up `OPEN`
  with no `onClose` and an undrained receive task.
- `LeftOverInputStream` allocates its drain buffer lazily. Bodyless and
  fully-consumed requests no longer allocate a 16KB `byte[]` per exchange;
  JFR attributed 1.66GB/10s of request-thread `byte[]` allocation to that
  constructor before the fix.
- `Response` flyweights no longer suppress the `sendResponseHeaders` WARNING
  for an illegal `contentLen` with 101/204/304; the warning now checks the
  caller-supplied length before normalization.
- `ProxyHandler` re-frames chunked request bodies for the upstream, supports
  HTTPS origins through a settable `sslSocketFactory()`, and documents that
  upstream response trailers are not promoted into response headers.
- h2 stream-window credit is released at the PARSE site (was: accumulated
  on the handler thread and flushed at half the initial window): a
  window-cycling client no longer pays a park/wake round trip per window
  boundary. In virtualized/container environments, single-stream upload
  throughput 14 -> 42 rps (3x). Host behavior is unchanged (it was already
  at the wake-chain floor).
- WebSocket echo double-masking: the wire fact (client-masked) was confused
  with the write state, so an echo handler re-masked what it received. A
  copy-constructor now propagates the wire fact.
- Frame-flag table aliasing: the flags bitset mapped PRIORITY onto ACK, so
  a truncated PRIORITY-HEADERS test expected the wrong error code. The
  table is now indexed by the full 7-bit flag space.
- both documented h1 sendfile entry points - `extras.Sendfile.serve(...)` and
  `responseBody().sendFile(...)` - put a `Content-Length` on the wire and then
  sent zero bytes. The kernel transfer runs from the response body's close and
  h1 has no framework-side exchange close, so `sendFile` (which owns the whole
  body) now closes it on both protocols; h2 was unaffected because its stream
  close happens in the dispatch finally. This also made the h1 stall and
  short-file guards reachable for the first time (`SendfileStallTest`).
- `NoSyncBufferedInputStream.close()` now clears the delegate reference it
  inherits from `FilterInputStream` (whose `close()` is a bare `in.close()`).
  The stream's own `available()` already documented a post-close `IOException`,
  but the field stayed non-null, so a stream with buffered bytes kept reporting
  a stale pending count instead - the branch was unreachable dead contract. The
  clear runs after the delegate close: `read(byte[],int,int)` probes the
  delegate's `available()` to decide whether to return buffered bytes, and
  publishing the null first turned that probe into a throw that killed an h2
  connection mid-read (`NoSyncBufferedInputStreamTest`).
- a server bound to an ephemeral port on a wildcard address can no longer end up
  owning nothing. On the dual-stack socket stack the bind succeeds even when
  another process already listens on `127.0.0.1` with the same port number, and
  the more specific IPv4 binding is what receives loopback connections: the
  server accepts nothing and `bind()` reports no error. Because the allocator
  hands out consecutive numbers and the resident IDE/agent listeners sit inside
  the ephemeral range, this lands on real deployments and on the suite itself
  (measured: a plain bind hit a shadowed port whenever the cursor was inside one,
  a guarded bind returned zero unusable ports over 60 binds at 40% shadow
  density). An OS-chosen port is now checked against the loopback address and
  re-picked while it is shared; a caller-named port is kept, since there is no
  other port to move to, and only reported. When a kernel folds IPv4 into the
  wildcard bind the check would reject every port, so a bind that frees its
  address on release turns the check off for the JVM
  (`LoopbackOwnershipTest`).

### Performance
- h1 bulk64k +15% (writev: header + direct body chunk in one gathering
  write; partial writes drain with park-retry backoff).
- Per-request allocation 2.7KB -> ~1KB on the h1 path; GC pauses per
  million requests 32 -> 27.
- Measured vs main 2.x and vs JDK 25's own HttpServer (8-core macOS,
  256MB heap, 2-minute warmup, wrk t4/c64): h1 bulk64k +15%,
  GC pause count -64% vs JDK, h2 sequential +15% in containers, and
  the flow-control fix above. Loopback h1 RPS is at the platform floor
  (94-97% of a no-parse raw socket server, measured).
- The response-head scratch, the frame-header scratch, and the HPACK
  name intern (bounded 256) eliminate the remaining per-request
  allocations on the keep-alive path.
- Multipart part data is copied in 16KB blocks with boundary carry/pushback
  (9MB upload: ~32 -> ~100-117 rps).
- `ProxyHandler` pools upstream keep-alive connections, batches the request
  head into one write, and forwards Content-Length (3815 -> ~9500 rps).
- h1 chunked writes of 64KB or more emit one chunk and reach the direct
  write path (384 -> ~1200 rps for 1MB responses).
- The default executor starts its virtual threads directly instead of through
  `Executors.newThreadPerTaskExecutor`: the JDK keeps every live thread in a map
  only so `shutdownNow`/`awaitTermination` can reach them, and `stop()` needs
  neither. HTTP/2 CPU per request drops 11% (4 connections x 16 lanes) and 17%
  (8 x 32); h1 is unchanged because it submits per connection
  (`DefaultExecutorTest`).

### Internal
- Structural diet: ServerImpl 1662 -> 1113 -> 877 lines and ExchangeImpl
  884 -> 772 -> 744. `Http2ConnectionHandler` (the whole h2 connection loop plus
  stream dispatch, previously a nested class of ServerImpl) and
  `Http1ResponseHead` (status-line / digit-string caches, ISO-8859-1 encoding
  and the response-splitting validation pass) are now separate classes; the h2
  exchange reads the shared caches from `Http1ResponseHead` instead of reaching
  into the h1 exchange. Dispatcher,
  Http1ConnectionHandler, ConnectionCleanerTask, and the stats/debug
  handlers are now separate classes; HttpConnection's volatile
  lifecycle state is written only through named methods
  (beginRequest/endRequest/attachHttp2/handOffStreams/
  peerIsDoneSending/markDraining/clearDraining/setHeaderScratch).
- Hot-path TRACE loggers gated by isLoggable checks (zero allocation
  at disabled levels); per-request lambda captures removed from the
  R1 logging sites.
- h2c tests build their own cleartext-h2 server (`TestServers.createH2c` /
  `TestServers.h2cProperties`) instead of skipping on a JVM property, so an
  overridden surefire `argLine` can no longer shrink the h2 suite to silent
  skips. One such ungated test (`RequestBodyCapTest`) surfaced immediately.
- `testutil.Await` polls an observable state where one exists in place of a
  fixed sleep; sleeps that simulate latency (slow upstream, drip-fed body,
  blocked writer) are the scenario and stay.
- direct unit coverage for the internal structures that request traffic never
  exercises: `OpenAddressMapTest` (tombstone revival accounting, forced-hash
  collision chains, resize under tombstones), `HeaderMapTableTest` (the slot
  walk the multi-pass response-head assembly depends on), `BloomSetTest` (the
  mask-piercing probe and the empty set), `GatheringByteChannelSliceTest`
  (activity stamped on progress only, `close()` stays inert),
  `CachedClockTest` (no mixed Date generations across a second boundary) and
  `NoSyncBufferedInputStreamTest` (zero-copy versus accumulated line views, the
  safe-point shrinks, the partial-line busy flag).
- `OpenAddressMap` gained the capacity floor `HeaderMapTable` already had: a
  zero-capacity table - reachable from `BloomSet.of()` with no values - produced
  mask `-1` and indexed out of bounds on the first probe.
- the PMD gate parsed at the plugin's own language floor (this pom sets
  `maven.compiler.source`, never `maven.compiler.target`, which is what
  `targetJdk` defaults to), so six files were silently dropped from analysis:
  every one that uses record patterns or flexible constructor bodies. The
  plugin now pins `targetJdk` 25 and every source is analyzed (measured: four
  files unparseable at level 21, zero at 25).
- `H2Client.awaitResponse` bounds its socket read by the caller's own timeout
  instead of the connection's fixed 10s: a test asking for 30s was cut off after
  10s of silence and reported a merely slow response as a stall (the wall-clock
  deadline it also checks could never win the race).
- the last `/__debug` leftovers are gone: `HttpConnection.debug()`,
  `Http2Connection.debug()` and `Http2Stream.debug()` had no caller once the
  endpoint and its counter chain were removed (the stream dump even carried a
  null guard "so the /debug dump" would not abort).

## [2.0.0] - frozen (historical)

> Frozen historical record. The notes below are preserved verbatim for
> traceability; they are no longer maintained or edited. Current changes
> belong to the 5.0.0 section above.

A JDK 25-focused major release: virtual-thread hardening, an HTTP/2
overhaul (8 protocol defects fixed), large allocation/GC reductions, and
an API cleanup (see MIGRATION.md for the 1.x → 2.0 class renames).

### Added
- HTTP/2 over TLS via ALPN negotiation (`com.beeico.httpserver.http2.overSslEnabled`),
  and h2c prior-knowledge support (`http2.overPlaintextEnabled`).
- Opt-in request body cap `request.maxBodySize`, enforced on four paths
  (h1/h2 × declared/incremental) with per-path semantics (413 response,
  connection kill, or RST ENHANCE_YOUR_CALM).
- Request validation hardening: header name TCHAR validation, obs-fold
  handling, request-line/header-line caps, and a total header-block budget
  (`request.maxHeaderBlockSize`).
- Configurable h2 keepalive ping interval (`http2.pingInterval`,
  `<= 0` disables).
- `/__debug` now returns the connection/stream dump as the response body.
- CI (GitHub Actions, JDK 25), multi-stage Dockerfile (JDK 25), Maven
  enforcer (requireJavaVersion 25), THIRD-PARTY-NOTICES.
- Test suite grown to 240 tests, including: h2-over-TLS ALPN (negotiation,
  fallback, multiplexing), h1 chunked trailer coverage, four-path request
  body cap assertions, full-size DATA frame pool round-trip, and the
  pre-existing h2 compliance/regression suites.

### Changed
- **`ProxyHandler.authorizeConnect` now DENIES CONNECT by default** (403);
  1.x allowed every target. Override `authorizeConnect` to restore
  per-target policy.
- url-encoded form parsing enforces a **10MB default body cap**
  (`form.maxSize`, configurable); query-string keys are percent-decoded
  before grouping; malformed escapes throw the declared
  `UnsupportedEncodingException` instead of an unchecked IAE.
- test_mains (the standalone regression programs) are **compile-only** in
  the Maven build - main's gradle pipeline executed them at publish time;
  run individual mains with
  `java -cp target/classes:target/test-classes <ClassName>`.
- **Build moved from Gradle to Maven**; target is now JDK 25
  (`--release 25`). ScopedValue (JEP 506) and compact object headers
  (JEP 450, exercised in the test JVM) are available.
- 18 classes renamed for intent-revealing names (ContentEncoding -> ContentTypeCharset, Attributes -> AttributeKeys, Code -> HttpStatus, ActivityTimer -> CachedClock, ...) and dead public API removed
  (see MIGRATION.md for the complete mapping).
- API surface narrowed: buffer/data-structure internals moved to the
  non-exported `internal` packages, the HTTP/2 engine moved to
  `http2.internal` (the exported http2 package keeps only
  Http2Stats/Http2ErrorCode/Http2Exception), and the implementation
  classes HttpConnection/Http2ExchangeImpl/HttpServerImpl/HttpsServerImpl
  became package-private. every exported package now carries a
  package-info declaring what is API.
- javadoc completed for the exported API surface (ServerConfig getters
  document their -D property, default and semantics); doclint tightened
  to missing,syntax,reference to keep it that way.
- h2 responses now carry a `Date` header (h1/h2 parity, RFC 9110 6.5.1).
- `jdk.httpserver.connection.maxCount` was the 2.x connection-limit property
  (JDK-compatible name); 5.0 uses `com.beeico.httpserver.connection.maxCount`.
  `connection.cleanerInterval` default is 10000ms.
- Pipelined HTTP/1.1 responses are coalesced: the flush is deferred until
  the request input drains (5× pipelined throughput, with a pre-read
  flush hook as the safety net).
- Protocol-specific TCP_NODELAY: h1 on by default, h2 off by default
  (`connection.tcpNoDelayEnabled` / `http2.tcpNoDelayEnabled`).

### Fixed
- 8 HTTP/2 protocol defects: stream-window flow-control deadlock,
  RST_STREAM escalating to connection teardown, connection-window
  overflow hot spin, HPACK dynamic-table desync on rejected streams,
  CONTINUATION/trailer races, window-credit loss on padded uploads,
  response write split at close(), and the connection wedge when a
  trailer block completes after stream close.
- Request smuggling vectors: the exception path no longer skips the
  request-body EOF guard; `InputStream.skip` goes through HTTP framing.
- WebSocket: double-close deadlock, bounded send queue (frame count AND
  byte cap), quiet close on RST.
- h2 upload flow control: window replenishment happens before a
  whole-frame client can stall (dead-zone fix).

### Performance
- Per-request allocation reduced 18.9KB → 2.7KB; GC pauses per million
  requests 150 → 32 (below JDK 25's own HttpServer at 51).
- Full-size DATA frame bodies are pooled (`DataFrameBodyPool`): h2 upload
  `byte[]` allocation -85%.
- Idle connections shrink their buffers between requests (input, output,
  response-head scratch, h2 stream pool): ~16.8KB saved per idle
  connection vs 1.x.
- Status-line cache without boxing, single-byte write scratch, reusable
  header-assembly scratch, bulk line reader for the header parser.
- The h2 keepalive ping task is scheduled lazily (attached on the first
  h2 connection, detached on the last disconnect) and its timer thread is
  created only on first h2 use: idle servers stop waking once a second to
  ping an empty registry (~6ms/min measured idle CPU).
- Request headers are materialized lazily (LazyRequestHeaders): the
  per-request copy into a JDK Headers (HashMap table + node + ArrayList
  per header, ~28% of the benchmark allocation profile) is skipped for
  handlers that never read request headers; a view handed out but
  unread is force-copied when the parse table is cleared for the next
  request, so a reference retained past response completion still sees
  its own request's headers. Views never handed to the handler (never
  exposed via getRequestHeaders) cannot be retained, so even the
  clear-time snapshot is skipped for them.
- h1 response headers (rspHdrs) are an OptimizedHeaders too: the
  per-response HashMap table/Node/LinkedList allocations of the JDK
  Headers are gone (h2 already used OptimizedHeaders). the JDK-derived
  HeadersTest contract is preserved - it reflectively swaps the parent
  Headers' map field with impossible states (null keys, [null] values),
  which only --add-opens test JVMs permit; optimized send paths merge
  any swapped entries out (behind a static final reflection check that
  production JIT compiles to nothing) and reproduce the JDK's loud
  NPE/validation failures. get() on a single-valued header returns a
  live view (mutating it writes through) matching the JDK's mutable
  LinkedList contract. Measured 10-header requests: 3.63KB -> 2.07KB
  allocated per request (-43% across the header-path series), 33.6k
  rps with p99 7.99ms.
- The request parser feeds the header table through addNormalized: the
  parser builds keys in normalized shape while validating TCHAR, so the
  redundant per-header normalize scan is skipped (strictly less work;
  +0.3% rps measured, within run noise).
- Response header names are pre-encoded per connection: a bounded
  (64-entry) name->bytes table turns writeHeaderLine's per-char
  writeAscii loop into one arraycopy for every name a keep-alive
  connection re-emits (same family as the status-line/digit/Date
  caches). byte-identical output (writeAscii is a pure function);
  benefit scales with response header count (~0.3-0.5% at realistic
  6-8 header responses; h2 needs nothing - HPACK already interns names).
- Multi-valued response headers (Set-Cookie et al.) are written with
  indexed loops instead of enhanced-for: the validation, counting and
  write passes each used to allocate an Iterator per multi-valued
  header per response. (the ArrayList$Itr entries in the earlier
  profiles turned out to be the JFR sampler's own periodic-event
  allocations, not the server's - robaho's write path now shows zero
  iterator allocations under a multi-value-header load.)
- The h2 header-decode loop feeds its per-stream table through
  addNormalized as well: HPACK fields carry an already-normalized name,
  so add()'s rescan is skipped (mirrors the h1 parser fast path). the
  h2 request-header path itself needs no lazy view - each stream owns a
  fresh table that IS the API object, so there is no copy to skip.
- The chunked-response staging buffer is borrowed from the connection
  and returned at close() instead of a fresh 4KB byte[] per chunked
  response - it was the single largest per-response allocation site
  (~90% of the profile's byte[] samples under a Set-Cookie-style
  workload). a pipelined concurrent chunked exchange that cannot borrow
  falls back to a private allocation. byte[] allocation samples under
  the same load: 9426 -> 2212.
- normalize()'s fix path (mixed-case names like "Set-Cookie" on every
  set/add) folds in a single pass into one byte[] + String instead of
  the old toUpperCase+substring+toLowerCase+concat chain of 4-5
  intermediate objects, with the full CR/LF tail validation in the same
  pass; non-latin1 names keep the general unicode-aware fold. 2212 ->
  1798 samples, and the remaining ones are the fold's single inherent
  allocation.
- README gained a measured deployment-recipes section: compact object
  headers, G1PeriodicGCInterval idle-uncommit (validated live: periodic
  collection fires ~30s into idle, committed shrinks to the -Xms floor),
  generational ZGC (throughput parity -0.6%, zero measurable pauses),
  AOT cache cold-start recipe (~150ms -> ~111ms, -25%), and the
  platform-thread executor option for h1-heavy low-connection workloads
  (measured -32% server CPU at equal throughput).
- OpenAddressMap is backed by flat parallel key/value arrays (HPPC
  style): no per-entry object at all - the four consumers
  (OptimizedHeaders, the per-connection parse table, HeaderFieldList,
  BloomSet) dropped every OpenAddressMap Entry allocation, and value
  consumers scan a contiguous values region. Tombstone semantics are
  unchanged. Measured combined with the lazy view: 10-header requests
  3.63KB -> 3.34KB allocated per request, and the gain grows with
  header count.
- CachedClock has no background timer anymore: the Date header snapshot
  is refreshed on demand from the response path (one format per second at
  most under load, zero while idle), and the per-second staleness of the
  old 750ms tick (~1.75s worst case) improves to ~1s.
- The connection-cleaner task is scheduled lazily too (attached on the
  first accepted connection, detached on the last close, timer thread
  created only on first use): a fully idle server now has zero
  self-initiated periodic wakeups. Idle/timeout bookkeeping
  (lastActivityTime, drainingAt) reads System.currentTimeMillis()
  directly - it must advance while nothing is being served, and comparing
  against a demand-driven cache would misjudge connection idle age.
- Measured vs JDK 25 HttpServer: CPU -23%, sequential +11%, pipelined
  5×, header parsing 2-3×; idle memory parity.

## [1.x]
See the git history for the 1.x maintenance line.
