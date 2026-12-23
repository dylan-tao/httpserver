# bench/ — load-test & boundary regression harness

Reproducible load-test and boundary-regression harness. Benchmark numbers in
README.md come from these scripts.

## components

| file | what it does |
|---|---|
| `../java/com/beeico/bixi/bench/BenchServer.java` | the load-test server: h1+h2c on one port, endpoints `/hello` (128B pre-rendered), `/echo` (upload contract `ok <n>`), `/large64k` `/large1m` (fixed bodies), `/file` (10MB classic streaming), `/sendfile` (library zero-copy path via `extras.StaticFileResponder`), `/bulk64k` `/bulkx16` (single-call big writes — the writev shape), `/drain` (handler never reads the body), `/ws` (websocket echo), `/__shutdown` (harness stop) |
| `../java/com/beeico/bixi/bench/TlsBenchServer.java` | the TLS arm: same endpoint shapes served over HTTPS (ALPN h2 with `-Dbeeico.bixi.http2.overSslEnabled=true`, set by `run_validation_jfr.sh`) |
| `../java/com/beeico/bixi/bench/WsBench.java` | websocket echo client with byte-exact verification per frame (caught the double-masking bug), flow-control compliant |
| `../java/com/beeico/bixi/bench/ChurnBench.java` | multi-threaded connection churn (connect→GET→close) — accept/TIME_WAIT ceiling analysis |
| `../java/com/beeico/bixi/bench/DrainBench.java` | unread-body drain path load |
| `regress_boundary.py` | 43-case boundary suite (the repo's 38-case `src/test/python/edge_boundary_suite.py` plus the 5 sendfile-specific cases: HEAD, keep-alive reuse, mixed zero-copy/classic, h2 fallback). single-round runner: `BENCH_PORT=18080 python3 regress_boundary.py <round-no>` (round no is the sampling seed; 5 sendfile cases + 4 sampled boundary cases per round) |
| `regressN.sh` | N-round boundary regression: per round, 5 sendfile cases + 4 sampled boundary cases + 10 parallel checksum-verified downloads + h2 upload/seq + health gate. exits nonzero on any failure |
| `final6.sh` | N-round full scenario sweep for A/B comparisons (h1 hello/bulk/file/sendfile + h2 upload/download/seq/mux8), mean±stdev from the N rounds |
| `run_jfr.sh` | versioned allocation-profile driver: starts `BenchServer`, warms up, records `jdk.ObjectAllocationSample` under h1 keep-alive load, writes `target/bench-jfr/<label>.jfr`, prints the hotspot table |
| `run_jfr_h2.sh` | same allocation profile under h2c load using `H2Bench` (`seq`, `mux8`, `upload256k`, `download64k`, `download1m`, or `all`) |
| `analyze_jfr.py` | aggregates JFR allocation-sample weights by allocation site and by allocated class |
| `run_ab.sh` | sequential A/B of two build roots using `perf_probe.py` (QPS, p50/p95/p99, RSS, CPU, heap, GC) for `/hello` and `/bulk64k`, writes `target/bench-ab/` |
| `perf_regression.py` | compares `*-probe.json` outputs against a stored baseline (errors > 0, rps drop, p99 rise) and writes the merged healthy baseline for the nightly `perf-baseline` job |
| `run_h2spec.sh` | starts `BenchServer`, runs h2spec v2.6.0 against both `/hello` (reader-inline pre-rendered path) and `/large64k` (ordinary handler path), writes JUnit reports to `target/bench-h2spec/`; the dual-stack 3.5/2 invalid-preface case is the only allowed failure |
| `h2spec_verify.py` | validates an h2spec JUnit report: requires the full 146-test suite and rejects any failure other than the documented 3.5/2 dual-stack case |
| `run_validation_jfr.sh` | versioned 5-scenario driver (h1small/h1browser/h1massive/tls/mixed) with JFR cpu-alloc recording; writes `target/bench-validation/` |
| `run_deep_validation.sh` | production-readiness probes: `massive` (high-concurrency JFR + periodic jstack to attribute p99), `h2big` (H2Bench `muxBig` multi-stream 1MB download + jstack), `soak` (long-running RSS/heap/FD/thread trend CSV). a 90-120s soak is a preflight; the hour-long run is the gate |
| `analyze_jfr_cpu.py` | JFR `ExecutionSample`/`CPUTimeSample`/`GCPhasePause` summary |

`H2Bench` supports `muxBig <total-streams> <lanes>` (env-independent multi-stream large-body download) in addition to `seq`/`mux8`/`upload256k`/`download64k`/`download1m`.

> metric note: JDK 25 `jstat -gc` has 19 columns — YGC=12, FGC=14, **GCT=18**.
> `perf_probe.py` and the soak monitor read those indices directly: summing
> YGCT+FGCT misses concurrent GC time, so it does not report total pause time.

## measurement discipline

- All A/B runs are paired in both orders; gains below 5% or within machine drift are not adopted.
- Short-connection clients need `SO_LINGER(0)` to avoid ephemeral port exhaustion.
- h2 clients must send connection-level WINDOW_UPDATE; otherwise the server's 64KB send window stalls writers.

## usage

```bash
mvn -q compile test-compile

# 1. start the bench server (any port)
J=$JAVA_HOME/bin/java
$J -Dbeeico.bixi.http2.overPlaintextEnabled=true \
   -Dbeeico.bixi.request.maxBodySize=1mb \
   -cp target/test-classes:target/classes com.beeico.bixi.bench.BenchServer 18080

# 2. boundary regression (20/60 rounds)
src/test/bench/regressN.sh 60

# 3. websocket echo verification (any frame size)
$J -cp target/test-classes:target/classes com.beeico.bixi.bench.WsBench 18080 65536 2000

# 3b. h2spec conformance (requires h2spec v2.6.0 on PATH or H2SPEC=/path/to/h2spec)
src/test/bench/run_h2spec.sh

# 3c. compare nightly perf probes against a baseline (also run by the CI perf-baseline job)
python3 src/test/bench/perf_regression.py \
  --current-dir perf-probes --baseline perf-baseline/baseline.json \
  --write-baseline perf-baseline/baseline.json

# 4. throughput A/B: sweep against two builds (e.g. a git worktree at the base)
src/test/bench/final6.sh baseline target/classes 6

# 5. allocation profile after a fix (10s /hello load, top 25 sites)
src/test/bench/run_jfr.sh profile1 10 hello

# 5b. allocation profile under h2c load (20k seq + 20k mux8 requests)
src/test/bench/run_jfr_h2.sh profile1 20000 all

# 6. replay an A/B between two project roots (each needs target/classes)
src/test/bench/run_ab.sh base /path/to/base current . 10 16
```

`run_jfr.sh`, `run_jfr_h2.sh`, `run_ab.sh`, `run_h2spec.sh` and `final6.sh`
create their own output directories under `target/` (final6 keeps its logs next
to the scripts as before), stop the server through `/__shutdown`, and use the
JDK 25 `jcmd`/`jfr` binaries from `$JAVA_HOME`. They never call `pkill`.

The regression's `/sendfile` checksum expects the deterministic 10MB payload
the BenchServer generates (SHA-256 `462a12a8…`, freshly generated into `java.io.tmpdir` on first start; delete a stale `benchserver-payload10m.bin` there if the checksum no longer matches); a mismatch is reported as
`CHECKSUM-FAIL` per round.

Dependencies: `python3`, `curl`, `wrk` on PATH (only for `final6.sh`); `h2spec` v2.6.0
for `run_h2spec.sh`; `jcmd`/`jfr` from `$JAVA_HOME` for the allocation profile;
`JAVA_HOME` set (JDK 25).
Nothing here runs under `mvn test` — the harness drives a LIVE server, which
surefire cannot host; run it per the commands above.
