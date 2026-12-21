# 5.0 配置与 API（无兼容层）

5.0 是一次完全自有化的破坏性发布：包名与 JPMS 模块是 `com.beeico.bixi`，Maven 坐标是
`com.beeico:beeico-bixi-server`，系统属性前缀是包名去掉反向域名头 `com.`，即 `beeico.bixi.`。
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
  非法值在 `ServerBuilder.build()` 一次性报错，详见下方「取值约定」。

## 命名规则

只有一条，写在 `ConfigKey` 注册表里；错误文案、`ServerConfig.describe()`、构建期生成的
`META-INF/spring-configuration-metadata.json`（IDE 补全用，不入库）与 README 键表都是它的四次渲染，
不是四次决定。

- 键是 `<域>.<叶子>` 的 lowerCamelCase。域段说明归属：`connection` / `request` / `form` /
  `webSocket` / `http2` / `idleReclaim` / `proxy` / `ssl` / `dispatch`；裸叶子（不带域段）启动即拒。
- 叶子以量纲结尾：`Size`、`Count`、`Timeout`、`Interval`、`Duration`、`Enabled`，外加 `Policy`
  和唯一的列表键。**后缀就是校验器**——它选取值语法、哨兵策略和合法区间，所以量纲写在值里而不是键名里。
- 前缀由 `ConfigKey.PREFIX` 一处书写，`thePrefixIsThePackageWithoutItsReverseDnsHead` 把它与包名
  绑在一起：挪包必然带动键名，否则构建失败。
- **没有别名表、没有旧名翻译、没有映射文档**。本库只读 `beeico.bixi.` 下的键：前缀下写错的键名是一次
  启动失败（列出全部问题，编辑距离够近时给出最像的键，并指向 `describe()` 这份字典）；前缀外的名字
  根本不被读取，对应设置就保持默认值——部署方的 `-D` 参数与 `Properties` 覆盖只需按 README 键表书写。

## 5.0 移除的全局配置入口（改为按服务器读取）

`ServerConfig` 不再提供任何按键名的 `static` 访问器。它们读的是进程级快照，答案取决于哪台服务器
先启动，而不是当前这条连接属于谁：本分支上三处真实缺陷都出自这个形状（代理的上游头数上限、
`BufferedWebSocket` 的 drain 线程池、h2 帧体池的桶尺寸）。

- handler 侧：`exchange.config()`；连接层：`server.config()`。
  `HttpExchange.config()` 在 5.0 是**抽象方法**：原先那个返回进程级快照的 `default` 已经删掉，
  自己实现 `HttpExchange` 的适配器与测试替身必须说出这条 exchange 属于哪台服务器
  （脱离服务器跑的测试就返回 `ServerConfig.defaults()`）。
- 确实没有服务器的调用方（脱离服务器单独跑解析器）用 `ServerConfig.defaults()` 取快照，
  再传给带 `ServerConfig` 参数的重载。
- 每个键只有实例 getter（如 `getRequestMaxHeaderCount()`），`ServerConfig` 的 `public static` 只剩
  `defaults()` / `from()` / `describe()` / `schema()` 四个方法与一个哨兵常量 `UNLIMITED`（值 `-1`，
  用于让哨兵不散落成字面量，不读任何配置）。
- 约束由 `ServerConfigNamingTest.theConfigIsOnlyEverReadFromAServer` 与
  `noMainCodeReadsTheProcessWideAccessors` 在构建期守住。

`Reclaimable.reclaimIdle()` 的签名改为 `reclaimIdle(ServerConfig config)`：空闲清扫是**某台
服务器**发起的一次 pass，过期门槛就该用那台服务器的配置，否则一个挂在两台不同配置服务器上的
handler 会按它恰好读到的快照来淘汰。实现方加参数即可，语义不变。

原先硬编码在 handler 与连接层里的默认值（代理的上游连接/响应/空闲池预算、WebSocket 的帧与消息
上限、SSL 握手超时等）全部进了注册表，默认值等同旧常量、行为无变化；测试与部署一律改走
`ServerBuilder.config(...)` 或 `-Dbeeico.bixi.<域>.<叶子>`，不再改写静态字段。

## 取值约定（后缀选校验器，哨兵归一，开关归真）

- **除 `Count`（裸整数）与 `Enabled`（`true`/`false`）外，取值必须带显式单位**：
  `Size` 用 `b`/`kb`/`mb`/`gb`（1024 进制），时间用 `ms`/`s`/`m`/`h`/`d`。
  `connection.bufferSize=16384` 会被拒绝，错误同时列出该键支持的单位、区间、默认值与用途。
- **`-1` 是全项目唯一的“不限”**，且必须裸写；只在“上限”角色的键上合法，
  写给速率或工作预算（`connection.bufferSize=-1`）报错。带单位的 `-1b`/`-1ms` 也不再被折算成哨兵，
  而是一次文法错误——`-1` 是一个词，不是一个量。
- **`0` 在受限的数值键上是受保护值**：设 `0` 直接启动失败，**裸 `0` 与带单位的 `0b`/`0ms` 一律拒绝**，
  不给“近似合法”的第三种写法留缝。拒绝语按这个角色真正能关的方式给指引，按角色分三类：
  - 有“不限”选项的键（`connection.maxCount`、`connection.maxIdleCount`、`request.maxBodySize`、`request.timeout`、
    `form.maxSize`、`form.maxParamCount`、`form.maxMultipartFieldSize`、`webSocket.maxBufferedSize`、
    `http2.maxConcurrentStreamCount`、`http2.pingInterval`、`http2.maxHeaderListSize`）
    指向裸 `-1`；
  - 其余数值键只是一份预算，没有“不限”这一选项：有开关的指向 `xxxEnabled = false`，
    两者都没有的（`connection.bufferSize`）只报自己的下限 `512b`，不指向不存在的开关；
  - `0` 本身有意义的键（`connection.drainSize`、`http2.headerTableSize`、
    `idleReclaim.minReturnSize`、`http2.autoTuneMaxWindowSize`）不受保护，`0` 与 `0b` 都按字面生效；
    挂在已关闭开关后面的子键仍会因“不可能生效”被拒。
- **关闭只有两种写法**：有独立开关的键翻开关；没有开关的键用该量纲自己的边界值（例如调优上限写
  `http2.autoTuneMaxWindowSize=0b`，PING 间隔写 `http2.pingInterval=-1`）。二者都由启动校验兜住。
- **写在已关闭开关后面的子键会被拒绝**：`idleReclaim.gcEnabled=false` 同时设 `idleReclaim.gcPauseDuration=9s`
  报错，因为那条取值不可能生效；错误指明要翻哪个开关。一个错误只报一次：开关本身拼错时只报开关，
  子键自己的值被拒时只报子键（也不会再拿它回落后的默认值去和别的键比对），
  一行列表里两个错 token 也只报一行；同一行不会打印两个块。
- **默认值本身按同一语法书写**，注册表里每个键的默认值都通过它自己的文法回读（守门用例覆盖）。
- **非法值在服务器构造时报错**（`ServerConfig.validate()`，`ServerBuilder.build()` 与直接创建同一条路），一次列出全部问题键；
  不再有“告警 + 回退默认值”这条通路，非数字值同样是一次拒绝。静态初始化仍保证不抛异常，
  拒绝只落到 `violations()`。
- **硬区间不被静默夹紧**，越界即启动失败：`connection.bufferSize ≥ 512b`、
  `http2.maxFrameSize ∈ [16384b, 16777215b]`（RFC 9113 的 24 位帧长度字段）、
  `http2.connectionWindowSize ≥ 65535b`（RFC 9113 初始窗口）、`http2.initialWindowSize ≥ 1b`（广播的窗口就是流唯一会拿到的额度，0 会停摆所有带 body 的请求）、
  `http2.headerTableSize ≥ 0b`、`connection.drainSize ≥ 0b`、`idleReclaim.minReturnSize ≥ 0b`。
- **字节上限是 `long`**：`form.maxSize`、`form.maxMultipartFieldSize`、`webSocket.maxBufferedSize`、
  `webSocket.maxFrameSize`、`webSocket.maxMessageSize`。
  `connection.bufferSize` 是 `int`——它直接用于 `new byte[]` 分配，不是上限而是尺寸。

## 构建

Maven：`mvn package` 产出 `beeico-bixi-server-<version>.jar` 与 sources、javadoc jar；
`mvn -Prelease deploy` 发布到 Maven Central。构建要求 JDK 25（`--release 25`，
Maven enforcer 在低版本上提前失败）。
