# beeico-bixi-server (com.beeico.bixi)

零依赖的自有 API HTTP 服务器，开发期使用 **JDK 25**、运行期只需 **JRE 25**；使用 JDK 25 的虚拟线程，但不依赖 `jdk.httpserver` 模块、JDK SPI 或 `--add-opens`。

## 特性

- **HTTP/1.1**：完整实现，支持 keep-alive、pipelining、chunked、trailer
- **HTTP/2**：[RFC 9113](https://www.rfc-editor.org/rfc/rfc9113.html) 合规（h2c + ALPN），含 HPACK Huffman 编解码、流控、多路复用
- **WebSocket**：基于 nanohttpd 修改的 RFC 6455 实现
- **代理**：[ProxyHandler](https://github.com/dylan-tao/httpserver/blob/main/src/main/java/com/beeico/bixi/extras/ProxyHandler.java) 支持 HTTP 转发（含 chunked 请求体）、HTTPS 上游与 CONNECT 隧道；上游响应 trailer 不转发（服务端无 trailer 发射 API，缓冲会引入内存/延迟成本）。**不支持 Upgrade/101 隧道**：非 `h2c` 的 `Upgrade` 请求直接回 `501`；`h2c` 是 RFC 7540 §3.2 的机会型升级提议，按规范忽略并正常转发（JDK `HttpClient` 明文请求默认携带）；`Upgrade` 作为逐跳头剥离后不会透传，上游若仍返回 `101` 视为协议错误，回 `502` 并丢弃上游连接，绝不向客户端先发 `101` 再等最终响应
- **虚拟线程原生**：默认执行器即虚拟线程；JEP 491 后 monitor 锁不再 pin 虚拟线程，连接/请求热路径以无锁 CAS 与短临界区的 `synchronized` 为主，无阻塞的全局锁
- **零依赖**：仅依赖 JDK 标准库，无任何第三方库（jar 约 430KB）

## 当前性能特征

- h1 keep-alive 稳态约 **10 万 rps**（32 线程长跑，服务端 CPU ~583%/16 核）
- 与 JDK 25 内建 `HttpServer` 对照（8 核 macOS、JDK 25、wrk t4/c64）：h1 吞吐持平（回环已达平台 syscall 地板，裸 socket 无解析基线的 94–97%），h1 bulk64k **+15%**（writev 合并路径），**GC 暂停次数 -64%**（同负载 189 vs 530 次，256MB 堆），头块解析 2–3×、管道化 4.5×
- h2 mux8 零业务 `/hello` 约 **23 万 rps**；生产形态通常是 nginx 终止 h2 后以 HTTP/1.1 keep-alive 转发，业务瓶颈在客户端/业务逻辑
- h2c prior-knowledge 与 h2 over TLS 配对 A/B（4 连接 × 8 流，20 万请求/轮 × 4 轮）：**107,423 rps** vs **29,573 rps**，TLS 慢 **3.63×**；这是部署选择，不是代码优化
- 性能收益来自整体删除每请求机制，而非协议栈微优化；微优化收益普遍落在测量噪声内
- 可复现压测与边界回归脚本见 [src/test/bench/README.md](src/test/bench/README.md)

## Maven

[![Maven Central](https://img.shields.io/maven-central/v/com.beeico/beeico-bixi-server.svg?label=Maven%20Central)](https://mvnrepository.com/artifact/com.beeico/beeico-bixi-server)

```xml
<dependency>
  <groupId>com.beeico</groupId>
  <artifactId>beeico-bixi-server</artifactId>
  <version>使用徽章中的版本号（去掉前缀 v）</version>
</dependency>
```

坐标是 `com.beeico:beeico-bixi-server`，包名与模块名是 `com.beeico.bixi`，系统属性前缀是 `beeico.bixi.`。前缀就是包名去掉反向域名头 `com.`，配置文件里的键名和代码里的包名是同一个名字读两面。

**要求 JDK 25+**。构建命令：

```bash
mvn package
mvn -Prelease deploy
```

`mvn package` 产出 `beeico-bixi-server-<version>.jar` 与 sources、javadoc jar；`mvn -Prelease deploy` 发布到 Maven Central。构建使用 `--release 25`，Maven enforcer 在低版本上提前失败。

## 快速开始

核心 jar 是**库**：没有 `main` 方法，也没有 `Main-Class`，不能直接 `java -jar` 启动。`main`、参数解析、配置加载和 handler 注册都属于上层应用。推荐用 `ServerBuilder` 初始化：

```java
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerLifecycle;

ServerLifecycle server = ServerBuilder.http()
    .host("0.0.0.0")
    .port(8000)
    .context("/", exchange -> { /* 业务 handler */ })
    .build();

server.start();
// ... 应用生命周期 ...
server.stop(java.time.Duration.ofSeconds(2));
server.awaitTermination();
```

`ServerLifecycle` 暴露 `start()`、`stop()`、`stop(Duration)`、`awaitTermination()`、`isRunning()`、`address()`，并继承 `AutoCloseable`（`close()` 等价于立即 `stop()`）。`ServerBuilder` 是推荐/默认的创建入口；`ServerOptions` 只控制生命周期。传输/协议调优的默认值来自进程级 `-Dbeeico.bixi.*` 系统属性，按服务器隔离时用 `ServerBuilder.config(ServerConfig)` 传入一份快照覆盖它。

### JRE25 运行验证

核心 jar 不含 `main`，因此运行验证使用测试树里的 `Jre25Smoke`，并用 `jlink` 构造只含 `java.base` 与 `java.management` 的最小镜像：

```
MVN=/path/to/apache-maven-3.9.10/bin/mvn \
JAVA_HOME="$(/usr/libexec/java_home -v 25)" \
bash src/test/jre25/verify-jre25.sh
```

脚本会先 `clean package`，检查 jar 中无 `META-INF/services`、无 `Main-Class`、无已删除类型，并显式断言 `module-info.java` 只有 `requires java.management` 这一条、`jdeps -s` 只输出 `java.base` 与 `java.management`；随后用最小 JRE25 镜像编译并运行 `Jre25Smoke`，验证真实请求与生命周期。该脚本已接入 CI（`JRE25 decoupling gate`）。

### 示例

```java
import java.io.IOException;
import java.io.OutputStream;

import com.beeico.bixi.api.HttpExchange;
import com.beeico.bixi.api.HttpHandler;
import com.beeico.bixi.api.ServerBuilder;
import com.beeico.bixi.api.ServerLifecycle;

public class Test {
    static void main(String[] args) throws Exception {
        ServerLifecycle server = ServerBuilder.http()
            .host("0.0.0.0")
            .port(8000)
            .context("/", new MyHandler())
            .build();
        server.start();
    }

    static class MyHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            byte[] bytes = "This is the response".getBytes();
            var contentLength = bytes.length == 0 ? -1 : bytes.length;
            try (OutputStream os = exchange.getResponseBody()) {
                exchange.sendResponseHeaders(200, contentLength);
                os.write(bytes);
            }
        }
    }
}
```

## API 总览

模块名 `com.beeico.bixi`（JPMS）。导出 4 个包，依赖 `java.base` 加 `java.management`（只有 deep-idle 归还堆那一步读 MXBean，见 `idleReclaim.gcEnabled`）；不依赖 `jdk.httpserver`、`JDK SPI` 或 `--add-opens`。完整契约见 javadoc jar。

| 包 | 内容 |
|---|---|
| `com.beeico.bixi.api` | 自有 API：`AbstractHttpServer`、`AbstractHttpsServer`、`ServerLifecycle`、`ServerBuilder`、`ServerOptions`、`ServerConfig`、`HeaderMap`、`ResponseDescriptor`、`AbstractFilter`、`AuthFilter`、认证与 exchange 类型 |
| `com.beeico.bixi.extras` | 工具：`StaticFileResponder`（零拷贝）、`FormParser`、`MultipartFormParser`、`QueryParameters`、`CharsetExtractor`、`ProxyHandler` |
| `com.beeico.bixi.websockets` | RFC 6455：`AbstractWebSocketHandler`、`AbstractWebSocket`、`AbstractBufferedWebSocket`、`WebSocketFrame`、`CloseFrame`、`CloseCode`、`OpCode`、`WebSocketHandshake`、`WebSocketState`、`WebSocketException` |
| `com.beeico.bixi.http2` | h2 类型：`Http2ErrorCode`（错误码枚举）、`Http2Exception` |

`com.beeico.bixi`、`com.beeico.bixi.internal`、`com.beeico.bixi.api.internal`、`com.beeico.bixi.http2.frame`、`com.beeico.bixi.http2.hpack`、`com.beeico.bixi.http2.internal` 均为非导出实现包；`HttpConnection`、`Http2ExchangeImpl`、`ServerFacadeImpl`、`HttpsServerImpl` 等实现类不构成 API。

### 认证（AuthFilter）

自有 `AbstractAuthenticator` 作为 middleware 挂到 context：

```java
ServerBuilder.http()
    .context("/api", handler)
    .middleware("/api", new AuthFilter(new MyBasicAuthenticator("realm")))
    .build();
```

`AuthFilter` 继承自有 `AbstractFilter`：通过认证后直接把 `Principal` 设置到 exchange 上，业务 handler 可用 `getPrincipal()` 读取。认证失败时按自有 `AbstractAuthenticator` 语义返回重试响应（如 401 + WWW-Authenticate）。

### 表单解析（extras）

```java
// 请求的 charset（Content-Type 头 + RFC 2046 默认规则）
String charset = CharsetExtractor.charset(exchange.getRequestHeaders());

// application/x-www-form-urlencoded
Map<String, List<String>> params = FormParser.parse(charset, exchange.getRequestBody(), exchange.config());

// multipart/form-data（文件落盘到 storage 目录，data 为内存字段）
Map<String, List<MultipartFormParser.Part>> parts = MultipartFormParser.parse(charset, contentType,
    exchange.getRequestBody(), storagePath, exchange.config());
for (var part : parts.get("upload")) {
  // part.contentType() / part.filename() / part.data()（内存）/ part.file()（落盘）
}

// 查询串
QueryParameters qp = QueryParameters.decode(charset, exchange.getRequestQuery());
String first = qp.getFirst("q");
```

上限取自**该服务器自己的** `ServerConfig` 快照，所以在 handler 里要传 `exchange.config()`。不带 config 的重载读进程级 `ServerConfig.defaults()`，只给“根本没有服务器”的调用（脚本、测试夹具）用。

属性上限（防 DoS）：`form.maxSize`（1MB）、`form.maxParamCount`（1000）、`form.maxMultipartFieldSize`（1MB）、`form.maxPartHeaderLineSize`（64KB，单个 part 的一行头部）、`form.maxPartHeaderCount`（100，单个 part 的头部行数）、`form.maxTrackedFileCount`（10000，退出清理登记表记住的上传文件数）见参数表；multipart 的分块与推回缓冲按 `connection.bufferSize`（16KB）取。`SimpleFileServer`（测试源码树 `src/test/extras/`，非发布 API）演示了 FormParser/QueryParameters/CharsetExtractor 的组合用法。

### 简单文件服务器

`SimpleFileServer` 的 `main` 只存在于测试源码树 `src/test/extras/`，用于基本测试（下载、echo、hello），不属于发布 jar 的 API：

```
mvn -q compile test-compile exec:java -Dexec.mainClass=SimpleFileServer -Dexec.classpathScope=test
```

真实应用应把自己的 `main` 放在应用层，用 `ServerBuilder` 初始化本库。

### 零拷贝文件响应（sendfile）

静态文件响应走 `extras.StaticFileResponder`，普通 h1 连接上由内核 `FileChannel.transferTo` 直通 socket——文件字节不经过用户态拷贝，handler 线程零参与：

```java
// handler 内：
StaticFileResponder.serve(exchange, path, "application/octet-stream");
// 不走零拷贝时：exchange.responseBody().sendFile(path)
```

约束：声明的 Content-Length 必须等于文件大小（`serve` 自动计算）；声明后 handler 不得再写响应体。h2 与 TLS 连接自动回退为常规流式发送（h2 的 DATA 帧封装无法直通 socket），语义不变。

## WebSocket

继承 `AbstractWebSocketHandler` 并注册端点：

```java
AbstractHttpServer server = ServerBuilder.http().build();
HttpHandler h = new EchoWebSocketHandler();
AbstractHttpContext c = server.createContext("/ws", h);
```

更多示例见 [websocket 测试目录](https://github.com/dylan-tao/httpserver/tree/main/src/test/java/com/beeico/bixi/websockets)。底层 API 来自 [nanohttpd](https://github.com/NanoHttpd/nanohttpd)。

### 回调契约（WebSocket）

`AbstractWebSocketHandler.openWebSocket(exchange)`（`protected` 抽象方法）返回你的 `AbstractWebSocket` 子类实例，四个回调：

| 回调 | 必须覆写 | 线程 | 说明 |
|---|---|---|---|
| `onOpen()` | 否 | 连接 VT | 连接建立后调用一次 |
| `onClose(code, reason, initiatedByRemote)` | **是** | 恰好一次 | 可能在连接 VT / drain 线程 / 关闭看门狗 Timer 线程上触发；`initiatedByRemote` 区分本地/远端发起 |
| `onMessage(WebSocketFrame)` | **是** | 连接 VT | 完整消息（分片已聚合；PONG 帧走 `onPong`，PING 自动应答，CLOSE 走关闭握手） |
| `onPong(pong)` | 否 | 连接 VT | 心跳响应 |

发送 API：`send(String)` / `send(byte[])` / `sendFrame(frame)` / `ping(payload)` / `isOpen()`。发送 API 内部已加锁串行化；回调之外的线程发送可能与读循环/关闭握手争锁而阻塞，需要不阻塞时用 `AbstractBufferedWebSocket`（其内部队列 + drain 线程代管并发发送，背压上限 `webSocket.maxBufferedSize`）。

工具类型：`WebSocketFrame.binary2Text/text2Binary`（UTF-8 编解码）、`CloseFrame`（关闭帧构造/解析）、`CloseCode`（RFC 6455 关闭码枚举，`find(int)` 反查）、`OpCode`（帧类型，`isControlFrame()`）。静态谓词 `AbstractWebSocketHandler.isWebsocketRequested(headers)` 供自定义升级路由复用握手检测。

### h2 公共类型

`Http2ErrorCode` 是全部 RFC 9113 错误码枚举（`getValue()`/`getEnum(int)`）。`Http2Exception` 携带错误码，但只用于内部帧与 HPACK 解析失败，不会抛给 handler；handler 侧仍按 `IOException` / 运行时异常处理。

## 日志

使用 [Java System Logger](https://docs.oracle.com/en/java/javase/19/docs/api/java.base/java/lang/System.Logger.html)。服务器核心日志使用固定 logger 名 `com.beeico.bixi`（不在 JUL LogManager 里为每个服务器实例注册新 logger 名，避免反复创建/停止服务器时 logger 对象常驻），每条自动带实例前缀 `[http|https <本地地址:端口> #<实例序号>]`，同一 JVM 内的多个服务器实例可直接区分；其余组件按包使用 `com.beeico.bixi.ProxyHandler`、`com.beeico.bixi.MultipartFormParser`、`com.beeico.bixi.ServerListener`、`com.beeico.bixi.http2`、`com.beeico.bixi.websockets` 等 logger 名，不带实例前缀。

## 命名约定

类名：

1. 类名描述当前主要职责；名实不符才改，审美调整不改。
2. 禁止 Util / Helper / Common / Misc / Tool。
3. 缩写按单词：Http、Tls、Hpack、Id、Ip。
4. 静态工厂优先用产品名 + of；只有多路径创建才用 Factory。
5. 导出包 public 类改名视为破坏性变更。
6. 测试类与被测类同名（JUnit Jupiter 自动发现，无需维护套件 XML）。

配置键：`<域>.<叶子>` 两段 lowerCamelCase，后缀 `Size` / `Count` / `Timeout` / `Interval` / `Duration` / `Enabled`（外加 `Policy` 与列表）是校验器；没有别名表，没有旧名翻译。

JDK 自带类型名（如 `SSLContext`、`SSLSession`）与 `com.sun.net.httpserver` 兼容的 `Https*` 名称保持原样。

## 全部可配置参数

以下参数均通过 **JVM 系统属性**（`-D`）设置。默认值来自进程级 `-Dbeeico.bixi.*` 系统属性，按服务器隔离时用 `ServerBuilder.config(ServerConfig.from(props))` 覆盖。

配置快照按服务器隔离：handler 用 `exchange.config()`，连接层用 `server.config()`；脱离服务器用 `ServerConfig.defaults()`。`ServerConfig` 不提供按键名的 `static` 访问器，`Reclaimable.reclaimIdle(ServerConfig config)` 接收所属服务器配置。

**键名语法：`<域>.<叶子>`，量纲写在值里**

键是 `域.叶子` 两段 lowerCamelCase（`connection.bufferSize`、`request.timeout`），叶子以类型后缀结尾：
`Size` / `Count` / `Timeout` / `Interval` / `Duration` / `Enabled`（外加 `Policy` 与列表）。后缀不是注释，
**它就是校验器**——决定取值语法、哨兵策略和合法区间，所以 `connection.bufferSize=16384` 会被拒绝，
而 `connection.bufferSize=16kb` 不需要任何文档就知道是字节。

| 后缀 | 量纲 | 取值写法 | 例 |
|---|---|---|---|
| `Size` | 字节 | `b` / `kb` / `mb` / `gb`（1024 进制） | `16kb`、`1mb`、`65535b` |
| `Timeout` | 时限（等到放弃） | `ms` / `s` / `m` / `h` / `d` | `60s`、`500ms` |
| `Interval` | 周期（重复执行） | `ms` / `s` / `m` / `h` / `d` | `10s`、`5s` |
| `Duration` | 时长（条件需保持多久） | `ms` / `s` / `m` / `h` / `d` | `360s`、`6s` |
| `Count` | 个数 | **裸整数**，带单位反而报错 | `200`、`1000` |
| `Enabled` | 开关 | **只接受 `true` / `false`（大小写不敏感）** | `true` |
| `Policy` / 列表 | 枚举 / 集合 | 闭集取值 / 逗号分隔的源；`none` 独占一项，不与源混写、也不接受空项或尾逗号 | `requireMatch` |

- **只有 `Count` 允许裸数字**：数量没有量纲可言。其余数值键必须带显式单位，缺失即启动报错。
- **`-1` 是全项目唯一的“不限”**，且必须**裸写**（`request.timeout=-1`）；它只在语义上存在上限的地方合法，写给一个速率或一份工作预算（`connection.bufferSize=-1`）会被拒绝。带单位的 `-1b`/`-1ms` 同样拒绝：`-1` 是一个词而不是一个量，不会被折算成“不限”。
- **`0` 在受限的数值键上是受保护值**（零上限读起来像“不设限”，实际是拒绝一切），裸 `0` 与带单位的 `0b`/`0ms` 同样启动报错；错误按这个角色真正能关的方式给指引。按角色分三类：
  - 有“不限”选项的键（`connection.maxCount`、`connection.maxIdleCount`、`connection.writeTimeout`、`request.maxBodySize`、`request.timeout`、`form.maxSize`、`form.maxParamCount`、`form.maxMultipartFieldSize`、`webSocket.maxBufferedSize`、`http2.maxConcurrentStreamCount`、`http2.pingInterval`、`http2.maxHeaderListSize`）指向裸 `-1`；
  - 其余数值键只是一份预算，没有“不限”这一选项：有开关的指向 `xxxEnabled = false`，两者都没有的只报自己的下限；
  - `0` 本身有意义的键（`connection.drainSize`、`http2.headerTableSize`、`idleReclaim.minReturnSize`、`http2.autoTuneMaxWindowSize`）不受保护，裸 `0` 与 `0b` 都按字面生效——但若该键挂在一个已关闭的开关后面，写的值仍会因“不可能生效”被拒。
- **开关一律 boolean**：`0`、`-1`、`yes`、`on` 都不是 `false` 的写法。
- **关闭只有两种写法**：有独立开关的键翻开关；没有开关的键用该量纲自己的边界值（例如调优上限写 `http2.autoTuneMaxWindowSize=0b`，PING 间隔写 `http2.pingInterval=-1`）。
- **写在已关闭开关后面的子键会被拒绝**：`idleReclaim.gcEnabled=false` 同时设 `idleReclaim.gcPauseDuration=9s` 报错，因为那条取值不可能生效；错误指明要翻哪个开关。
- **默认值本身按同一语法书写**，注册表里每个键的默认值都通过它自己的文法回读。
- **硬区间不被静默夹紧**，越界即启动失败：`connection.bufferSize ≥ 512b`、`http2.maxFrameSize ∈ [16384b, 16777215b]`、`http2.connectionWindowSize ≥ 65535b`、`http2.initialWindowSize ≥ 1b`、`http2.headerTableSize ≥ 0b`、`connection.drainSize ≥ 0b`、`idleReclaim.minReturnSize ≥ 0b`。
- **字节上限是 `long`**：`form.maxSize`、`form.maxMultipartFieldSize`、`webSocket.maxBufferedSize`、`webSocket.maxFrameSize`、`webSocket.maxMessageSize`。`connection.bufferSize` 是 `int`——它直接用于 `new byte[]` 分配，不是上限而是尺寸。
- **取值必须能兑现，否则启动即报错**：服务器构造时调用 `ServerConfig.validate()`（`ServerBuilder.build()` 与 `AbstractHttpServer` 直接创建走同一条路），一次列出全部问题，每条都打印含域名前缀的全名并给出该键支持的单位、区间、默认值与用途。静态初始化本身仍不会抛异常，拒绝只记录到 `violations()`。
- **校验只覆盖 `beeico.bixi.` 命名空间**：本库只读这个前缀下的键，前缀下写错的键名会报错并给出最像的键；前缀外的系统属性一律不属于本库配置面，不会被读取，只让对应设置保持默认。

`ServerConfig.describe()` 打印的就是这张表：每个键的 accepts / range / default / meaning / needs。`ServerConfig.schema()` 输出同源的 JSON（Spring Boot 配置元数据形状）。这份 JSON 是**构建期生成、不入库**的：`pom.xml` 里 `exec-maven-plugin` 的 `config-editor-metadata` 绑定到 `process-classes`，用 JDK 单文件源码模式跑 `src/generator/java/ConfigurationMetadataGenerator.java`，把 `schema()` 写到 `target/classes/META-INF/spring-configuration-metadata.json` 再随 jar 打包，因此 IDE 在 `.properties` 里能直接补全键名、类型、单位化默认值与 policy 枚举。生成器不在任何 test 生命周期里，也不属于源码根。`ServerConfigNamingTest` 按 `ConfigKey` 注册表守门：后缀与校验器必须配对、键名里不得再出现单位、访问器名等于路径折叠，新增键自动被覆盖。

### 核心服务器

| 属性 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `beeico.bixi.dispatch.virtualThreadEnabled` | boolean | `true` | 连接处理是否使用虚拟线程。`false` 回退到平台线程池（cachedThreadPool）。同时控制 AbstractBufferedWebSocket 的 drain 线程 |
| `beeico.bixi.connection.tcpNoDelayEnabled` | boolean | `true` | 所有 accepted socket 的 TCP_NODELAY 初值：h1 连接最终就按它走，判定为 h2 后被 `http2.tcpNoDelayEnabled` 覆盖。开启可防止 SSE/小响应的 Nagle+延迟确认 ~40ms 停顿；h1 无实测吞吐损失 |
| `beeico.bixi.http2.tcpNoDelayEnabled` | boolean | `false` | **h2 连接**的 TCP_NODELAY，在 ALPN 或明文 prior-knowledge 判定为 h2 后覆盖 `connection.tcpNoDelayEnabled`（两者不是独立开关）。默认关闭（Nagle 合并多路复用小帧写入）；开启后小帧/下载场景吞吐下降，实测约 0.5%~5%（依负载而变，未稳定复现固定比例），但单帧延迟更低。h2 SSE / RPC 低延迟场景可设 `true` |
| `beeico.bixi.connection.bufferSize` | Size | `16kb` | 连接级输入/输出缓冲大小，同时用于 h2 流缓冲池和 multipart 预读。下限 `512b`。它决定读写粒度（每次搬运多少字节），不决定额度上限。影响每连接内存 ~2×connection.bufferSize |
| `beeico.bixi.connection.maxCount` | Count | `-1`（不限） | 单台服务器的最大并发连接数（每台服务器数自己的，不跨服务器共享）。超过时明文连接先回一个 `503` 再关闭；TLS 连接在握手前无法写响应，只能直接关闭。写 `0` 视为误配，启动报错 |
| `beeico.bixi.connection.maxIdleCount` | Count | `100` | 最大空闲连接数。超过时清理器关闭最旧的空闲连接。`-1` 为不限，`0` 启动报错 |
| `beeico.bixi.connection.idleDuration` | Duration | `60s` | 连接空闲判定时长。超过此时长无活动且不在请求中的连接被清理器关闭 |
| `beeico.bixi.connection.writeTimeout` | Timeout | `-1`（不限） | 单次 socket 写阻塞且无任何进展的容忍时长。覆盖缓冲流写、writev/gather 合并写，以及 sendfile 的停滞检测（取它与既有 idle 基线的较小值）。超过后清理器关闭连接以解除阻塞写（阻塞写没有 OS 超时）。粒度是**单次写调用**（约一个 `connection.bufferSize` 或响应分片）的总耗时，不是字节级静默；慢速但持续推进的客户端若单次写耗时超过该值也会被断开，因此应设为明显大于 `connection.bufferSize`/期望吞吐。默认 `-1` 关闭：普通交换已由 `request.timeout` 约束，此项覆盖隧道与长响应。下限 `1ms` |
| `beeico.bixi.idleReclaim.enabled` | boolean | `true` | 深度空闲回收总开关。`false` 时不再排队该次回收（不清 HPACK 缓存、不扫 `Reclaimable`、更不触发 GC） |
| `beeico.bixi.idleReclaim.quietDuration` | Duration | `360s` | 深度空闲回收窗口。服务器持续无请求分发到达该时长后，一次性释放跨连接的状态：HPACK 首字符大小写缓存，以及实现 `Reclaimable` 的已注册 handler（如 `ProxyHandler` 的上游连接池）。每次进入空闲只执行一次，请求恢复即取消。必须 `> 0`，关闭用 `idleReclaim.enabled=false` |
| `beeico.bixi.idleReclaim.gcEnabled` | boolean | `true` | 是否允许那次深度空闲回收把堆归还操作系统（显式 `System.gc()`）。默认开启：成本是进程级 safepoint，可用 `false` 关闭 |
| `beeico.bixi.idleReclaim.gcPauseDuration` | Duration | `6s` | `idleReclaim.gcEnabled=true` 时愿意为一次压缩 committed 堆的显式 GC 付出的停顿上限。仅在 G1 上生效，且只有自上次回收后 committed 堆又增长达到 `idleReclaim.minReturnSize` 才发起。发起前会重新确认服务器此刻无在途请求。ZGC/Shenandoah 自行归还、Serial/Parallel 不归还，因此不触发。一旦测到停顿超出预算、或请求被 `-XX:+DisableExplicitGC` 吞掉，整个进程内不再尝试。必须 `> 0`，关闭用 `idleReclaim.gcEnabled=false` |
| `beeico.bixi.idleReclaim.minReturnSize` | Size | `64mb` | 上面那次显式 GC 的收益门槛：自上次回收以来 committed 堆至少要增长这么多才值得再付一次停顿。衡量的是“这次能拿回多少”，不是空闲空间。`0b` 合法，表示只要不低于上次结算的水位即可发起 |
| `beeico.bixi.connection.cleanerInterval` | Interval | `10s` | 清理器运行周期 |
| `beeico.bixi.connection.drainSize` | Size | `64kb` | handler 未读完请求体时，连接复用前最多排空的字节数。超过则关闭连接（防走私）。这是**字节预算**而非缓冲区尺寸：每轮按剩余量裁剪，与 `connection.bufferSize` 没有大小关系要求。`0b` 合法（不排空、直接关闭连接），负值启动报错 |
| `beeico.bixi.connection.drainTimeout` | Timeout | `5s` | 一次排空最多等多久。有界的阻塞读：不设上限时，一个只发了一半请求体的客户端能把 keep-alive 连接与其后的线程一直占住。等不满就放弃复用、关闭连接。下限 `1ms`，写 `0` 报错。**不涵盖**连接已在关闭时的 250ms 固定等待 |
| `beeico.bixi.request.timeout` | Timeout | `60s` | 请求处理最长允许时间。超时的请求其连接被清理器关闭。`-1` 表示不限，`0` 启动报错 |

### 请求限制（防 DoS）

| 属性 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `beeico.bixi.request.maxLineSize` | Size | `8kb` | 请求行最大字节数。超过返回 414；单个头行超过返回 431 |
| `beeico.bixi.request.maxHeaderCount` | Count | `200` | 请求头最大数量。超过返回 400 |
| `beeico.bixi.request.maxHeaderBlockSize` | Size | `8kb` | 请求头总字节数上限（请求行 + 全部头 + 空行累计）。默认对齐 Tomcat/Jetty/Netty，覆盖 15–20 个浏览器头。这是一份预算而非上限，`-1` 与 `0` 都会启动报错（最下界 `128b`）；超过返回 431 |
| `beeico.bixi.request.maxBodySize` | Size | `1mb` | 请求体最大字节数。声明超限的 `Content-Length` 返回 413；chunked/h2-DATA 边读边超限时 h1 终止交换、h2 复位流（防超大 body 占用内存）。`-1` 为不限，`0` 启动报错 |
| `beeico.bixi.connection.headerPoolingEnabled` | boolean | `true` | 连接级复用请求/响应头表，避免 keep-alive 每请求分配 `keys[]/values[]`。**默认开启**：应用不得在 exchange 关闭后保留 `getRequestHeaders()` 返回的对象；需要快照语义时设 `false` |

### SSL

| 属性 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `beeico.bixi.ssl.handshakeTimeout` | Timeout | `30s` | SSL 握手超时。下限 `1ms`、上限 `2147483647ms`（该值会收窄成 socket 的 int 超时，上限保证收窄无损）。超时的连接被关闭，防止恶意客户端永久占用线程 |

### HTTP/2

| 属性 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `beeico.bixi.http2.overSslEnabled` | boolean | `false` | 通过 SSL/ALPN 协商启用 HTTP/2 |
| `beeico.bixi.http2.overPlaintextEnabled` | boolean | `false` | 在非 SSL 连接上启用 HTTP/2（需客户端 prior-knowledge，即直接发送 h2 preface）。RFC 9113 已弃用 upgrade 机制故不支持 |
| `beeico.bixi.http2.platformReaderEnabled` | boolean | `false` | h2 连接 reader 使用独立平台线程执行器（handler 仍在常规执行器）。**仅适合长连接高多路复用**（mux8 A/B +9.3%）；短连接每连接新建 OS 线程，12 轮 A/B **-28.6% rps**，务必保持 off |
| `beeico.bixi.http2.maxFrameSize` | Size | `16kb` | 本端通告的 SETTINGS_MAX_FRAME_SIZE。出站帧按对端通告值拆分。合法区间 `16384b`–`16777215b`（RFC 9113 的 24 位帧长度字段），区间外启动报错 |
| `beeico.bixi.http2.initialWindowSize` | Size | `65535b` | 流级流控初始窗口大小。影响单流上传吞吐。最小 `1b`：本键广播的窗口就是流补充器唯一会授予的额度，`0` 会让所有带 body 的请求停摆，启动即拒 |
| `beeico.bixi.http2.connectionWindowSize` | Size | `65535b` | 连接级流控窗口大小。下限 `65535b`（RFC 9113 初始窗口），低于则启动报错 |
| `beeico.bixi.http2.autoTuneMaxWindowSize` | Size | `512kb` | 接收窗口自动调优上限（字节）。持续发送的连接/流按活跃度倍增其通告窗口直至该上限（空闲对端维持配置窗口）；流级增长信用随 handler 消费释放，慢 handler 不放大窗口。`0b` 即关闭自动调优（窗口固定为配置值），该键允许 `0`，裸 `0` 与 `0b` 同义 |
| `beeico.bixi.http2.maxConcurrentStreamCount` | Count | `128` | 每连接最大并发流数。超过时新流收 REFUSED_STREAM（客户端可重试）。`-1` 为无限。128 对齐 nginx/Jetty |
| `beeico.bixi.http2.maxHeaderBlockSize` | Size | `128kb` | 单个头块（HEADERS+CONTINUATION 累计）最大字节数。超过返回 ENHANCE_YOUR_CALM（防 CONTINUATION 洪水）。这是一份预算而非上限：头块长度直接与它比较，`-1` 与 `0` 都会启动报错（最下界 `1b`） |
| `beeico.bixi.http2.headerTableSize` | Size | `4kb` | 本端通告的 SETTINGS_HEADER_TABLE_SIZE（对端 HPACK 动态表大小）。增大可降低头压缩率开销但增加对端内存。`0b` 即对端不使用动态表（纯静态表+字面量编码），该键允许 `0`，裸 `0` 与 `0b` 同义 |
| `beeico.bixi.http2.maxHeaderListSize` | Size | `64kb` | 本端通告的 SETTINGS_MAX_HEADER_LIST_SIZE（对端允许发送的头列表上限） |
| `beeico.bixi.http2.flushDelayEnabled` | boolean | `true` | 默认 `true`：推迟 flush 让流水线响应合并成帧写出。设 `false` 则每帧写后立即 flush（低延迟模式）。影响依负载而变：小帧多路复用与单流下载下两者差异约 ±2%，大响应多路复用（如 8 路并发 1MB）下 `false` 吞吐可高 12%~15%；SSE / RPC 低延迟场景建议 `false`。与 `tcpNoDelayEnabled` 存在交互，建议成对压测后选择 |
| `beeico.bixi.http2.preRenderedInlineEnabled` | boolean | `true` | 默认 `true`：预渲染响应在 h2 连接 reader 线程内联执行（不提交每流虚拟线程；需无请求体且该 context 无用户 filter/认证器）。`false` 则一律走常规执行器派发路径，供压测 A/B 对比 |
| `beeico.bixi.http2.pingInterval` | Interval | `5s` | 空闲 h2 连接的 keepalive PING 间隔（同时是死连接探测：PING 失败即关闭连接）。间隔必须带单位，`-1` 即关闭探测（不排 PING 任务，死连接由空闲清理器兜底，行为同 h1）。间隔直接决定空闲唤醒成本与死连接检出时间（约 2× 该值） |

### 反向代理（extras ProxyHandler）

这些值属于收到请求的那台服务器：一个 `ProxyHandler` 挂到两台服务器上时，各自的连接、响应与隧道上限分别生效，空闲上游池由碰到它的那台服务器按自己的配置修剪。

| 属性 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `beeico.bixi.proxy.connectTimeout` | Timeout | `30s` | 与上游目标建立 TCP/TLS 连接的上限，转发与 CONNECT 隧道都用它。上游卡住时不会永久占住 handler 线程 |
| `beeico.bixi.proxy.tcpNoDelayEnabled` | boolean | `true` | 代理向上游拨出的每个 socket 开启 TCP_NODELAY——转发复用的连接和 CONNECT 隧道都算。关掉的代价是 Nagle 把转发出站的请求头或回站的响应头压住一个 ack 才发。与 `connection.tcpNoDelayEnabled` 管的是两个 socket（那条是面向客户端的接收侧），互不影响 |
| `beeico.bixi.proxy.upstreamResponseTimeout` | Timeout | `60s` | 转发请求（含请求体）**完整写出后**上游每次读取的静默上限。逐次读取的空闲界限、非响应总时限：慢速上传与慢速但持续输出的下载都不会被它切断，只切断收完请求后装死的上游 |
| `beeico.bixi.proxy.tunnelSilenceDuration` | Duration | `30s` | 客户端半关闭后，CONNECT 隧道允许连续静默多久再被拆掉（关闭是解开已卡在 read 里的 pump 的唯一可靠手段）。看门狗按同一周期唤醒，任何读写进展都会重置计时。界定的是静默而非总时长，慢速持续流不受影响 |
| `beeico.bixi.proxy.maxIdlePerHostCount` | Count | `8` | 每个上游 host:port 保留的空闲 keep-alive 连接数，超出时关闭最旧的 |
| `beeico.bixi.proxy.maxIdleHostCount` | Count | `64` | 同时保留的上游目标数上限。预算按目标计数，所以一个陈旧目标会挤掉活跃目标并提前触发整个空闲池的丢弃 |
| `beeico.bixi.proxy.idleRetentionDuration` | Duration | `30s` | 池中连接空闲多久之后不再复用而是关闭，同时是服务器空闲清扫过期的门槛。仅在 `acquire` 里比较过的话，停止收到流量的目标会永远留着它的 socket 和背后的文件描述符 |
| `beeico.bixi.proxy.maxHeaderBlockSize` | Size | `256kb` | 单个上游响应头块解码后的字节上限，超过即放弃这次转发。刻意宽于任何入站上限：上游是源站而不是被管控的客户端。入站头数量仍由 `request.maxHeaderCount` 界定 |

### WebSocket

| 属性 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `beeico.bixi.webSocket.maxFrameSize` | Size | `4mb` | 单帧最大字节数。超过时以 1009（`CloseCode.MESSAGE_TOO_BIG`）关闭。必须 `> 0` |
| `beeico.bixi.webSocket.maxMessageSize` | Size | `4mb` | 分片聚合后的消息最大字节数。超过时以 1009 关闭。必须 `> 0` |
| `beeico.bixi.webSocket.maxBufferedSize` | Size | `16mb` | `AbstractBufferedWebSocket` 待发送队列的字节上限（本地队列资源保护）。超限时抛 `WebSocketException`，携带关闭码 `1013`（`CloseCode.TRY_AGAIN_LATER`，仅作为异常信息、不发送 Close 帧），**不关闭会话**，调用方可以重试；单条消息/帧超过 `webSocket.maxMessageSize`/`webSocket.maxFrameSize` 才是 `1009`（`CloseCode.MESSAGE_TOO_BIG`）并以 1009 关闭。`-1` 为不限（`0` 启动报错） |
| `beeico.bixi.webSocket.maxPendingFrameCount` | Count | `1024` | `AbstractBufferedWebSocket` 单个套接字排队的帧数上限。队列写满后发送方在有限窗口内等空位，不是丢帧；`webSocket.maxBufferedSize` 与它各管一面：字节上限界定队列总大小，帧数上限界定一个停滞消费端**持有的对象数**——1 字节分片洪水在字节预算内仍能塞进几千个帧。下限 `1`，写 `0` 报错 |
| `beeico.bixi.webSocket.drainTimeout` | Timeout | `6s` | `close()` 等待 drain 任务冲刷完队列的上限，超时即取消任务。额度要覆盖背压下的连接而非孤立一次 flush：队列满且连接竞争激烈时，叠加 GC 与 CPU 竞争会跑过 2s。设得比 `webSocket.closeHandshakeTimeout` 长时，看门狗会先在 drain 仍运行时拆掉 socket。下限 `1ms`，写 `0` 报错 |
| `beeico.bixi.webSocket.closeHandshakeTimeout` | Timeout | `10s` | 发出 Close 帧后等待对端回 Close 的时长，超时即拆掉 socket。RFC 6455 8.1 把这个时限交给端点自己定，因此它属于服务器配置：一个不回 Close 的静默对端能占住 socket 与其后的看门狗槽位 10 秒。下限 `1ms`，写 `0` 报错 |
| `beeico.bixi.webSocket.allowedOrigins` | list | `none`（空表，仅在策略要求匹配时读取） | WebSocket 握手的 Origin 白名单（RFC 6455 10.2）。命中或配 `*` 才继续 101，否则 403。比较做大小写折叠（RFC 6454 权威源）；可经 `ServerBuilder.config(...)` 按服务器设置。写 `none` 表示空表且**只能单独写**，`none,https://a` 与尾逗号都报错——空项与 `none` 各自都表示“无源”，混在一列里会让读者分不清是没配还是配了零个源 |
| `beeico.bixi.webSocket.originPolicy` | policy | `ignore` | 握手的 Origin 校验策略（RFC 6455 10.2）：`ignore` 放行任意来源（默认）；`requireMatch` 要求命中白名单，缺 `Origin` 也拒；`requireMatchOrMissing` 同样要求命中，但放行不带 `Origin` 的非浏览器客户端。策略为 `ignore` 时白名单根本不被读取，先写列表再留默认策略会启动报错 |

### 表单解析（extras）

| 属性 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `beeico.bixi.form.maxSize` | Size | `1mb` | url-encoded 表单请求体或 multipart 整包请求体最大字节数。超过抛 IOException。`-1` 为不限（`0` 启动报错） |
| `beeico.bixi.form.maxParamCount` | Count | `1000` | url-encoded 表单最大参数个数，同时也是 multipart 请求的最大 part 数。超过抛异常（防哈希碰撞/part 洪水 DoS）。`-1` 为不限（`0` 启动报错） |
| `beeico.bixi.form.maxMultipartFieldSize` | Size | `1mb` | multipart 非文件字段最大字节数。超过抛异常。`-1` 为不限（`0` 启动报错） |
| `beeico.bixi.form.maxPartHeaderLineSize` | Size | `64kb` | 单个 multipart part 里一行头部的最大字节数，在 part 数据之前解析。防的是无换行的无限长行打爆堆：`form.maxMultipartFieldSize` 只管 part 数据，管不到头部。合法区间 `128b`–`1mb` |
| `beeico.bixi.form.maxPartHeaderCount` | Count | `100` | 单个 multipart part 允许的最大头部行数。它和 `form.maxPartHeaderLineSize` 是同一个 DoS 的两半：行长上限挡的是不换行的无限长行，本键挡的是海量短行。下限 `1`，写 `0` 或 `-1` 报错 |
| `beeico.bixi.form.maxTrackedFileCount` | Count | `10000` | 解析器为“JVM 退出时尽力删除”记住的上传文件数上限。它界定的是清理登记表而非单次上传：超过后新文件只是不再登记、留在磁盘上，而解析中断的自清理本就会删掉自己建的文件。一个请求能带多少 part 仍由 `form.maxParamCount` 决定。下限 `1`，写 `0` 报错 |

---

## 性能调优建议

| 场景 | 推荐配置 |
|---|---|
| 高吞吐 h2 多路复用 | 默认即可（http2.tcpNoDelayEnabled=false） |
| h2 SSE / 低延迟 | `-Dbeeico.bixi.http2.tcpNoDelayEnabled=true -Dbeeico.bixi.http2.flushDelayEnabled=false` |
| h2 通用吞吐（推荐起点） | `-Dbeeico.bixi.http2.initialWindowSize=128kb -Dbeeico.bixi.http2.connectionWindowSize=128kb`（`128kb`：默认 64KB 的一半窗口往返，流级缓冲增量约 +64KB/流，内存与吞吐的平衡点；更大上传场景再上调） |
| 内存受限（容器/多实例） | `-XX:+UseCompactObjectHeaders` + G1（默认） |
| 延迟敏感（P99 SLA） | `-XX:+UseZGC -XX:+ZGenerational` |
| 吞吐优先、内存充裕 | `-XX:+UseZGC -XX:+ZGenerational`（不设 Xmx，自适应堆） |
| 大文件上传 | 增大 `http2.initialWindowSize`（如 `1mb`） |
| CPU 密集 handler | `-Djdk.virtualThreadScheduler.parallelism=<核数>` |

### RPC / h2 长连接部署注意事项

面向 h2 长连接、多路复用、小消息、低延迟的部署场景，以下约束来自实测与 JFR 结论：

- **优先 h2c，不要在服务端 TLS 上抠性能**：配对 A/B（4 连接 × 8 流，20 万请求/轮 × 4 轮）h2c prior-knowledge **107,423 rps** vs h2 over TLS **29,573 rps**，TLS 慢 **3.63×**。该差距含客户端加解密开销，但远大于任何协议栈微优化。内网可信部署直接 h2c；服务网格 mTLS / 跨可用区场景 TLS 成本会重新出现，这是部署选择而非代码优化。
- **h2c 仅支持 prior-knowledge**：h2c 是**按服务器**开关——`ServerBuilder.http().config(ServerConfig.from(props))` 里设 `http2.overPlaintextEnabled=true`（不设 JVM 属性也能只让这一个服务器启用），或用默认配置时设 `-Dbeeico.bixi.http2.overPlaintextEnabled=true`；客户端首帧直接发 h2 preface，RFC 9113 已弃用 upgrade，不支持 101 切换。
- **不支持 HTTP/2 CONNECT**：不发 `SETTINGS_ENABLE_CONNECT_PROTOCOL`（RFC 8441 extended CONNECT 不可用）；结构合法的经典 CONNECT（RFC 9113 §8.5：`CONNECT :method` + 非空 `:authority`，且不带 `:scheme`/`:path`）以**流级** `501` 拒绝，不路由到 handler；携带 `:scheme` 或 `:path` 的 CONNECT 视为畸形请求（流级 PROTOCOL_ERROR）；未启用扩展 CONNECT 时收到 `:protocol` 伪头按未知伪头做**流级** RST，不会触发连接级 GOAWAY，同一连接的其他流不受影响。需要 CONNECT 隧道时使用 h1。
- **客户端必须主动发 connection-level WINDOW_UPDATE**：否则服务端 64KB 发送窗口耗尽后写线程阻塞。配合 `http2.initialWindowSize` / `http2.connectionWindowSize` / `http2.autoTuneMaxWindowSize` 调大，细节见下方“客户端流控窗口指引”。
- **小消息默认合批，不要盲目开低延迟开关**：默认组合 `http2.tcpNoDelayEnabled=false`、`http2.flushDelayEnabled=true` 适合小帧多路复用与单流下载；大响应多路复用（8 路并发 1MB）下 `flushDelayEnabled=false` 吞吐可高 12%~15%，可按负载切换。仅 RPC P99 硬 SLA 或 SSE 场景才改用完整低延迟组合。两个开关存在交互（`tcpNoDelay=true` 下 `flushDelay=false` 会比 `tcpNoDelay=false` 时更慢），建议成对压测后选择；两个 NODELAY 键也不是独立的：`connection.tcpNoDelayEnabled` 是 accepted socket 的初值，`http2.tcpNoDelayEnabled` 在协议判定为 h2 后覆盖它。
- **长连接才考虑 `http2.platformReaderEnabled=true`**：短连接 -28.6% rps，长连接 mux8 +9.3%，默认 off。若为每请求新建连接的形态，保持默认值。
- **HeaderMap 复用语义（RPC metadata 尤其注意）**：`connection.headerPoolingEnabled=true`（默认）下请求/响应头表在 exchange 关闭后被清空复用，handler 不得在 exchange 关闭后持有 `getRequestHeaders()` / `getResponseHeaders()` 引用。把 metadata 映射成业务对象时须在 handler 内拷贝；需要快照语义时设 `false`。
- **预算投向功能层**：流控/背压策略、stream 超时与取消（RST）语义、metadata 头预注册、多连接选路池，以及序列化与业务逻辑层，优先于协议栈微优化。
- **A/B 判定纪律**：优化统一走 `-Dbeeico.bixi.<name>` 开关、默认 off；正反序配对，收益 <5% 或与机器漂移同量级不采纳；短连接压测客户端需 `SO_LINGER(0)` 避免临时端口耗尽。脚本与度量方法见 [src/test/bench/README.md](src/test/bench/README.md)。

### 部署配方（实测数据）

以下配方均在 8 核 macOS / JDK 25 / 本库 35k rps 负载下实测验证：

**1. 紧凑对象头**（分配密集场景，零代码）：

```bash
java -XX:+UseCompactObjectHeaders ...
```

本库 h1 路径每请求分配约 1KB，对象头 12B→8B 对小对象（String、ArrayList 节点）再省约 10% 脚印，等效减少 young GC 频率。测试套件默认在该模式下运行。

**2. 闲时内存主动归还**（长连接服务空闲时把内存还给系统）：

```bash
java -Xms64m -Xmx256m -XX:G1PeriodicGCInterval=30000 ...
```

默认配置下 JVM 闲置后不主动归还（`Xms=Xmx` 时 G1 永不 uncommit），物理内存回落依赖操作系统内核对冷页的异步压缩，实测需要约 5 分钟。开启周期 GC 后，实测闲置 ~30 秒即触发 `G1 Periodic Collection`（37M→8M，committed 收缩回 Xms 下限，RSS 从 123MB 降到 96MB）。适合跑在计费按 RSS、或与其他进程共址的容器里；吞吐负载下周期 GC 会被高分配率自然抑制，无副作用。

**3. 分代 ZGC**（停顿敏感部署的可选项）：

```bash
java -XX:+UseZGC -XX:+ZGenerational ...
```

实测与 G1 对比：吞吐 33.1k vs 33.4k rps（-0.6%）、p99 8.26ms 持平、服务端 CPU 持平、负载期零可测 GC 停顿（G1 为 0.7-5ms/次）。G1 默认停顿已足够小；仅在 P99 有硬性 SLA 且对亚毫秒停顿敏感时选 ZGC。

**4. AOT 缓存**（JDK 24+ Leyden，缩短冷启动，面向 CLI/短生命周期进程）：

```bash
# 1) 训练运行（classpath 必须全部是 JAR，非空目录会被 CDS 拒绝）：
java -XX:AOTMode=record -XX:AOTCacheOutput=app.aot -cp app.jar:... Main
# 2) 生成缓存：
java -XX:AOTMode=create -XX:AOTConfiguration=app.aot.config -XX:AOTCacheOutput=app.aot
# 3) 正式启动：
java -XX:AOTCache=app.aot -cp app.jar:... Main
```

训练进程需正常退出（`System.exit`）才会落盘 config；训练时带一轮真实流量可预热方法编译。实测本库示例服务冷启动 ~150ms → ~111ms（-25%）；应用类越多收益越大。

**5. h1 密集 + 低连接数场景的平台线程模式**（省 CPU 而非提吞吐）：

```java
server.setExecutor(Executors.newCachedThreadPool(
    Thread.ofPlatform().name("conn-", 0).factory()));
```

实测 64/256/1024 连接下吞吐与虚拟线程持平（瓶颈在链路时延），但服务端 CPU 从 1.55 核降到 1.05 核（-32%——省去了 VT 调度器 + Read-Poller 唤醒机制，两者合计约 27% 执行采样 + 11% poller CPU）。注意：该执行器同时服务于 h2 流分发，h2 多路复用场景勿用（每流一个平台线程会毁掉多路复用）。连接数上万时回退虚拟线程（平台线程栈内存 ~16KB+ 栈预留 1MB/线程）。

### 客户端流控窗口指引（大响应/多路复用下载）

HTTP/2 连接级发送窗口（服务端→客户端方向）初始为 65535 字节（协议默认），**只能由客户端通过 WINDOW_UPDATE 增长**，服务端无法代为扩大。大响应或多路复用下载场景下，客户端收满 64KB 后服务端写线程会等待窗口信用回流，吞吐受窗口往返次数限制（实测：默认窗口下 640KB 多路复用响应需约 10 次窗口往返）。

自研 h2 客户端若追求高吞吐，建议：

- **连接建立早期主动发送一次大的连接级 WINDOW_UPDATE**（如 1~16MB），浏览器均如此
- 收到 DATA 后**及时归还信用**（收即还，而非攒到消息结束），避免服务端写线程等待
- 流级窗口同理，可通过 SETTINGS 帧通告更大的 `INITIAL_WINDOW_SIZE`

服务端侧对应的调优项为 `http2.initialWindowSize`（流级接收窗口，影响上传吞吐）与 `http2.connectionWindowSize`（连接级接收窗口）。

## 测试与合规

- 测试由 JUnit Jupiter 6.1.3 驱动，Maven Surefire 自动发现执行，与 CI 为准
- 额外的代理、WebSocket、HTTP/2 合规测试
- HTTP/2 通过 [h2spec](https://github.com/summerwind/h2spec) v2.6.0 回归（`src/test/bench/run_h2spec.sh` 已接入 CI）：146 项中 145 项通过；唯一例外是 3.5/2 无效连接前言——本服务器的双协议端口对非 HTTP/2 前言按 HTTP/1.1 返回 400（h2spec 假定纯 h2 端点），其余普通 handler 路径与预渲染 reader 内联路径均通过

### 已知差异（vs JDK HttpServer）

- **请求头在每个交换分发前已解析，且默认按连接复用表**：handler 在交换处理期间调用 `getRequestHeaders()` 得到当前请求的 `HeaderMap`；默认 `connection.headerPoolingEnabled=true` 时，该表在交换结束、连接服务下一请求后会被清空复用，因此不应在交换生命周期之外保留引用；需要长期保留时请先调用 `HeaderMap.snapshot()`。

### h1/h2 行为一致性

- **重复的 final `sendResponseHeaders` 抛异常**：h1 与 h2 在第二次发送 final 响应头时都抛 `IOException("headers already sent")`，且被拒绝的发送不会覆盖已提交的 `:status`/Content-Length/Date。1xx interim 响应（如 103 Early Hints）仍可在 final 前后重复发送，不受此约束。
- **h2 响应同样带 `Date` 头**：与 h1 对齐，两个协议写出的 final 响应头集合在此一致。断言精确头集合的客户端要把它算进去。
- **h1 流水线响应合并写出**：一个连接上多个流水线请求的响应会推迟 flush、攒成一批写出（`FixedLengthOutputStream.close` 只在没有后续请求待读时立即 flush）。逐响应立即 flush 的写法仍然成立——`UnsyncedBufferedInputStream` 在每次可能阻塞的读之前跑 `preReadFlush`，保证下一批请求被读进来之前上一批字节已经上线。sendfile 旁路是例外：文件字节直接进 socket，不参与合并。
- **HEAD 响应头与 GET 对齐**：handler 通过 `sendResponseHeaders(code, length)` 传入已知长度且未自行设置 `Content-length` 时，h1/h2 的 HEAD 响应都补上该 `Content-length`（1xx/204/205/304 除外）；`length <= 0` 不补。h2 上普通 handler 对 HEAD 写响应体会被静默丢弃（与 h1 一致），不会抛异常、不会关闭连接、不会产生 WARNING。
- **h1 CONNECT 目标必须是 authority-form**：`CONNECT host:port` 之外的形式（`/path`、`*`、无端口、非数字端口、absolute-form、带 userinfo）在解析阶段直接返回 400，与 h2 对带 `:path`/`:scheme` 的 CONNECT 做流级 PROTOCOL_ERROR 对齐；端口范围仍由 CONNECT handler 校验。

### 协议严格性

前置代理与本服务器必须把同一批字节读成同一个报文，否则就是缓存/走私差异，因此以下请求按 400 或被拒绝处理：

- **h1 `Host` 必需且唯一**：HTTP/1.1 缺少或多于一个 `Host` 返回 400；absolute-form 目标的 authority 与 `Host` 不一致同样 400（h2 同样拒绝）。
- **`Transfer-Encoding` 属于 HTTP/1.1**：1.0 请求携带它返回 400（RFC 9112 6.3），未知编码仍为 501。
- **h2 畸形请求只影响单条流**：连接级首部字段、伪头部顺序错误、重复的必需伪头部或第二个 `:authority`、非 origin-form 的 `:path`、`TE` 非 `trailers`、冲突的 `Content-Length`，都只 RST 该流，不影响同一连接上的其它复用流。
- **h2 完全禁用推送**：服务端通告 `SETTINGS_ENABLE_PUSH=0`；客户端 `ENABLE_PUSH=1` 或 `PUSH_PROMISE` 帧按连接错误处理。跳过 `PUSH_PROMISE` 而不解码其头部块会让后续每个请求的 HPACK 动态表错位，所以只能终止连接。
- **WebSocket 握手法更严**：升级必须是 HTTP/1.1 GET；跨多行 `Connection` 的 `upgrade` token 被接受；越界关闭码以 1002 回应而非写回线上（RFC 6455 4.2.1、7.4.1）。
- **`AbstractAuthenticator` 返回 `null` 的处理**：`AuthFilter` 将其视为拒绝请求，返回 `401` 且不调用后续 handler/链，不会产生零字节响应，连接仍可复用。
- **h2 的 `request.timeout` 同时按流计**：连接活动时钟每帧都会刷新，只凭它，一个持续发帧却把某条流停在 handler 里的对端就能无限占住工作线程；因此超时限同时检查该流自身年龄，到点的流被回收并关闭连接。
- **请求行与头块按字面解析**：HTTP 版本只接受 `1.0` / `1.1`，其余返回 505；无冒号的头行、冒号前有空白的头名、非法 TCHAR 头名都是 400；obs-fold 折行按 RFC 9112 5.2 折叠成单个空格，且首行之前出现的 obs-fold 直接拒绝；目标以 `//` 开头返回 400；请求行之前的前导空行最多 4 个，再多是占用连接的把戏。
- **`Expect: 100-continue` 只在 h1 翻译**：h1 在读取请求体前发出 `100 Continue`；h2 能用 `sendResponseHeaders` 发任意 1xx interim 响应，但不会把 h2 的 `Expect` 头翻译成 100，等 100 的客户端要用自己的超时。
- **`ProxyHandler` 默认拒绝 CONNECT**：未鉴权的 CONNECT 是开放中继，因此 `authorizeConnect(exchange)` 默认回 403；子类覆盖它、按上游白名单放行。
- **`ProxyHandler` 的 Upgrade/101 策略**：不支持 101 协议切换隧道（见上文“代理”条目）；非 `h2c` 的 `Upgrade` 请求回 `501`，`h2c` 忽略并正常转发，上游返回 `101` 视为协议错误回 `502` 并丢弃上游连接。需要 WebSocket/TLS 透传时用 CONNECT 隧道（`authorizeConnect` 放行）。

### 明确不支持 / 非目标（不会实现）

以下能力经权衡后决定**不实现**，不是缺陷。需要其中某项时应在上层应用/网关解决，或把需求写进 issue 重新评估：

- **h2 流优先级调度**：RFC 9113 已废弃 PRIORITY 帧的优先级语义；本服务器只校验 `PRIORITY` 帧（长度 5、不能依赖自身），解析后忽略，不做加权调度。`PRIORITY`/`CONTINUATION`/`PUSH_PROMISE`/未知帧都是 parse-only 类型，`writeTo` 会抛 `UnsupportedOperationException` 而不是静默写出残缺帧（出站帧全部在发送点直接构造）。
- **HPACK 发送侧动态表编码**：编码端只用静态表名索引 + Huffman，不建发送动态表。注释记录过权衡：动态表可把出站头字节压缩 2–3×，但收益只在 WAN/计费流量可见，loopback rps 落在噪声内；代价是 HPACK 状态必须按帧序推进、把编码拉回连接锁内（并发流序列化），外加每连接反向索引、`SETTINGS_HEADER_TABLE_SIZE` 协商与 `set-cookie` never-indexed 策略。解码端动态表已完整实现。
- **HTTP/2 CONNECT 与 RFC 8441 extended CONNECT**：不发 `SETTINGS_ENABLE_CONNECT_PROTOCOL`；合法经典 CONNECT 流级 `501`，带 `:path`/`:scheme` 为流级 `PROTOCOL_ERROR`，`:protocol` 按未知伪头流级 RST。需要隧道时用 h1 CONNECT。
- **h2c `Upgrade: h2c`（101 切换）**：仅支持 prior-knowledge 模式（RFC 9113 已弃用 upgrade 机制）。
- **`ProxyHandler` 转发上游响应 trailer**：服务端无响应 trailer 发射 API，缓冲转发会引入内存/延迟成本。
- **`ProxyHandler` 的 Upgrade/101 隧道**：非 `h2c` 的 `Upgrade` 回 `501`，`h2c` 忽略并正常转发，上游 `101` 视为协议错误回 `502` 并丢弃上游连接；WebSocket/TLS 透传用 CONNECT 隧道（`authorizeConnect` 放行）。
- **h2 server push**：`SETTINGS_ENABLE_PUSH=0`，`PUSH_PROMISE` 按连接错误处理（跳过其头部块会让 HPACK 动态表错位，只能终止连接）。
- **h2 的 `Expect: 100-continue` 自动翻译**：仅 h1 自动发 `100 Continue`；h2 可由 handler 自行发 1xx interim，框架不代发，以便 handler 仍可用 417 拒绝期望。
- **h1 流水线响应合并 flush**：见“h1/h2 行为一致性”，为降低 syscall 的设计取舍；需要逐响应低延迟时可用 sendfile 旁路或上层分批。
- **`ProxyHandler` 默认拒绝 CONNECT**：安全默认值为 403，必须由子类覆盖 `authorizeConnect(exchange)` 按白名单放行。

### 资源上限

- **h2 头部块**：超限的 ENHANCE_YOUR_CALM 延迟到整块解完之后报告，因为 HPACK 动态表是连接级状态，跳过不解码会让后续所有请求错位。
- **`ProxyHandler` 上游响应头**：整块上限 `proxy.maxHeaderBlockSize`（默认 256kb），字段数沿用本服务器入站策略（`request.maxHeaderCount`）。只限单行长度时，一串合法长度的行仍能无界吃内存，所以按整块计量。
- **sendfile 停滞**：客户端停止读取时 `transferTo` 持续返回 0，无界 park 会把 handler 线程和连接一起占死；因此停滞受 idle 间隔约束，且已传输进度会刷新连接活动时钟。
- **请求体上限默认 1mb**：`request.maxBodySize` 默认 `1mb`，`-1` 可显式关闭上限。声明超限的 `Content-Length` 在 h1/h2 都返回 413；chunked 或 h2-DATA 这种边读边超限时无法给出有意义的 413，h1 直接终止交换、h2 以 ENHANCE_YOUR_CALM 复位该流。
- **静默的 WebSocket / CONNECT 隧道也受 `connection.maxIdleCount` 约束**：静默超过 `connection.idleDuration` 的一半即计入空闲池，超池关闭最旧的。活动中的隧道（窗口内有任意读写）不受该上限影响；静默的 WebSocket 会话本身不因空闲被关闭，只是计入数量上限。
- **h1 关闭语义**：`Connection: close` 与被拒绝的请求不在未读完的请求体上直接关连接——那会发 RST 并清掉客户端尚未读取的响应（RFC 9112 9.6）。

## 法律声明

`websockets` 包衍生 nanohttpd 的 BSD 3-Clause 许可见 [src/main/java/com/beeico/bixi/websockets/LICENSE.md](src/main/java/com/beeico/bixi/websockets/LICENSE.md)。
