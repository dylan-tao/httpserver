#!/bin/bash
# run_ab.sh <label-a> <classes-a> <label-b> <classes-b> [seconds] [concurrency]
#
# Sequential A/B of two builds (each argument is a project root containing
# target/classes and target/test-classes). For each build the same benchmark
# server and workload run twice (/hello and /bulk64k) through perf_probe.py,
# which reports QPS, latency, RSS and CPU. Results land in target/bench-ab/.
#
# env: JAVA_HOME (JDK 25), BENCH_PORT (default 18083).
set -o pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/../../.." && pwd)"
PORT="${BENCH_PORT:-18083}"
SECS="${5:-10}"
CONCURRENCY="${6:-16}"

OUT="$ROOT/target/bench-ab"
mkdir -p "$OUT"

export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 25 2>/dev/null)}"
J="$JAVA_HOME/bin/java"; [ -x "$J" ] || J=java
PID=""

cleanup() {
  if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
    curl -s -m 2 "http://127.0.0.1:$PORT/__shutdown" >/dev/null 2>&1
    kill "$PID" 2>/dev/null || true
    wait "$PID" 2>/dev/null || true
    PID=""
  fi
}
trap cleanup EXIT

run_variant() {
  local label="$1" classes="$2" path="$3"
  local pname="${path#/}"
  local test_classes="$classes/target/test-classes"
  [ -d "$test_classes" ] || test_classes="$ROOT/target/test-classes"
  local log="$OUT/$label.$pname.server.log"
  local url="http://127.0.0.1:$PORT/$path"

  if [ ! -f "$classes/target/classes/com/beeico/httpserver/ServerImpl.class" ]; then
    echo "missing classes under $classes" >&2
    return 1
  fi

  ( cd "$classes" && exec "$J" -Dcom.beeico.httpserver.http2OverNonSSL=true \
      -Dcom.beeico.httpserver.maxRequestBodySize=1048576 \
      -cp "$classes/target/classes:$test_classes" \
      com.beeico.httpserver.bench.BenchServer "$PORT" ) > "$log" 2>&1 &
  PID=$!

  local ready=0
  for _ in $(seq 1 50); do
    if curl -fsS -m 1 "http://127.0.0.1:$PORT/hello" >/dev/null 2>&1; then
      ready=1
      break
    fi
    sleep 0.2
  done
  if [ "$ready" -ne 1 ]; then
    echo "$label: server did not start; see $log" >&2
    return 1
  fi

  python3 "$DIR/perf_probe.py" --url "$url" --seconds "$SECS" --warmup 3 \
    --concurrency "$CONCURRENCY" --pid "$PID" --label "$label.$pname" \
    | tee "$OUT/$label.$pname.json"
  local rc=${PIPESTATUS[0]}
  cleanup
  return $rc
}

for path in hello bulk64k; do
  run_variant "$1" "$2" "$path" || exit 1
  run_variant "$3" "$4" "$path" || exit 1
done
