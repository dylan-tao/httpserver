# 5.0 迁移（配置与 API，无兼容层）

5.0 是一次完全自有化的破坏性发布：包名、模块名与 Maven 坐标统一为
`com.beeico.bixi` / `com.beeico:beeico-bixi-server`（原
`com.sun.net.httpserver.*` / `robaho.net.httpserver.*` / `io.github.robaho:httpserver`），
系统属性前缀 `beeico.bixi.` 就是包名去掉反向域名头 `com.`，
`OptimizedHeaders` / `LazyRequestHeaders` 由单一 `HeaderMap` 取代，公共入口只有
`ServerBuilder` / `ServerRuntime`。启动方式与完整键表见 [README.md](README.md)。

- 最后一批 exchange API 已移除：`HttpExchange.getRequestURI()` 与 String 键的
  `getAttribute(String)` / `setAttribute(String, Object)`。后者读写的是 **context** 属性表，
  同一 context 下所有 exchange 共享同一份值；请求路径/查询串用 `getRequestPath()` /
  `getRequestRawPath()` / `getRequestQuery()` 或 `target()`，属性用类型化的
  `AttributeKey`：`setAttribute(AttributeKey<T>, T)` / `getAttribute(AttributeKey<T>)` / `attributes()`。
- `beeico.bixi.connection.headerPoolingEnabled` 默认 **`true`**：请求头表在 exchange
  关闭时回收复用，免除 keep-alive 每请求的表分配。若 handler 在 `close()` 之后仍持有
  `getRequestHeaders()` 返回的对象，将看到被清空/复用的内容；需要快照语义时把它设为 `false`。
  请求头字节预算默认 `8kb`，超限请求行返回 414、头块超限返回 431。
- 取值语义统一为：**`-1` 为不限、`0` 为受保护值、启用开关一律 boolean**，
  非法值在 `ServerBuilder.build()` 一次性报错，详见下方「5.0 取值约定」。

## 5.0 移除的全局配置入口（改为按服务器读取）

`ServerConfig` 不再提供任何按键名的 `static` 访问器。它们读的是进程级快照，答案取决于哪台服务器
先启动，而不是当前这条连接属于谁：本分支上三处真实缺陷都出自这个形状（代理的上游头数上限、
`BufferedWebSocket` 的 drain 线程池、h2 帧体池的桶尺寸）。

- handler 侧：`exchange.config()`；连接层：`server.config()`。
- 确实没有服务器的调用方（脱离服务器单独跑解析器）用 `ServerConfig.defaults()` 取快照，
  再传给带 `ServerConfig` 参数的重载。
- 每个键只有实例 getter（如 `getRequestMaxHeaderCount()`），`ServerConfig` 的
  `public static` 只剩 `defaults()` / `from()` / `describe()` / `schema()`。
- 约束由 `ServerConfigNamingTest.theConfigIsOnlyEverReadFromAServer` 与
  `noMainCodeReadsTheProcessWideAccessors` 在构建期守住。

`Reclaimable.reclaimIdle()` 的签名改为 `reclaimIdle(ServerConfig config)`：空闲清扫是**某台
服务器**发起的一次 pass，过期门槛就该用那台服务器的配置，否则一个挂在两台不同配置服务器上的
handler 会按它恰好读到的快照来淘汰。实现方加参数即可，语义不变。

`ProxyHandler` 的五个进程级常量与两个可变 static 测试钩子进入注册表，成为可配置键
（下方两张表的键名都省略 `beeico.bixi.` 前缀，完整键名见 README.md 的键表）：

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
`ServerBuilder.config(...)` / `-Dbeeico.bixi.proxy.*` 设置一次。

同样从私有常量变成可配置键的还有两处，默认值同样等同旧常量：

| 旧写法 | 新键 | 默认 |
|---|---|---|
| `LeftOverInputStream.MAX_DRAIN_WAIT_MILLIS = 1000` | `connection.drainTimeout` | `1s` |
| `WebSocket.CLOSE_HANDSHAKE_TIMEOUT_MILLIS = 10_000` | `webSocket.closeHandshakeTimeout` | `10s` |

## 5.0 属性改名对照（无别名，旧键启动即报错）

5.0 起键名是 `<域>.<叶子>` 的 lowerCamelCase，**量纲写在值里而不是键名里**：
`ServerConfig` 的字段与实例 getter 同步改名（进程级静态访问器已整体移除，见上一节）。旧键不再被读取，且不像历史那样
“静默落回默认值”——前缀下的未注册键与被拒绝的取值都会让 `ServerBuilder.build()` 失败，
错误把未注册的键列为“matches no setting”，在编辑距离够近时给出最像的键，并指向
`ServerConfig.describe()` 这份完整字典。**换了前缀的旧名不在本库命名空间里，不会被读到，也不会报错**：
它只是让对应设置回到默认值（例：残留的 `-Dcom.beeico.httpserver.maxConnections=4096` 会让
`connection.maxCount` 保持默认 `-1`，即不限连接数）。本分支**不保留任何旧名映射表**：旧名不会被翻译成
新键，下表只是给人对照用的。部署方的 `-D` 参数与 `Properties` 覆盖必须逐条改名（下表键名省略 `beeico.bixi.` 前缀）。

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
| `websocketAllowedOrigins` / `webSocketAllowedOrigins` | `webSocket.allowedOrigins` | 逗号分隔；`none` 只能独占一项 |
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
| `http2AutoTuneMaxWindow` / `http2AutoTuneMaxWindowBytes` | `http2.autoTuneMaxWindowSize` | 值都是字节，`524288` → `512kb`；`0`（关闭调优）→ `0b`，量纲写在值里 |
| `http2KeepAlivePingEnabled` | `http2.pingInterval` | 不再有独立开关：`false` → `-1`（不发 PING），`true` → 省略该键（默认 `5s`） |
| `http2PingIntervalMillis` | `http2.pingInterval` | `5000` → `5s`；`<=0` 曾表示关闭 → `-1` |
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
- **关闭有两种写法**：有独立开关的键翻开关；没有开关的键用该量纲自己的边界值。二者都由启动校验兜住，
  不再接受“特殊值 + 回退”的旧通道。

| 旧写法（关闭） | 新写法 |
| --- | --- |
| `idleReclaimQuietSeconds=0` | `idleReclaim.enabled=false`（默认 `true`） |
| `idleReclaimGcPauseMillis=0` | `idleReclaim.gcEnabled=true` 才生效，默认 `false`；`idleReclaim.gcPauseDuration` 默认由 `0` 改为 `500ms` |
| `http2AutoTuneMaxWindow=0` / `http2AutoTuneMaxWindowBytes=0` | `http2.autoTuneMaxWindowSize=0b`（上限为 0 即不调优，量纲必须写在值里） |
| `http2PingIntervalMillis<=0` | `http2.pingInterval=-1`（不发 PING，间隔本身必须带单位） |

- **写在已关闭开关后面的子键会被拒绝**：`idleReclaim.gcEnabled=false` 同时设 `idleReclaim.gcPauseDuration=9s`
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

## 构建

Maven：`mvn package` 产出主 jar、sources 与 javadoc jar；`mvn -Prelease deploy` 发布到 Maven Central。
构建要求 JDK 25（`--release 25`，Maven enforcer 在低版本上提前失败）。
