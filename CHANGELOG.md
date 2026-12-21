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
  with no server at all - a parser run outside any server, and the `ServerBuilder` field before a
  config is bound.
- Self-reclaiming idle pass: `beeico.bixi.idleReclaim.enabled` (default `true`)
  switches the pass on and `beeico.bixi.idleReclaim.quietDuration` (default 300s)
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
  default: `beeico.bixi.idleReclaim.gcEnabled` (`false`) is the switch,
  `beeico.bixi.idleReclaim.gcPauseDuration` (`500ms`) is the pause
  ceiling the pass may pay for one explicit collection when it is on, and
  `beeico.bixi.idleReclaim.minReturnSize` (`64mb`) is how much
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
  `beeico.bixi.webSocket.allowedOrigins` (comma separated, case folded,
  `*` accepts any origin that is present) answers a handshake from an unlisted
  origin with 403 instead of 101, and
  `beeico.bixi.webSocket.originPolicy` - `ignore` (the default, which
  upgrades every origin and never reads the list), `requireMatch`, which also
  refuses a handshake that carries no Origin header, or `requireMatchOrMissing`,
  which admits an absent Origin as the non-browser client it is - says how strictly
  that list is applied. Writing the list while the policy stays `ignore` is refused:
  it is config that cannot take effect (`WebSocketOriginPolicyTest`).
- Two enable switches, where a boolean is the only honest spelling of "is this on":
  `beeico.bixi.idleReclaim.enabled` (`true`) and
  `beeico.bixi.idleReclaim.gcEnabled` (`false`). Each replaces a value that used to double
  as an off switch - a quiet window of 0, a pause budget of 0 - so those keys now carry only a real
  duration. Where the quantity itself has an honest off point the value stays the switch instead:
  `http2.pingInterval=-1` sends no PING and `http2.autoTuneMaxWindowSize=0b` never grows a window,
  so neither feature has a second key that can contradict the first.
- `ServerConfig.validate()` collects every `beeico.bixi.*` value the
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
  bound by configuring its own server instead of writing a static field. `proxy.tcpNoDelayEnabled`
  (`true`) is the same treatment for the socket option dialed on an upstream connection: on the pooled
  forward the default is the constant it replaces, so nothing changes, while the CONNECT tunnel is the one
  place a proxy behaves differently in 5.0 - it built a socket that never asked for TCP_NODELAY, so its
  small writes waited an acknowledgement, and it now dials with the same option the forward uses. The
  tunnel shares the factory hook the assertion reads the option back through. The proxy copy buffers read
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
- `ServerConfig`'s process-wide key accessors, one per registered key.
  A static read answers "which server's setting?" with "whichever one started first", which is
  the defect behind three shipped bugs on this branch; every key is now reached through the server it
  belongs to. `defaults()`, `from()`, `describe()` and `schema()` are the only remaining statics, and
  none of them returns a single setting.
- the superseded property-name table (`ConfigKey.legacy`, its builder, and the lookup that fed the
  refusal message). This branch keeps no mapping from a pre-rename spelling to a current key, so an
  old name is not translated or hinted at as a rename - it is an unread key, refused at startup like
  any other, and the refusal sends the operator to the key list. The rename map was a second source
  of truth for names nothing reads (`ServerConfigNamingTest.noKeyKeepsAnEarlierSpelling`).
- JDK-compatibility leftovers: `AccessController` wrapper, `jdk.httpserver.connection.maxCount`
  property (renamed to `beeico.bixi.connection.maxCount`), JDK logger names,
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
- `http2.initialWindowSize=0` is refused at startup instead of deadlocking every request body: the
  advertised window is the only stream credit the replenisher ever grants (auto-tune doubles 0 to 0),
  so the row lost its zero-is-a-setting role and the README dictionary carries the new `1b` floor
  (`ServerConfigHardeningTest`).
- `Reclaimable.reclaimIdle()` takes the config of the server running the pass:
  `reclaimIdle(ServerConfig config)`. The idle pass is a per-server event, so the retention it
  enforces is that server's setting; a handler registered on two servers with different
  `proxy.idleRetentionDuration` values no longer expires by whichever snapshot it read last.

- Five limits that lived as unreadable constants are registry rows now, each keeping the value it
  hardcoded so nothing changes for a deployment that never mentions them:
  `webSocket.maxPendingFrameCount` (1024) bounds the `BufferedWebSocket` send queue beside
  `webSocket.maxBufferedSize` — the byte cap alone still let a stalled consumer retain one frame object
  per slot — `webSocket.drainTimeout` (6s) bounds how long `close()` waits for that drain task,
  `form.maxPartHeaderLineSize` (64kb) bounds one multipart part header line,
  `form.maxPartHeaderCount` (100) bounds how many of those lines one part may carry — the two halves of
  the same flood, a long line and many short ones — and `form.maxTrackedFileCount` (10000) bounds the
  parser's exit-cleanup registry. Multipart's read block
  and pushback buffer also follow `connection.bufferSize` (16kb, the size the parser used), which is
  what that key's meaning line already claimed. The wait a connection already closing pays for the
  bytes it was promised is deliberately *not* a key: it stays a fixed 250ms, recorded as a note on
  `connection.drainTimeout`. `ServerConfigNamingTest` now pins the registry's row count, so a new key
  cannot land without its README row.

- **Breaking:** `HttpExchange.config()` is abstract. It was a `default` returning
  `ServerConfig.defaults()`, so an exchange implementation that forgot to override it answered with
  whichever server started first - the same process-wide view this release removed from
  `ServerConfig`. Every implementation now names the server its exchange belongs to; the built-in
  ones already did, so only third-party adapters and test doubles need the one method.
- A sentinel is bare or it is not a sentinel: `request.maxBodySize=-1kb` and
  `connection.idleDuration=-1ms` used to scale onto the sentinel and be accepted as "no ceiling",
  which is a value nobody wrote on purpose. `-1` is read only as the whole token, on the keys whose
  role makes it mean no ceiling; a unit-bearing negative is a grammar error and says so.
- `http2.maxHeaderBlockSize` changed role from a ceiling to a budget. The accumulated header block is
  compared against it directly, so the `-1` its old role advertised as "no limit" rejected every
  HEADERS frame on every stream, and `0` did the same. Both spellings are now refused at
  `ServerBuilder.build()`, and the key that genuinely disables its check on a non-positive value,
  `http2.maxHeaderListSize`, keeps the ceiling role.

- `HeaderMap` is no longer a `Map`: hot paths use normalized direct accessors
  (`getFirstNormalized`, `setNormalized`, `countNormalized`, `forEachRaw`);
  `AbstractMap` views, `compute/merge/replace` and `Map.Entry` allocation are gone.
- Package root and JPMS module are `com.beeico.bixi`; the Maven coordinates, and therefore the jar
  name, are `com.beeico:beeico-bixi-server`. The system property prefix is the package without its
  reverse-DNS head, `beeico.bixi.`: the key an operator types and the package a developer imports
  are one name read from two sides, and the product word lives in the artifact name instead of in
  all 58 keys. `ConfigKey.PREFIX` is the single place the prefix is spelled.
- **Breaking:** every `beeico.bixi.*` property key, its `ServerConfig`
  field and its instance getter were renamed onto one grammar:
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
  Flat one-word names and unit-bearing keys
  (`...Millis`, `...Bytes`) no longer parse and no aliases are kept: a key under the
  prefix that nothing registers is a startup failure naming the key it probably
  meant, not a silent fall back to a default, so every deployment writes its `-D`
  arguments and `Properties` overrides against the README key table.
  `ConfigKey` is the single registry the parser, the refusal text,
  `ServerConfig.describe()`, `ServerConfig.schema()` and the README table all render
  from. The grammar is enforced where a key is declared, not beside it: a row whose leaf
  does not end in its kind's suffix, or that spells a unit in its name, fails
  `ConfigKey`'s own static check and never becomes readable, while
  `ServerConfigNamingTest` fails the build when a declared key does not
  keep its accessor or its gate honest.
- The jar now ships the same table as
  `META-INF/spring-configuration-metadata.json`, so an IDE autocompletes every
  `beeico.bixi.*` key with its type, its unit-bearing default and, for a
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
  `request.maxBodySize`, `request.timeout`,
  `form.maxParamCount`, `form.maxSize`, `form.maxMultipartFieldSize`,
  `webSocket.maxBufferedSize`, `http2.maxConcurrentStreamCount`,
  `http2.maxHeaderListSize`, `http2.pingInterval`) that used to read
  `0` - or any negative - as "no limit" now rejects it at startup; anything below
  `-1` is rejected too, and `-1` itself is only accepted where a ceiling means
  something - writing it to a rate or a working budget (`connection.bufferSize`,
  `connection.idleDuration`) is a refusal rather than a
  surprise. `http2.pingInterval` is the one timed key where `-1` switches a feature off instead of
  raising a ceiling: it is the "no keepalive probing" spelling, and there is no second switch key.
  Consumers that tested `> 0` / `!= 0` test
  `!= ServerConfig.UNLIMITED` instead. Byte ceilings that a client can push past
  `2GB` (`form.maxSize`, `form.maxMultipartFieldSize`, `request.maxBodySize`,
  `webSocket.maxBufferedSize`,
  `webSocket.maxFrameSize`, `webSocket.maxMessageSize`) are now `long`;
  `connection.bufferSize` deliberately stays `int` because every consumer allocates a
  `new byte[]` with it, which is also why every `int`-typed key declares a ceiling at
  `2147483647` - an unbounded size key read as an int would wrap. The same ceiling now covers
  `ssl.handshakeTimeout`, whose millis are narrowed to an `int` for `setSoTimeout`; the clamp at
  that call site stays as defence in depth. Hard ranges are
  enforced rather than clamped:
  `connection.bufferSize >= 512b`, `http2.maxFrameSize` within RFC 9113's
  `16384b..16777215b`, `http2.connectionWindowSize >= 65535b`.
- Request headers are ownership-swapped from the parse table into the exchange
  instead of copied per request.
- `Filter.Chain` allocates one cursor per exchange instead of one chain object
  per filter invocation.
- `ServerConfig` is a per-server immutable snapshot built from the
  `beeico.bixi.*` system properties: `ServerConfig.from(Properties)`
  plus `ServerBuilder.config(...)` tune one server without a JVM restart, and
  `ServerConfig.defaults()` remains for context-free helpers.
  `ServerOptions.withConfig(...)` is gone.
- Middleware registration moved to `ServerBuilder.middleware(path, filter)` and
  `HttpContext.addFilter(filter)`; `ServerConfig` moved to the exported `api`
  package, and `com.beeico.bixi` is no longer exported by the module.
- Authentication uses the sealed `AuthResult` (`Authenticated` / `Retry` /
  `Rejected`) instead of the JDK `Authenticator.Result` family.
- `java.logging` and `java.net.http` module dependencies are gone: JUL call sites
  use `System.Logger`, and `ProxyHandler` forwards with raw sockets.
- `verify-jre25.sh` asserts the single `requires java.management`, `jdeps = java.base` plus
  `java.management`, no SPI, no `Main-Class`, and no deleted types, then builds a
  `java.base,java.management` jlink image for the smoke test; CI runs it as a dedicated
  `JRE25 decoupling gate`.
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
  local helpers under `com.beeico.bixi.testutil`; dead test mains, stale
  jtreg headers and the empty `java_default/HttpExchange` source root were
  removed. `AutoCloseableHttpExchange` is now a TestNG regression test.
- FrameParser's FRAME_SIZE_ERROR now reports the raw 9 header bytes hex
  (was an empty message that hid the diagnosis of stream corruption).
- The default h2 keepalive ping interval is `5s` (was 1000ms): each
  idle h2 connection cost ~2-4 syscalls plus a reader wake per second;
  5s cuts that idle traffic 80% while dead-peer detection stays within
  ~10s. Restore the faster cadence with
  `-Dbeeico.bixi.http2.pingInterval=1s`; to stop probing entirely the same key takes
  `-1`, which is the whole of it - there is no second switch key for it.
- Quiet websocket/CONNECT tunnel connections now count toward
  `connection.maxIdleCount` (default 200) once quiet for connection.idleDuration/2:
  their permanent "busy" mark (inRequest stays true for the tunnel's
  lifetime) previously exempted them from the idle cap, making the
  retained population unbounded. Active tunnels (any traffic within
  the window) never count; the deliberate idle-close exemption for
  websockets (a quiet session is legal) is unchanged.

- `beeico.bixi.request.timeout` carries an explicit unit (`60s`), a bare number being
  refused, and is exposed in milliseconds;
  structural cleanup shares response-body mechanics in `AbstractResponseBody`
  and merges the HTTPS facade into `HttpServerImpl`.

- `ResponseBody.DefaultResponseBody` is renamed `ResponseBody.ExchangeBackedResponseBody`,
  which is what it actually is: the view used when an `HttpExchange` does not supply its own,
  so every call goes back through `sendResponseHeaders` / `getResponseBody`. That path frames a
  streamed body on HTTP/1 only; on HTTP/2 the adapter refuses with a message saying so (an h2
  exchange provides its own `ResponseBody`), rather than pretending to support it.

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
- `ServerConfig` keeps static initialization from throwing - a refused value lands in
  `violations()` instead of becoming an `ExceptionInInitializerError` that takes the JVM down -
  and there is no warn-and-fall-back path: a malformed numeric `-Dbeeico.bixi.*` property, including
  a `request.timeout` the cleaner used to read as a live 0 second budget (which closed every busy
  connection per sweep), is refused once at `ServerBuilder.build()`.
- `WebSocket` had a package-private `maxFragments()` that derived the fragment cap from
  `ServerConfig.defaults()` - the only remaining read of the process-wide snapshot inside shipped
  code, and it existed solely so its regression test could size a flood. The cap comes from
  `maxFragments(config)` now, and the test builds a `ServerConfig` for the server it starts, so what
  it floods past is the number that connection enforces. Two servers with different
  `webSocket.maxMessageSize` values are proved not to inherit each other's cap
  (`WebSocketFragmentLimitTest`).

### Fixed
- a chunked body that opens with an empty chunk-size line (a bare CRLF) is refused instead of being
  read as the terminating zero chunk: a lenient 0 would end the body there and reinterpret the real
  payload bytes as the next pipelined request (RFC 9112 4.1, `ChunkedInputStream.numeric`)
- duplicated `Content-Length` headers whose values agree are now served; they conflict only when the
  values differ (RFC 9112 3.3.3). The blanket `clCount > 1` rejection punished honest senders for no
  smuggling gain (`H1HardeningTest`)
- an HTTP/2 field name that is not a token (a space, a control, an OCTET past 0x7F) ends its stream
  with PROTOCOL_ERROR during header-list validation. It previously rode into the request HeaderMap
  unvalidated and surfaced later - when a handler echoed the name back - as a write-side normalize
  RuntimeException, a client-shaped input answering 500 (`H2ProtocolHardeningTest`)
- the header-block and decoded-list budget counters are long accumulators, and the HPACK
  length-vs-buffer bound checks add in long: with budget keys near the int ceiling an accumulating
  int could wrap negative and permanently pass its own limit check
- a multipart boundary is honored only when transport padding and then CRLF (or the closing `--`)
  follow it, on the first boundary and inside part data alike: the bare prefix match let a data line
  that merely STARTS with the boundary split a part early, re-parse the remainder as phantom parts
  and silently accept a corrupt upload as a smaller valid one (RFC 2046, `MultipartHardeningTest`)
- an unsupported `charset` on a multipart request answers on the IOException (4xx) channel;
  `Charset.forName` was throwing an unchecked `UnsupportedCharsetException` through a method that
  declares only IOException, so a client header chose the 500 path
- a proxied upstream body LONGER than its own `Content-Length` now discards the pooled socket
  instead of reusing it: the surplus bytes would have been read back as the next request's response,
  a cross-request poisoning from one broken upstream (`ProxyStalePoolReplayTest`)
- sending a data frame while a websocket is in its closing handshake throws instead of queuing the
  frame behind the already-committed Close: on the wire it would have arrived AFTER the close frame
  and cost a compliant peer a 1002 (RFC 6455 5.5.1). Frames queued before `close()` still flush, and
  control frames - the handshake itself - stay sendable (`BufferedWebSocketTest`,
  `WebSocketLifecycleHardeningTest`)
- a send refused against that guard no longer derails the handshake: an echo racing `close()` failed
  with the guard's IOException, which the read loop escalated to an AbnormalClosure doClose -
  overwriting the user's recorded close code in `onClose`. While CLOSING the read loop now exits
  quietly and the finally completes the close with the recorded code
  (`WebSocketLifecycleHardeningTest`)
- rejecting a forged first multipart boundary restarts the scan at the next LINE start: the forged
  line's CRLF is consumed by the tail check, and the real delimiter sitting on the very next line
  is legitimate (RFC 2046 puts the CRLF in the preceding line) (`MultipartHardeningTest`)
- chained `HttpExchange.with(...)` overrides now stack through delegating views. `DelegatingExchange`
  forwarded `with()` to the wrapped exchange, so every new override attached to the innermost delegate
  and silently dropped the overrides the chain already added - two `Filter.adaptRequest` passes, or the
  second `with()` on a `HeaderOverrideExchange`, lost the first (`ApiSecondBatchTest`)
- the three per-server `java.util.Timer` tasks (connection cleaner, deep-idle reclaim, h2 keepalive
  ping) isolate their pass from the shared timer thread: `Timer` only absorbs `InterruptedException`, so
  one escaping throwable cancelled every task on that timer and silently stopped the server's idle
  closing, request timeouts and keepalive for the rest of the process. The `MemoryPoolMXBean.getUsage()`
  read inside the reclaim's heap probe is null-guarded for the same reason
- `ServerImpl.start()` is synchronized, as are the `bind()`, `setExecutor()` and
  `setHttpsConfigurator()` check-then-act guards around it: two racing starts would each build a
  DefaultExecutor and a dispatcher thread, of which only the last recorded could ever be joined, and
  a bind could interleave its half-written `bound` flag through a concurrent start's state check
- a deep-idle pass that fires and returns at its own quiet gate releases the one-shot armed latch: the
  latch had previously stayed set by work that never ran, blocking both re-arm observers so a server
  that goes quiet again never got another reclaim pass (`IdleReclaimTest`)
- a runtime exception inside the buffered websocket's frame drain - e.g. thrown by a stream installed
  through `wrapResponseBody` - now closes the session like an IO failure does. It used to escape the
  drain task with the session still OPEN: every later send queued silently until the byte cap. The
  close is finally-guarded on both failure paths, so a user `onException` override that itself throws
  can no longer strand the session OPEN on a dead consumer
- a server-initiated RST_STREAM now goes out at most once per stream (RFC 7540 6.4). The reset paths
  nested: `receiveTrailer` resets on a content-length mismatch, and the stale-HEADERS handling around it
  reset again, so a stream could be answered with a second RST - itself a protocol violation - after the
  peer had already forgotten it (`Http2Stream.sendResetOnce`).
- a failed response-header write closes the stream locally as well. The RST frame went out but
  `rstReceived` stayed clear, so the handler's following `write()` and the output-close path emitted DATA
  on a stream the peer already forgets (RFC 7540 5.1).
- DATA or HEADERS arriving on an already half-closed stream closes it locally instead of only resetting
  it: every later frame drew a fresh RST out of the bare-send path and the handler kept holding its
  `requestsInProgress` slot for work on a dead stream.
- the reader-side connection-window replenish runs its read-target-add-send sequence under the connection
  lock, like the consumption-side path it is documented not to race: two threads reading the same stale
  `receiveWindow` each granted a full increment and pushed the connection window past its target,
  loosening the very memory bound the gate exists to hold (`Http2Connection.sendWindowUpdate`).
- the pooled 16KB stream buffer is only handed back by the stream's own writer. A reader-thread close
  (connection teardown, stale-HEADERS) detached the buffer while the handler could still be appending
  into it, so the recycled array could carry late bytes into whichever stream borrowed it next.
- successive GOAWAYs from a client NARROW the accept boundary (RFC 7540 6.8): the tracked boundary is now
  the smallest `last-stream-id` seen, where `Math.max` kept accepting streams in (new, old] after the
  peer had committed to refuse exactly that range.
- `SETTINGS_MAX_CONCURRENT_STREAMS` is accepted across the full 4-byte field. RFC 9113 6.5.2 defines no
  domain for it beyond the wire width - 0xFFFFFFFF is the canonical "as many as you can" - and the old
  `≤ 0x7FFFFFFF` check GOAWAYed conforming clients (`H2ProtocolHardeningTest`).
- a malformed upstream response length no longer surfaces as a server-side RuntimeException, and the
  client never sees the broken head verbatim: a non-numeric `Content-length` was a `NumberFormatException`,
  a negative one was forwarded as `Content-length: -17` before exploding inside the fixed-length stream,
  and the chunk-size parser signed (`-1` decoded to a negative read length and an
  IndexOutOfBounds). All three refuse on the `IOException` channel and the poisoned pooled socket is
  discarded (`ProxyForwardingTest`).
- a tunnel pump rejected by a shutting-down executor counts its latch down: `done.await()` otherwise
  parked the handler VT - and the tunnel fd with it - forever, since the drain watchdog closes the
  socket, not the latch (`ProxyHandler.pumpBothDirections`).
- a filename that sanitizes away entirely (`"../"`, `"."`, `".."`) is refused as an `IOException` rather
  than an `IllegalArgumentException`: a malformed client upload must not travel the server-fault channel
  (`MultipartFormParserTest`).
- `ServerImpl.bound` and `started` are volatile: `isRunning()` and the bind/start guards answer from any
  caller thread (monitoring, shutdown hooks) while `start()`/`stop()` run on another, and a plain boolean
  carries no happens-before there.
- `bodyDeclared` is reset at the top of `runPerRequest()`, before the request line is read: a rejection
  raised while reading or parsing the line reached `sendReply`'s drain decision carrying the PREVIOUS
  keep-alive request's declaration.
- a header VALUE past `request.maxLineSize` is answered 431, the same as every other header-line overflow
  as the README states. The name path threw the 431-mapped `HeaderTooLargeException` while the value path
  threw a plain `IOException`, demoting the identical condition to 400 (`Jdk25ParityTest`,
  `RequestHeadersTest`).
- an over-limit h1 accept no longer leaks the socket it answers 503 to: the plaintext rejection write
  and the `s.close()` sat in one `try`, so a client that hung up first threw EPIPE past the close on a
  socket no cleaner could ever see (`Dispatcher`).
- an HTTP/2 stream the executor refuses at shutdown is now reset AND closed locally. The refusal sent
  only the RST frame: the stream stayed registered and its `requestsInProgress` slot never returned,
  so the drain's "0 in flight" gate could not fire, `oldestStreamAge` aged forever, and a server with
  `request.timeout` set tore down the whole connection over one refused dispatch
  (`StopDrainsHttp2Test`).
- a HEADERS frame rejected as stale on a live half-closed stream closes the stream locally after the
  RST, instead of leaving the handler writing DATA into a stream the peer has already forgotten; the
  close is deferred until the block (and its HPACK effect) is fully assembled.
- `SETTINGS_ENABLE_PUSH=1` from a client is accepted. RFC 9113 6.5.2 bounds the value domain to
  {0, 1} and 1 only grants a push permission this server never uses; rejecting it GOAWAYed
  conforming clients (`H2ProtocolHardeningTest`).
- a padded HEADERS frame carrying a zero-length header-block fragment parses: the padding-fit
  comparison rejected the legal empty block that continues in CONTINUATION, escalating a frame
  question into a connection GOAWAY (RFC 7540 6.2).
- the cleaner's GOAWAY can no longer advertise a stale last-processed stream id: the reader advanced
  `lastSeenStreamId` while the cleaner read it plain.
- an upstream that goes quiet after a BODYFUL forward is bounded: `proxy.upstreamResponseTimeout` is
  set where the response wait begins - once the forwarded body has been written - so the upload spends
  none of the bound, while the old bodyless-only placement (a leftover of the JDK-client era, whose
  request timeout spanned the upload) let an origin consume a whole upload and then hold the handler
  thread and the socket indefinitely (`ProxyForwardingTest`).
- the private 16KB cap on one upstream header line is gone: the bound is the configured
  `proxy.maxHeaderBlockSize` budget, so a legal 40KB `Set-Cookie` the block had room for is no longer
  refused, and the check moved after the byte lands so the longest line that gets through is exactly
  the configured number rather than it + 1.
- a `connection.bufferSize` at the registry's own ceiling no longer refuses every accept: the output
  buffer is deliberately 64 bytes wider than the configured one (h2 frame coalescing) and the plain
  int sum overflowed to negative exactly at `MAX_INT`.
- the multipart spool stream honors `connection.bufferSize` instead of a hardcoded 16KB: the two
  fallback constructors on the NoSync buffered streams - which claimed to follow the key but could not
  see it - are removed, and the last caller passes the server's own value.
- refusals of client-controlled input in the form parsers surface on the declared channel: the
  parameter-count, boundary-shape and boundary-length refusals were `IllegalStateException` inside
  `throws IOException` methods, so a caller's `catch (IOException)` never saw them.
- `BufferedWebSocket`'s poison pill always lands without ever parking the teardown thread: the
  full-queue fallback ended in `queue.put()` behind exactly the stalled drain the forced close exists
  to cut short, and the unchecked re-offers could lose the pill to a racing producer and leave the
  drain in `take()` forever (`BufferedWebSocketTest`).
- with `dispatch.virtualThreadEnabled=false` the dispatch threads are named
  (`beeico-bixi-dispatch-`) and daemon like the virtual path's; the default factory's anonymous
  non-daemon `pool-N-thread-M` meant flipping the switch silently changed whether a blocked handler
  keeps the JVM alive (`DefaultExecutorTest`).
- the `Keep-Alive: timeout=` an HTTP/1.0 keep-alive response advertises is rounded down to whole
  seconds, and omitted below one second. It was a bare `int` cast of `connection.idleDuration / 1000`,
  so the sub-second windows the key permitted advertised `timeout=0` - hang up now - on a connection
  the server fully intends to keep, and a window past ~68 years wrapped to a negative timeout. RFC 9112
  9.4 defines the number as the MINIMUM the sender will hold the socket, so a
  window of 1.5s now reads `timeout=1` rather than promising a `timeout=2` the window cannot reach and
  inviting the client to reuse a socket this side has already dropped; a window under 1000ms sends
  `Connection: keep-alive` with no number to misread, an
  absurd one saturates at `Integer.MAX_VALUE`, and the ordinary `30s` still advertises `30`
  (`KeepAliveTimeoutHeaderTest`).
- an HTTP/2 DATA frame that arrives beyond the receive window is refused at its header. The frame
  length was checked against `http2.maxFrameSize` and the body read and allocated first, so a peer
  with no credit could still spend a 16MB buffer and the wire time for it before the debit at
  `Http2Connection` / `Http2Stream` noticed and answered FLOW_CONTROL_ERROR. The parser now asks the
  connection whether the frame fits the connection window - and only that window - before anything is
  allocated. A stream-level overrun stays a stream error, answered by `Http2Stream` at the debit with
  RST_STREAM: the reader thread is the same thread that debits the connection window, so that one
  observation cannot go stale, whereas a stream window can reopen on a concurrent WINDOW_UPDATE between
  the probe and the debit, where refusing on it would truncate a body the peer is entitled to send.
  Refusing on the stream window at the parser would also answer one stream's misbehaviour by taking the
  whole multiplexed connection down with a GOAWAY (`H2StreamErrorScopingTest`).
- `form.maxPartHeaderLineSize` now bounds the line it claims to. The cap was tested at the top of the
  read loop, before the next byte was taken, so a header line of limit + 1 bytes reached the parser and
  the refusal named a number one smaller than the one actually enforced. The check sits where the byte
  lands now: a line of exactly the configured length parses, the byte past it is refused, and
  `form.maxPartHeaderCount` - the other half of the same DoS, registered in this release - is driven from
  a config rather than asserted only against the registry (`MultipartFormParserTest`).
- `stop()` no longer zeroes the connection count. It closed every registered connection, emptied the
  registry and set the counter to zero, but a socket being accepted during that window had already
  reserved its slot: it was added to a registry nobody would sweep again, closed by its own path, and
  decremented a count that no longer held its reservation - leaving the server below its true
  occupancy permanently, where every `connection.maxCount` check starts. Registrations now happen
  under the same lock that publishes the stop, so one arriving after the sweep's snapshot is refused
  and releases its own reservation, and each closed connection releases exactly the slot it holds
  (`ConnectionCountConservationTest`).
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
  a key whose role really means zero (`connection.drainSize`,
  `http2.headerTableSize`, `http2.autoTuneMaxWindowSize`, `idleReclaim.minReturnSize`) keeps accepting both.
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
- a trap note says what the value grammar cannot. `http2.autoTuneMaxWindowSize` states its own off
  value (`0b`), `http2.pingInterval` states its own (`-1`), `http2.tcpNoDelayEnabled` says it
  overrides `connection.tcpNoDelayEnabled` rather than sitting beside it, and
  `webSocket.closeHandshakeTimeout` says a close waiting on a drain task is bounded separately.
  `render()` spells zero as `0b` / `0ms` so a bound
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
