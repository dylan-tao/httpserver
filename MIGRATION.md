# Migrating from 1.x to 2.0

> 历史文档：本文记录 1.x → 2.0 的迁移。5.0 起 API 已完全自有化，
> `com.sun.net.httpserver.*` 改为 `com.beeico.httpserver.api.*`，
> `OptimizedHeaders` / `LazyRequestHeaders` 已删除并由单一 `HeaderMap` 取代；
> 当前启动方式见 [README.md](README.md) 的 `ServerBuilder` / `ServerRuntime`。
> 5.0 进一步将 `robaho.net.httpserver.*` 重命名为 `com.beeico.httpserver.*`，
> 模块名与系统属性前缀同步改为 `com.beeico.httpserver`。
>
> 5.0 移除了最后一批废弃的 exchange API：`HttpExchange.getRequestURI()` 与
> String 键的 `getAttribute(String)` / `setAttribute(String, Object)`。
> 后者读写的是 **context** 属性表，同一 context 下所有 exchange 共享同一份值；
> 请求路径/查询串用 `getRequestPath()` / `getRequestRawPath()` / `getRequestQuery()`
> 或 `target()`，属性用类型化的 `AttributeKey`：
> `setAttribute(AttributeKey<T>, T)` / `getAttribute(AttributeKey<T>)` / `attributes()`。
>
> **5.0 行为变更（升级必读）**：`com.beeico.httpserver.connection.headerPoolingEnabled` 现**默认 `true`**，
> 请求头表在 exchange 关闭时回收复用，免除 keep-alive 每请求的表分配。若 handler 在
> `close()` 之后仍持有 `getRequestHeaders()` 返回的对象，将看到被清空/复用的内容。
> 需要旧的快照语义时用 `-Dcom.beeico.httpserver.connection.headerPoolingEnabled=false` 关闭。
> 请求头字节预算默认 `8kb`，超限请求行返回 414、头块超限返回 431（原为 400）。
>
> 同版本还统一了取值语义：**`-1` 为不限、`0` 为受保护值、启用开关一律 boolean**，
> 非法值在 `ServerBuilder.build()` 一次性报错，详见下方「5.0 取值约定」。

> 以下 1.x → 2.0 正文是历史存档，只描述 2.0 当时相对 1.x 的变化；
> 其中“JDK-compatible API unchanged”等表述对 5.0 已不适用：5.0 已移除该兼容层。

> **5.0 行为变更（升级必读）**：`com.beeico.httpserver.connection.headerPoolingEnabled` 现**默认 `true`**，
> 请求头表在 exchange 关闭时回收复用，免除 keep-alive 每请求的表分配。若 handler 在
> `close()` 之后仍持有 `getRequestHeaders()` 返回的对象，将看到被清空/复用的内容。
> 需要旧的快照语义时用 `-Dcom.beeico.httpserver.connection.headerPoolingEnabled=false` 关闭。
> 请求头字节预算默认 `8kb`，超限请求行返回 414、头块超限返回 431（原为 400）。
>
> 同版本还统一了取值语义：**`-1` 为不限、`0` 为受保护值、启用开关一律 boolean**，
> 非法值在 `ServerBuilder.build()` 一次性报错，详见下方「5.0 取值约定」。

> 以下 1.x → 2.0 正文是历史存档，只描述 2.0 当时相对 1.x 的变化；
> 其中“JDK-compatible API unchanged”等表述对 5.0 已不适用：5.0 已移除该兼容层。

## 5.0 移除的全局配置入口（改为按服务器读取）

`ServerConfig` 不再提供任何按键名的 `static` 访问器（原有 30 个，如
`ServerConfig.requestMaxHeaderCount()`）。它们读的是进程级快照，答案取决于哪台服务器
先启动，而不是当前这条连接属于谁：本分支上三处真实缺陷都出自这个形状（代理的上游头数上限、
`BufferedWebSocket` 的 drain 线程池、h2 帧体池的桶尺寸）。

- handler 侧：`exchange.config()`；连接层：`server.config()`。
- 确实没有服务器的调用方（脱离服务器单独跑解析器）用 `ServerConfig.defaults()` 取快照，
  再传给带 `ServerConfig` 参数的重载。
- 45 个键现在都只有实例 getter（`getRequestMaxHeaderCount()`），`ServerConfig` 的
  `public static` 只剩 `defaults()` / `from()` / `describe()` / `schema()`。
- 约束由 `ServerConfigNamingTest.theConfigIsOnlyEverReadFromAServer` 与
  `noMainCodeReadsTheProcessWideAccessors` 在构建期守住。

`Reclaimable.reclaimIdle()` 的签名改为 `reclaimIdle(ServerConfig config)`：空闲清扫是**某台
服务器**发起的一次 pass，过期门槛就该用那台服务器的配置，否则一个挂在两台不同配置服务器上的
handler 会按它恰好读到的快照来淘汰。实现方加参数即可，语义不变。

`ProxyHandler` 的五个进程级常量与两个可变 static 测试钩子进入注册表，成为可配置键：

| 旧写法 | 新键 | 默认 |
|---|---|---|
| `ProxyHandler.CONNECT_TIMEOUT_MILLIS = 30_000` | `proxy.connectTimeout` | `30s` |
| `ProxyHandler.upstreamResponseTimeout`（可变 static） | `proxy.upstreamResponseTimeout` | `60s` |
| `ProxyHandler.tunnelDrainSilenceMillis`（可变 static） | `proxy.tunnelSilenceDuration` | `30s` |
| `ProxyHandler.MAX_IDLE_PER_KEY = 8` | `proxy.maxIdlePerHostCount` | `8` |
| `ProxyHandler.MAX_IDLE_KEYS = 64` | `proxy.maxIdleHostCount` | `64` |
| `ProxyHandler.IDLE_TTL_MS = 30_000` | `proxy.idleRetentionDuration` | `30s` |
| `ProxyHandler.MAX_UPSTREAM_HEADER_BLOCK_BYTES = 256 * 1024` | `proxy.maxHeaderBlockSize` | `256kb` |
| `ProxyHandler.DEFAULT_BUFFER_SIZE = 16384` | 复用 `connection.bufferSize` | `16kb`（与旧常量同值） |

默认值逐项等同旧常量，行为无变化；测试不再改写静态字段，而是给被测服务器
`ServerBuilder.config(...)` / `-Dcom.beeico.httpserver.proxy.*` 设置一次。

同样从私有常量变成可配置键的还有两处，默认值同样等同旧常量：

| 旧写法 | 新键 | 默认 |
|---|---|---|
| `LeftOverInputStream.MAX_DRAIN_WAIT_MILLIS = 1000` | `connection.drainTimeout` | `1s` |
| `WebSocket.CLOSE_HANDSHAKE_TIMEOUT_MILLIS = 10_000` | `webSocket.closeHandshakeTimeout` | `10s` |

## 5.0 属性改名对照（无别名，旧键启动即报错）

5.0 起键名是 `<域>.<叶子>` 的 lowerCamelCase，**量纲写在值里而不是键名里**：
`ServerConfig` 的字段与实例 getter 同步改名（进程级静态访问器已整体移除，见上一节）。旧键不再被读取，且不像历史那样
“静默落回默认值”——未注册的键与被拒绝的取值都会让 `ServerBuilder.build()` 失败，
错误把未注册的键列为“matches no setting”，在编辑距离够近时给出最像的键，并指向
`ServerConfig.describe()` 这份完整字典。本分支**不保留任何旧名映射表**：旧名不会被翻译成
新键，下表只是给人对照用的。部署方的 `-D` 参数与 `Properties` 覆盖必须逐条改名。

| 旧键 | 新键 | 旧写法 → 新写法 |
| --- | --- | --- |
| `bufferSize` / `bufferBytes` | `connection.bufferSize` | `16384` → `16kb` |
| `drainAmount` / `drainBytes` | `connection.drainSize` | `65536` → `64kb`，不排空写 `0b` |
| `maxConnections` / `maxConnectionCount` | `connection.maxCount` | 裸数字，`-1` 不限 |
| `maxIdleConnections` / `maxIdleConnectionCount` | `connection.maxIdleCount` | 裸数字 |
| `idleInterval` / `idleIntervalSeconds` | `connection.idleDuration` | `30` → `30s`（它是“静默多久算空闲”，不是周期，故叶子随 `Duration`） |
| `cleanerIntervalMillis` / `clockTick` | `connection.cleanerInterval` | `10000` → `10s` |
| `nodelay` / `noDelay` | `connection.tcpNoDelayEnabled` | `true` / `false` |
| `poolRequestHeaders` | `connection.headerPoolingEnabled` | `true` / `false` |
| `maxReqTime` / `maxReqTimeSeconds` | `request.timeout` | `30` → `30s`，不限写 `-1` |
| `maxRequestBodySize` / `maxRequestBodyBytes` | `request.maxBodySize` | `1048576` → `1mb` |
| `maxReqLineSize` / `maxReqLineBytes` | `request.maxLineSize` | `65536` → `64kb` |
| `maxReqHeaders` / `maxReqHeaderCount` | `request.maxHeaderCount` | 裸数字 |
| `maxReqHeaderSize` / `maxReqHeaderBlockBytes` | `request.maxHeaderBlockSize` | `8192` → `8kb` |
| `max_form_bytes` / `maxFormBytes` | `form.maxSize` | `10485760` → `10mb` |
| `max_form_params` / `maxFormParamCount` | `form.maxParamCount` | 裸数字 |
| `max_multipart_field_bytes` / `maxMultipartFieldBytes` | `form.maxMultipartFieldSize` | `1048576` → `1mb` |
| `maxWebSocketFrameSize` / `maxWebSocketFrameBytes` | `webSocket.maxFrameSize` | `4194304` → `4mb` |
| `maxWebSocketMessageSize` / `maxWebSocketMessageBytes` | `webSocket.maxMessageSize` | `4194304` → `4mb` |
| `maxBufferedWebSocketBytes` | `webSocket.maxBufferedSize` | `16777216` → `16mb` |
| `websocketAllowedOrigins` / `webSocketAllowedOrigins` | `webSocket.allowedOrigins` | 逗号分隔，同 4.x；`none` 只能独占一项 |
| `websocketAllowMissingOrigin` / `webSocketAllowMissingOrigin` | `webSocket.originPolicy` | `true` → `requireMatchOrMissing`，`false` → `requireMatch`；默认 `ignore` |
| `sslHandshakeTimeout` / `sslHandshakeTimeoutSeconds` | `ssl.handshakeTimeout` | `30` → `30s` |
| `http2OverSSL` | `http2.overSslEnabled` | `true` / `false` |
| `http2OverNonSSL` | `http2.overPlaintextEnabled` | `true` / `false` |
| `http2Nodelay` / `http2NoDelay` | `http2.tcpNoDelayEnabled` | `true` / `false` |
| `http2MaxFrameSize` / `http2MaxFrameBytes` | `http2.maxFrameSize` | `16384` → `16kb` |
| `http2InitialWindowSize` / `http2InitialWindowBytes` | `http2.initialWindowSize` | `65535` → `65535b` |
| `http2ConnectionWindowSize` / `http2ConnectionWindowBytes` | `http2.connectionWindowSize` | `65535` → `65535b` |
| `http2MaxConcurrentStreams` / `http2MaxConcurrentStreamCount` | `http2.maxConcurrentStreamCount` | 裸数字 |
| `http2MaxHeaderBlockSize` / `http2MaxHeaderBlockBytes` | `http2.maxHeaderBlockSize` | `131072` → `128kb` |
| `http2HeaderTableSize` / `http2HeaderTableBytes` | `http2.headerTableSize` | `4096` → `4kb` |
| `http2MaxHeaderListSize` / `http2MaxHeaderListBytes` | `http2.maxHeaderListSize` | `65536` → `64kb` |
| `http2AutoTuneMaxWindow` / `http2AutoTuneMaxWindowBytes` | `http2.autoTuneMaxWindowSize` | 值都是字节，`524288` → `512kb`；`0` 曾表示关闭 → `http2.autoTuneEnabled=false` |
| `http2KeepAlivePingEnabled` | `http2.pingEnabled` | `true` / `false` |
| `http2PingIntervalMillis` | `http2.pingInterval` | `5000` → `5s` |
| `http2PlatformReader` | `http2.platformReaderEnabled` | `true` / `false` |
| `http2DisableFlushDelay` | `http2.flushDelayEnabled` | **语义取反**：`true` → `false` |
| `http2DisablePreRenderedInline` | `http2.preRenderedInlineEnabled` | **语义取反**：`true` → `false` |
| `idleReclaimEnabled` | `idleReclaim.enabled` | `true` / `false` |
| `idleReclaimQuiet` / `idleReclaimQuietSeconds` | `idleReclaim.quietDuration` | `300` → `300s` |
| `idleReclaimGcEnabled` | `idleReclaim.gcEnabled` | `true` / `false` |
| `idleReclaimGcPause` / `idleReclaimGcPauseMillis` | `idleReclaim.gcPauseDuration` | `500` → `500ms` |
| `idleReclaimGcMinReturnMb` | `idleReclaim.minReturnSize` | `64` → `64mb`，`0` → `0b` |
| `virtualThreads` | `dispatch.virtualThreadEnabled` | `true` / `false`（原先是不带域段的 `virtualThreadEnabled`，现归入 `dispatch` 域） |

`ServerConfig.describe()` 打印每个键的 accepts / range / default / meaning / needs，
就是这张表的权威来源；`ServerConfig.schema()` 给出同源 JSON，构建时会作为
`META-INF/spring-configuration-metadata.json` 打进 jar（IDE 补全用，不入库）。

## 5.0 取值约定（后缀选校验器，哨兵归一，开关归真）

改名之外，同一批键的**取值语法**也换了，旧配置里靠裸数字与 `0`/负数表达的意图必须逐条改写：

- **除 `Count`（裸整数）与 `Enabled`（`true`/`false`）外，取值必须带显式单位**：
  `Size` 用 `b`/`kb`/`mb`/`gb`（1024 进制），时间用 `ms`/`s`/`m`/`h`/`d`。
  `connection.bufferSize=16384` 会被拒绝，错误同时列出该键支持的单位、区间、默认值与用途。
- **`-1` 是全项目唯一的“不限”**，且必须裸写；只在“上限”角色的键上合法，
  写给速率或工作预算（`connection.bufferSize=-1`）报错。
- **`0` 是受保护值**：上限类键（`connection.maxCount`、`connection.maxIdleCount`、
  `request.maxHeaderBlockSize`、`request.maxBodySize`、`request.maxLineSize`、`request.maxHeaderCount`、
  `form.maxParamCount`、`form.maxSize`、`form.maxMultipartFieldSize`、`webSocket.maxBufferedSize`、
  `webSocket.maxFrameSize`、`http2.maxConcurrentStreamCount`、`ssl.handshakeTimeout`）设 `0` 直接启动失败，
  **裸 `0` 与带单位的 `0b`/`0ms` 一律拒绝**，不给“近似合法”的第三种写法留缝。
  拒绝语按这个角色该关的方式给指引：上限类指向裸 `-1`，有开关的子键指向 `xxxEnabled = false`，
  两者都没有的（`connection.bufferSize`）只报自己的下限 `512b`，不指向不存在的开关。
  0 本身有含义的键（`connection.drainSize`、`http2.initialWindowSize`、`http2.headerTableSize`、
  `idleReclaim.minReturnSize`）是另一类角色，`0` 与 `0b` 都按字面生效。
- **靠“特殊值”关闭的写法改用 boolean 开关**：

| 旧写法（关闭） | 新写法 |
| --- | --- |
| `idleReclaimQuietSeconds=0` | `idleReclaim.enabled=false`（默认 `true`） |
| `idleReclaimGcPauseMillis=0` | `idleReclaim.gcEnabled=true` 才生效，默认 `false`；`idleReclaim.gcPauseDuration` 默认由 `0` 改为 `500ms` |
| `http2AutoTuneMaxWindow=0` / `http2AutoTuneMaxWindowBytes=0` | `http2.autoTuneEnabled=false`（默认 `true`），上限本身必须带单位且 `> 0` |
| `http2PingIntervalMillis<=0` | `http2.pingEnabled=false`（默认 `true`），间隔必须带单位 |

- **写在已关闭开关后面的子键会被拒绝**：`http2.pingEnabled=false` 同时设 `http2.pingInterval=9s`
  报错，因为那条取值不可能生效；错误指明要翻哪个开关。一个错误只报一次：开关本身拼错时只报开关，
  子键自己的值被拒时只报子键（也不会再拿它回落后的默认值去和别的键比对），
  一行列表里两个错 token 也只报一行；同一行不会打印两个块。
- **默认值本身按同一语法书写**，注册表里每个键的默认值都通过它自己的文法回读（守门用例覆盖）。
- **非法值在 `ServerBuilder.build()` 里报错**（`ServerConfig.validate()`），一次列出全部问题键；
  不再有“告警 + 回退默认值”这条通路，非数字值同样是一次拒绝。静态初始化仍保证不抛异常，
  拒绝只落到 `violations()`。
- **硬区间不再被静默夹紧**，越界即启动失败：`connection.bufferSize ≥ 512b`、
  `http2.maxFrameSize ∈ [16384b, 16777215b]`（RFC 9113 的 24 位帧长度字段）、
  `http2.connectionWindowSize ≥ 65535b`（RFC 9113 初始窗口）、`http2.initialWindowSize ≥ 0b`、
  `http2.headerTableSize ≥ 0b`、`connection.drainSize ≥ 0b`、`idleReclaim.minReturnSize ≥ 0b`。
- **字节上限由 `int` 放宽为 `long`**：`form.maxSize`、`form.maxMultipartFieldSize`、
  `webSocket.maxBufferedSize`、`webSocket.maxFrameSize`、`webSocket.maxMessageSize`。
  `connection.bufferSize` 仍是 `int`——它直接用于 `new byte[]` 分配，不是上限而是尺寸。

在 2.0 发布时，这是一次破坏性发布：JDK-compatible `com.sun.net.httpserver`
API surface 当时保持不变，project-specific classes 被重命名，死 API 被删除，
若干默认行为发生变化。这些说明仅适用于当时的 2.0。

## Class renames

| 1.x | 2.0 |
|---|---|
| `robaho.net.httpserver.Code` | `com.beeico.httpserver.HttpStatus` |
| `robaho.net.httpserver.ActivityTimer` | `com.beeico.httpserver.CachedClock` |
| `robaho.net.httpserver.Attributes` | `com.beeico.httpserver.AttributeKeys` |
| `robaho.net.httpserver.UndefLengthOutputStream` | `com.beeico.httpserver.UndefinedLengthOutputStream` |
| `robaho.net.httpserver.extras.ContentEncoding` | `com.beeico.httpserver.extras.ContentTypeCharset` |
| `robaho.net.httpserver.http2.HTTP2Connection` | moved to `com.beeico.httpserver.http2.internal` (see the internal-package table below; NOT `http2.Http2Connection`) |
| `robaho.net.httpserver.http2.HTTP2Stream` | moved to `com.beeico.httpserver.http2.internal` (see below) |
| `robaho.net.httpserver.http2.HTTP2ErrorCode` | `com.beeico.httpserver.http2.Http2ErrorCode` |
| `robaho.net.httpserver.http2.HTTP2Exception` | `com.beeico.httpserver.http2.Http2Exception` |
| `robaho.net.httpserver.http2.HTTP2Stats` | `com.beeico.httpserver.http2.Http2Stats`（5.0 已删除） |
| `robaho.net.httpserver.http2.Utils` | moved to `com.beeico.httpserver.http2.internal.BinaryCodec` (methods renamed: `convertToBinary` → `writeInt`, etc.) |
| `robaho.net.httpserver.http2.frame.FrameSerializer` | `com.beeico.httpserver.http2.frame.FrameParser` |
| `robaho.net.httpserver.http2.frame.GoawayFrame` | `com.beeico.httpserver.http2.frame.GoAwayFrame` |
| `robaho.net.httpserver.http2.frame.NotImplementedFrame` | `com.beeico.httpserver.http2.frame.UnknownFrame` |
| `robaho.net.httpserver.http2.hpack.HTTP2HeaderField` | `com.beeico.httpserver.http2.hpack.Http2HeaderField` |
| `robaho.net.httpserver.http2.hpack.HeaderFields` | `com.beeico.httpserver.http2.hpack.HeaderFieldList` |
| `robaho.net.httpserver.websockets.Util` | `com.beeico.httpserver.websockets.WebSocketHandshake` |
| `robaho.net.httpserver.websockets.State` | `com.beeico.httpserver.websockets.WebSocketLifecycle` |

## Removed API

| Removed | Replacement |
|---|---|
| `robaho.net.httpserver.Utils` | inline the two helpers; nothing in the public API depended on it |
| `robaho.net.httpserver.DelegatingHttpExchange` | wrap `HttpExchange` directly |
| `robaho.net.httpserver.OpenAddressIntMap` | `com.beeico.httpserver.internal.OpenAddressMap` (non-exported) |
| `robaho.net.httpserver.UndefLengthInputStream` | `UndefinedLengthOutputStream` / chunked responses |

## Moved to the internal package

The buffer/data-structure implementation classes moved to
`com.beeico.httpserver.internal`, which is **not exported** by the module
(they were never documented API, but 1.x exposed them in an exported
package):

| 1.x | 2.0 |
|---|---|
| `robaho.net.httpserver.NoSyncBufferedInputStream` | `com.beeico.httpserver.internal.NoSyncBufferedInputStream` |
| `robaho.net.httpserver.NoSyncBufferedOutputStream` | `com.beeico.httpserver.internal.NoSyncBufferedOutputStream` |
| `robaho.net.httpserver.OptimizedHeaders` | 5.0 已删除，由单一 `HeaderMap` 取代 |
| `robaho.net.httpserver.OpenAddressMap` | `com.beeico.httpserver.internal.OpenAddressMap` |
| `robaho.net.httpserver.BloomSet` | `com.beeico.httpserver.internal.BloomSet` |
| `robaho.net.httpserver.http2.Http2Connection` | `com.beeico.httpserver.http2.internal.Http2Connection` |
| `robaho.net.httpserver.http2.Http2Stream` | `com.beeico.httpserver.http2.internal.Http2Stream` |
| `robaho.net.httpserver.http2.Utils` (1.x) / `BinaryCodec` | `com.beeico.httpserver.http2.internal.BinaryCodec` |

The HTTP/2 engine (connection, stream, codec) is not API: the exported
`com.beeico.httpserver.http2` package contains `Http2ErrorCode` and
`Http2Exception` (`Http2Stats` was removed in 5.0).

## Removed API members

The exported `websockets` package also lost member-level API (RFC 6455
5.1: server frames are never masked): `WebSocketFrame(OpCode, boolean,
byte[], byte[])`, `WebSocketFrame(OpCode, boolean, String, byte[])` and
`setUnmasked()`.

## Visibility narrowed to package-private

These 1.x classes were public in an exported package but are
implementation detail; they are now package-private and invisible to
module users:

- `robaho.net.httpserver.Http2ExchangeImpl` (the h1 exchange impls were
  already package-private)
- `robaho.net.httpserver.HttpConnection`
- `robaho.net.httpserver.HttpServerImpl` / `HttpsServerImpl`（2.0 时仍由
  provider 返回 JDK 类型；5.0 已无 provider/JDK 类型）

## Behavior changes

- **`ProxyHandler.authorizeConnect` denies CONNECT by default** (403) -
  1.x returned true for any target. Override `authorizeConnect` to allow
  specific upstreams.
- **JDK 25 required.** The build targets `--release 25`; the Maven
  enforcer fails the build early on older JDKs.
- **h2 responses now include a `Date` header** (parity with h1). Tests
  that assert an exact header set must account for it.
- **Stricter request validation.** Invalid header names (non-TCHAR),
  oversized request lines, header counts, and total header blocks are
  rejected with 400/431. Pathological obs-fold lines that 1.x accepted
  are now rejected.
- **Host is mandatory on h1.** An HTTP/1.1 request without exactly one
  `Host` gets 400, and an absolute-form target whose authority disagrees
  with `Host` gets 400 (h2 already rejected the mismatch). Clients that
  sent a bare `GET http://host/path HTTP/1.1` with no `Host` used to be
  served and now are not.
- **`Transfer-Encoding` requires HTTP/1.1.** A 1.0 request carrying it is
  rejected (RFC 9112 6.3) instead of being framed by interpretation, and
  unknown codings get 501 as before.
- **h2 malformed requests are stream-scoped.** A prohibited connection
  field, a bad pseudo-header order or duplicate (including a second
  `:authority`), a non-origin-form `:path`, `TE` other than `trailers`, or
  a conflicting `Content-Length` now resets ONE stream; one hostile stream
  no longer GOAWAYs the connection and drops its multiplexed siblings.
  The connection still ends for a connection-level violation.
- **h2 push is fully disabled.** The server advertises
  `SETTINGS_ENABLE_PUSH=0`; a client `SETTINGS ENABLE_PUSH=1` or a
  `PUSH_PROMISE` frame is a connection error (`PUSH_PROMISE` used to be
  skipped with its header block undecoded, which corrupted every later
  request on that connection).
- **Websocket handshakes are checked.** The upgrade must be an HTTP/1.1
  GET, an `upgrade` token split over several `Connection` lines is accepted,
  and a close frame with a code outside 1000-4999 is answered with 1002
  instead of being echoed onto the wire (RFC 6455 4.2.1, 7.4.1).
- **An `Authenticator` may return `null`.** `AuthFilter` now continues the
  chain (and eventually 401/403 per its policy); 1.x left such an exchange
  with zero bytes on a connection still marked reusable.
- **`maxReqTimeSeconds` also bounds an h2 stream.** The limit used to be measured
  against the CONNECTION activity clock, which every frame refreshes: a peer
  that kept the connection busy while one stream stayed parked in a handler
  held that stream and its worker alive past the limit. Stream age is now
  checked too, so an overdue stream is reclaimed (and its connection closed)
  regardless of frame traffic.
- **`ProxyHandler` bounds the upstream header block.** 256KB total and at most
  `maxReqHeaderCount` fields: previously only a single header LINE was capped, so a
  hostile or broken origin could stream an endless sequence of legal-sized
  lines and the proxy would allocate all of them before the body started.
- **A stalled sendfile transfer ends.** `transferTo` returning 0 to a client
  that stopped reading used to park the loop indefinitely; it is now bounded by
  the idle interval, and transferred progress refreshes the connection activity
  clock that the bypass used to leave stale.
- **Request body cap is opt-in.** `com.beeico.httpserver.maxRequestBodyBytes`
  (default unlimited). When set: a declared over-cap Content-Length gets
  413 (h1 and h2); an over-cap chunked/h2-DATA body kills the exchange
  (h1) or RSTs the stream with ENHANCE_YOUR_CALM (h2).
- **`Expect: 100-continue` is supported on h1 only.** h2 can emit interim
  informational HEADERS frames (`sendResponseHeaders` with a 1xx status),
  but it does not translate the h1 `Expect` header into a 100; an h2 client
  waiting specifically for a 100 must use its own timeout.
- **Pipelined responses are coalesced** (flush deferred until the input
  drains). Handlers that relied on an immediate per-response flush still
  work - a pre-read flush hook guarantees delivery before the next
  blocking read.
- **h2 keepalive ping default 5s** (was 1s). Dead idle h2 connections are
  now detected within ~10s instead of ~2s; restore the old cadence with
  `-Dcom.beeico.httpserver.http2PingIntervalMillis=1000`.
- **Quiet websocket/CONNECT tunnels count toward `maxIdleConnectionCount`**
  (default 200, quiet for idleIntervalSeconds/2 = 15s). Deployments holding
  more than 200 silent tunnels will see the oldest closed; active
  tunnels (any traffic within the window) are never capped, and quiet
  websockets are still never idle-closed (only the count cap applies).

## Configuration notes

- The 2.0 connection-limit property was **`jdk.httpserver.maxConnectionCount`**;
  5.0 uses `com.beeico.httpserver.maxConnectionCount`.
- `com.beeico.httpserver.cleanerIntervalMillis` default is **10000ms** (10s), not
  100ms.
- New in 2.0: `maxReqHeaderBlockBytes`, `maxRequestBodyBytes`,
  `http2PingIntervalMillis`, `http2NoDelay`, `http2MaxHeaderBlockBytes`,
  `maxWebSocketFrameBytes`, `maxWebSocketMessageBytes`,
  `maxBufferedWebSocketBytes`, `sslHandshakeTimeoutSeconds`. See README.md for
  the complete table.
- New in 5.0: `webSocketAllowedOrigins` and `webSocketAllowMissingOrigin`, the
  opt-in websocket Origin policy. With no list configured - the default -
  behaviour is unchanged and every origin still upgrades.

## Build

Gradle → Maven. `mvn package` builds, tests, sources and javadoc jars.
`mvn -Prelease deploy` publishes to Maven Central.


## Migrating from 2.x to 3.0

No renames, no removals: the 2.x API surface is unchanged. Read the
3.0.0 CHANGELOG section for behavior deltas:

- Header parsing is stricter (no-colon header lines are now 400,
  obs-fold joins with a single space, HTTP versions other than 1.0/1.1
  are 505, `//`-prefixed URIs are 400, leading blank lines capped at 4).
- `maxReqHeaderBlockBytes` (8KB default, aligned with Tomcat/Jetty/Netty)
  returns 431; an over-long request line returns 414; opt-in
  `maxRequestBodyBytes` returns 413 / kills the connection per protocol.
- h2 stream credit is released at the parse site (container upload
  throughput 3x; host behavior unchanged).
- `HttpServer.stop(delay)` takes SECONDS (JDK-compatible) — code that
  passed milliseconds must be corrected.
- Late reads of request headers (after the response completed and the
  connection served the next request) return an empty `HeaderMap` view, not
  a stale snapshot (see README's known-differences section).
