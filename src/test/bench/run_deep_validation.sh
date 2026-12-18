#!/bin/bash
# run_deep_validation.sh <mode> <label> [args...]
#
# three production-readiness probes that go beyond the short A/B loops:
#
#   massive <label> [seconds] [concurrency]
#       h1 keep-alive at high concurrency. records JFR (ExecutionSample +
#       allocation) AND periodic jstack snapshots of the server JVM so a
#       p99 spike can be attributed to lock contention vs context lookup vs
#       GC vs scheduler. outputs: <label>.{json,jfr,alloc.txt,cpu.txt,jstack.txt}
#
#   h2big <label> [total_streams] [lanes]
#       h2 multi-stream 1MB download on one connection (H2Bench muxBig).
#       exercises the connection-level write lock and flow-control windows
#       under real contention. outputs: <label>.{json,h2.txt,jstack.txt}
#
#   soak <label> [seconds] [concurrency]
#       long-running keep-alive with periodic RSS/heap/FD/thread samples to
#       expose idle-cleanup leaks, memory retention and FD churn. a shorter
#       smoke run (e.g. 120s) is a preflight; the hour-long run is the gate.
#       outputs: <label>.{json,metrics.csv,threads.txt}
#
# env: BENCH_PORT(18086), SOAK_PATH(/hello), JAVA_HOME, MVN.
set -o pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/../../.." && pwd)"
MODE="${1:?mode required: massive|h2big|soak}"
LABEL="${2:?label required}"
OUT="$ROOT/target/bench-validation"
mkdir -p "$OUT"

export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 25 2>/dev/null)}"
J="$JAVA_HOME/bin/java"; [ -x "$J" ] || J=java
JCMD="$JAVA_HOME/bin/jcmd"; [ -x "$JCMD" ] || JCMD=jcmd
JSTACK="$JAVA_HOME/bin/jstack"; [ -x "$JSTACK" ] || JSTACK=jstack
MVN="${MVN:-/Users/dylan/Program/apache-maven-3.9.10/bin/mvn}"
[ -x "$MVN" ] || MVN=mvn
CP="$ROOT/target/classes:$ROOT/target/test-classes"
JFC="$DIR/cpu-alloc.jfc"
PORT="${BENCH_PORT:-18086}"

if [ ! -f "$ROOT/target/classes/com/beeico/httpserver/ServerImpl.class" ] \
   || [ ! -f "$ROOT/target/test-classes/com/beeico/httpserver/http2/H2Bench.class" ]; then
  (cd "$ROOT" && "$MVN" -q -DskipTests test-compile) || exit 1
fi

start_server() {
  local log="$OUT/$LABEL.server.log"
  nohup "$J" -Dcom.beeico.httpserver.http2.overPlaintextEnabled=true \
    -Dcom.beeico.httpserver.request.maxBodySize=1mb \
    -cp "$CP" com.beeico.httpserver.bench.BenchServer "$PORT" > "$log" 2>&1 &
  SERVER_PID=$!
  for _ in $(seq 1 60); do
    curl -fsS -m 1 "http://127.0.0.1:$PORT/hello" >/dev/null 2>&1 && return 0
    sleep 0.2
  done
  echo "server did not start; see $log" >&2
  return 1
}

stop_server() {
  if [ -n "${SERVER_PID:-}" ] && kill -0 "$SERVER_PID" 2>/dev/null; then
    curl -s -m 2 "http://127.0.0.1:$PORT/__shutdown" >/dev/null 2>&1
    kill "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
}
trap stop_server EXIT

# periodic jstack sampler: append thread dumps with a timestamp header
jstack_sampler() {
  local pid="$1" out="$2" stopfile="$3" interval="${4:-0.5}"
  while [ ! -f "$stopfile" ]; do
    echo "=== $(date +%H:%M:%S.%N) ===" >> "$out"
    "$JSTACK" "$pid" >> "$out" 2>/dev/null
    sleep "$interval"
  done
}

case "$MODE" in
  massive)
    SECS="${3:-20}"; CONC="${4:-300}"
    start_server || exit 1
    "$JCMD" "$SERVER_PID" JFR.start name=deep settings="$JFC" \
      filename="$OUT/$LABEL.jfr" >/dev/null || exit 1
    STOP="$OUT/$LABEL.jstack.stop"; rm -f "$STOP" "$OUT/$LABEL.jstack.txt"
    jstack_sampler "$SERVER_PID" "$OUT/$LABEL.jstack.txt" "$STOP" 0.5 &
    JS_PID=$!
    python3 "$DIR/perf_probe.py" --url "http://127.0.0.1:$PORT/hello" \
      --seconds "$SECS" --warmup 2 --concurrency "$CONC" --pid "$SERVER_PID" \
      --label "$LABEL" | tee "$OUT/$LABEL.json"
    rc=${PIPESTATUS[0]}
    touch "$STOP"; wait "$JS_PID" 2>/dev/null || true
    "$JCMD" "$SERVER_PID" JFR.stop name=deep >/dev/null || true
    python3 "$DIR/analyze_jfr.py" "$OUT/$LABEL.jfr" --top 30 > "$OUT/$LABEL.alloc.txt"
    python3 "$DIR/analyze_jfr_cpu.py" "$OUT/$LABEL.jfr" > "$OUT/$LABEL.cpu.txt"
    echo "jstack snapshots: $(grep -c '^===' "$OUT/$LABEL.jstack.txt")"
    exit "$rc"
    ;;
  h2big)
    TOTAL="${3:-80}"; LANES="${4:-8}"
    start_server || exit 1
    STOP="$OUT/$LABEL.jstack.stop"; rm -f "$STOP" "$OUT/$LABEL.jstack.txt"
    jstack_sampler "$SERVER_PID" "$OUT/$LABEL.jstack.txt" "$STOP" 0.5 &
    JS_PID=$!
    "$J" -cp "$CP" com.beeico.httpserver.http2.H2Bench "$PORT" muxBig "$TOTAL" "$LANES" \
      | tee "$OUT/$LABEL.h2.txt"
    rc=${PIPESTATUS[0]}
    touch "$STOP"; wait "$JS_PID" 2>/dev/null || true
    # sample process-level metrics during a second steady run for the JSON
    python3 "$DIR/perf_probe.py" --url "http://127.0.0.1:$PORT/hello" \
      --seconds 5 --warmup 1 --concurrency "$LANES" --pid "$SERVER_PID" \
      --label "$LABEL.h1side" > "$OUT/$LABEL.h1side.json"
    exit "$rc"
    ;;
  soak)
    SECS="${3:-3600}"; CONC="${4:-50}"
    start_server || exit 1
    CSV="$OUT/$LABEL.metrics.csv"; echo "ts,rss_mb,heap_used_mb,heap_committed_mb,ygc,fgc,gc_time_s,fd,threads" > "$CSV"
    STOP="$OUT/$LABEL.soak.stop"
    cat > "$OUT/$LABEL.monitor.py" <<'PYEOF'
import subprocess, time, sys, os
pid, csv, stopfile = sys.argv[1], sys.argv[2], sys.argv[3]
def jstat():
    try:
        out = subprocess.check_output(["jstat","-gc",pid], text=True).strip().splitlines()[-1].split()
        # JDK 25 jstat -gc (19 cols): S0C0 S1C1 S0U2 S1U3 EC4 EU5 OC6 OU7
        # MC8 MU9 CCSC10 CCSU11 YGC12 YGCT13 FGC14 FGCT15 CGC16 CGCT17 GCT18
        c = [float(x) for x in out]
        return (round((c[2]+c[3]+c[5]+c[7])/1024,1), round((c[0]+c[1]+c[4]+c[6])/1024,1),
                int(c[12]), c[13], int(c[14]), c[15], round(c[18],3))
    except Exception:
        return (0,0,0,0,0,0,0)
def fd_count():
    try:
        return subprocess.check_output(["lsof","-p",pid,"-Fn"], text=True, stderr=subprocess.DEVNULL).count("\nf")
    except Exception:
        return 0
def threads():
    try:
        return subprocess.check_output(["jstack",pid], text=True, stderr=subprocess.DEVNULL).count('\n"') + 1
    except Exception:
        return 0
with open(csv,"a") as f:
    while not os.path.exists(stopfile):
        rss = int(subprocess.check_output(["ps","-o","rss=","-p",pid], text=True).strip() or 0)
        hu,hc,ygc,ygct,fgc,fgct,gct = jstat()
        f.write(f"{int(time.time())},{rss//1024},{hu},{hc},{ygc},{fgc},{gct},{fd_count()},{threads()}\n")
        f.flush()
        time.sleep(10)
PYEOF
    python3 "$OUT/$LABEL.monitor.py" "$SERVER_PID" "$CSV" "$STOP" &
    MON_PID=$!
    python3 "$DIR/perf_probe.py" --url "http://127.0.0.1:$PORT/hello" \
      --seconds "$SECS" --warmup 5 --concurrency "$CONC" --pid "$SERVER_PID" \
      --label "$LABEL" | tee "$OUT/$LABEL.json"
    rc=${PIPESTATUS[0]}
    touch "$STOP"; wait "$MON_PID" 2>/dev/null || true
    exit "$rc"
    ;;
  *) echo "unknown mode: $MODE" >&2; exit 2 ;;
esac
