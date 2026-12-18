# Performance notes

> 压测/JFR 结论备忘（2026-12）。避免重复已否决的实验；数据基于本机 16 核，
> 客户端为 `src/test/bench` 下的单进程 Java bench。所有 A/B 均为正反序配对，
> 收益 <5% 或与机器漂移同量级视为不达标并回退。

## 宏观结论

- **生产形态**：nginx 终止 h2 后以 HTTP/1.1 keep-alive 转发，真正承载业务的是 h1 路径；
  h1 keep-alive 稳态约 **10 万 rps**（32 线程长跑，服务端 CPU ~583%/16 核）。
  h2 mux8 的 23 万 rps 是零业务 `/hello` 的协议极限，浏览器流量到不了这里。
- **瓶颈位置**：服务端 CPU 远未饱和，客户端/业务逻辑才是瓶颈；下表 18 项微优化
  收益全部落在噪声内，说明协议栈已进入"微优化收益 < 测量噪声"区间。
- **微优化共性失败模式**：省下的 CPU 只是从 A 热点搬到 B 热点（h2 hash 比较 →
  suffixLong、h1 预编码头 → 身份校验、Response flyweight → fixedSlot），净收益为零。
- **唯一有效的形状**：**整体删掉一个每请求机制**，而不是把已有机制写得更省。
  本轮 P0-1 去掉默认执行器的存活线程注册表（`ThreadPerTaskExecutor` → 直接
  `Thread.ofVirtual().factory()`）实测 h2 **-11%（4x16）/ -17%（8x32）** CPU/请求，
  是全部 P0/P1 里唯一越过 5% 线的一项。
- **不要重试**下表中的任何一项；除非瓶颈模型或测量方法发生根本变化。

## 已否决（不要重试）

| 项 | 结论 | 关键证据 |
|---|---|---|
| P1 inline 绕过 exchange | 收益不稳 + 语义风险，回退 | — |
| P0 h2 HPACK hash/比较优化 | 热点搬家，+3% 噪声内，回退 | `Arrays.equals`→`suffixLong` |
| h2 平台 reader 设默认 true | 短连接 **-28.6%**，保持 opt-in off | off 4806~5197 vs on 3438~3729 rps |
| h1 预编码响应头 | 身份校验成本 ≈ 编码成本，回退 | `preEncodedHeadMatches` 17 样本替代 `writeHeaders` |
| h1 Response flyweight 缓存 | 查找成本 ≈ 分配节省，回退 | `fixedSlot` 10 样本，`Response.of` 本就 ~25 样本 |
| TCP_NODELAY 每连接只设一次 | 省 syscall 但加分支，-2.25%，回退 | h2 短连接 BABA A/B |
| h1 方法解析 fast path | 方向不稳（+2.57%/-4.97%），回退 | `commonMethod` regionMatches 仅 16 样本 |
| h1 无 body 跳过 drain | **破坏 keep-alive 正确性**（86 errors），回退 | `atEof()` 为 true 不代表可跳过 drain |
| h1 header 名 memo（exact-byte 缓存替 29 项扫描） | A/B +1.9%/+5.2%（噪声），JFR 热点未降只搬家，回退 | `Request.headers` 25 vs 19 样本，其中 8 是 `memoizeName` |
| P0 h1 固定平台线程池替 VT | 论证后否决：线程饥饿 + 空闲连接钉住线程；短连接已证伪；客户端才是瓶颈 | 12% 可省 FJP 开销，测不出可信收益 |
| P0-3 h2 stream-id box 缓存（直映射替 16 项线性扫描） | 配对测不出收益，回退 | JFR 自时长 2.4~2.9%，但已在缓存行上，省不下 |
| P0-4 h2 stream 输出缓冲 CAS 单槽替 CLQ | h2_4x16 -2.17% 而 h2_8x32 -0.04%，回退 | 池竞争最高的场景恰好不动；隔离性测试保留 `a4eaa7a` |
| P1-7 HeaderMapTable 单数组交错布局 | 四场景 +0.18%~+1.21%（略差），回退 | 少一次数组寻址换不来多一次装箱成本 |
| P1-10 `activeExchanges` 改 LongAdder | h2_8x32 -1.27%，h1 两行 +0.75%~-0.34%，回退 | 前提亦有误：两个连接 Set 是每服务器字段而非每请求；drain 语义测试保留 `43e1abc` |
| P0-5 `HeaderMap.normalize` identity memo（本项第 2 次尝试） | h2_8x32 -2.95%，其余三行持平/变差，回退 | 与上表"h1 header 名 memo"同一失败模式；归一化契约测试保留 `6ce0672` |
| P0-2 池化 h2 请求/响应 HeaderMap | 未实现即关闭：整条分配收益路径上限 0.55% | 同份 JFR：15s 内 121 次 Young GC 合计暂停 82.7ms |
| P0-6 pre-rendered 响应的 HPACK 编码块缓存 | 未实现即关闭：机制已存在 | 编码器有块内 name 解析 + value 字面量缓存 + 连接级块池，且不写动态表 |
| P1-9 `readLine` 直接定位 CRLF 免建 String | 未实现即关闭：已是单次扫描 + 零拷贝视图 | 再快需 8 字节装载（foreign / JDK 内部 `ArraysSupport.indexOf`），抬高库的 JDK 下限 |

## JFR 基线（本机）

| 场景 | 样本 | 最大热点 |
|---|---|---|
| h1 keep-alive 32 线程 | 752 | VT/FJP 调度 ~230（其中真·每请求税 `signalWork`+`yield` ~90）；`Request.headers` 34；`writeHeaders` 32；`commitResponse` 25 |
| h2 短连接 + 默认 reader | 615 | FJP 调度 ~79；`HeaderMap.<init>` 35；`Net.setSocketOption` 29；`EncodedHeaderBlock.<init>` 24 |
| h2 长连接 mux8 | 1564 | `commitResponse` 88；`parseExpectedSize` 74；`decodeString` 74（已否决）；`encodeInto` 63；`addHeaderField` 55 |

## h2 RPC 微服务场景（长连接多路复用、小消息、低延迟敏感）

优先级基于 mux8 JFR：

| 优先级 | 样本 | 热点 | 方向 |
|---|---|---|---|
| P0 | 88 | `Http2ExchangeImpl.commitResponse` | 低延迟关键路径；微优化已证伪，需结构性简化 |
| P0 | 74 | `parseExpectedSize` | decode 阶段缓存已解析的 content-length，避免重复 `getFirstNormalized` |
| P1 | 63 | `encodeInto/encodeWith` | name/value 已缓存，剩 header 遍历；小型结构替换 HashMap 收益预计小 |
| P1 | 55 | `addHeaderField` BloomSet | Boolean 装箱改 primitive |
| P1 | 50+42 | `processFrames`/`readFully`/`FrameParser` | 合并 read、批量处理同 stream 连续帧 |
| P1 | 49+37 | `getFirstNormalized`/`containsNormalized` | RPC metadata 头固定集合，decode 时直接填字段 |
| P2 | 47 | `pollStreamBuffer` CLQ | MPSC 栈替代；单 reader 多 producer |
| P2 | 40+40+31 | stream close / CHM.remove | stream 对象池、减少全局 map 竞争 |

**RPC 判断**：协议栈微优化即便全做，预计仅 10~15% CPU 节省，对端到端 P99 影响有限。
真正值得投入的是功能层而非微优化：流控/背压策略、stream 超时与取消（RST）语义、
metadata 头预注册、多连接选路池。避免 `decodeString` hash/比较（已否决）。

## h2c（明文）vs h2 over TLS

配对 A/B（4 连接 × 8 流，20 万请求/轮，正反序 4 轮）：

| 场景 | rps（4 轮均值） |
|---|---|
| h2c prior-knowledge（明文） | **107,423** |
| h2 over TLS（ALPN h2） | **29,573** |

**TLS 慢 3.63 倍（-72.5%）**，每轮都一致（h2c 105~110k，TLS 27~31k），无交叉。
这是端到端差距（客户端 + 服务端都做加解密），朴素同步 `SSLSocket` 客户端会放大客户端侧开销，
不能把 3.6x 全算在服务端；但方向确凿：TLS 是数量级损耗，远大于任何协议栈微优化。

**结论**：若 RPC 走内网明文 h2c，服务端 TLS 路径（handshake / ALPN / 记录层）无需优化，
上面的 RPC 清单（基于明文 mux8 JFR）直接适用，无需补测 TLS JFR。
但注意两个前提：服务网格（Istio/Linkerd）sidecar 间默认 mTLS，TLS 开销会重新出现且瓶颈在 sidecar；
跨可用区/跨云场景明文的安全风险通常大于性能收益。收益来自**部署选择**（不用 TLS），而非代码优化。

压测客户端需发 connection-level WINDOW_UPDATE，否则服务端 64KB 发送窗口耗尽后阻塞（曾因此挂起）。

## 测量方法备忘

- 开关模式：新增优化统一走 ServerConfig + `-Dcom.beeico.httpserver.<name>`，默认 off；
  off 跑全量 `mvn verify`，on 跑全量 `mvn test`，再做正反序配对 A/B。
- 已知 flaky：`H2DuplicateFinalHeadersTest.secondFinalSendThrows`，失败时重跑确认。
- 短连接压测客户端需 `SO_LINGER(0)` 避免 TIME_WAIT 耗尽临时端口（`BindException`）。
- bench 脚本在 `src/test/bench` 与 `target/`（后者被 `mvn clean` 清除后需重建）。
