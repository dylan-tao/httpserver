#!/bin/bash
# run_ab.sh <label-a> <classes-a> <label-b> <classes-b> [seconds] [concurrency]
#
# Sequential A/B of two builds (each argument is a project root containing
# target/classes). For each build the same benchmark server and workload run
# twice (/hello and /bulk64k) through perf_probe.py, which reports QPS,
# latency, RSS, heap and GC. Results land in target/bench-ab/.
#
# env:
#   BENCH_PORT, JAVA_HOME (JDK 25)
#   PROCESSES (client OS processes, default 1; >1 bypasses the Python GIL)
#   A_SERVER_CLASS / B_SERVER_CLASS (default com.beeico.httpserver.bench.BenchServer)
#   A_MARKER / B_MARKER (default com/beeico/httpserver/ServerImpl.class)
#   A_TEST_CLASSES / B_TEST_CLASSES (extra classpath entries, optional)
#   A_JVM_ARGS / B_JVM_ARGS (space-separated -D flags)
set -o pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/../../.." && pwd)"
PORT="${BENCH_PORT:-18083}"
SECS="${5:-10}"
CONCURRENCY="${6:-16}"
PROCESSES="${PROCESSES:-1}"

OUT="$ROOT/target/bench-ab"
mkdir -p "$OUT"

export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 25 2>/dev/null)}"
J="$JAVA_HOME/bin/java"; [ -x "$J" ] || J=java
PID=""

DEFAULT_JVM_ARGS="-Dcom.beeico.httpserver.http2.overPlaintextEnabled=true -Dcom.beeico.httpserver.request.maxBodySize=1mb"
SERVER_A="${A_SERVER_CLASS:-com.beeico.httpserver.bench.BenchServer}"
SERVER_B="${B_SERVER_CLASS:-com.beeico.httpserver.bench.BenchServer}"
MARKER_A="${A_MARKER:-com/beeico/httpserver/ServerImpl.class}"
MARKER_B="${B_MARKER:-com/beeico/httpserver/ServerImpl.class}"
ARGS_A="${A_JVM_ARGS:-$DEFAULT_JVM_ARGS}"
ARGS_B="${B_JVM_ARGS:-$DEFAULT_JVM_ARGS}"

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
  local label="$1" classes="$2" path="$3" server="$4" marker="$5"
  local test_classes="$6" jvm_args="$7"
  local pname="${path#/}"
  local log="$OUT/$label.$pname.server.log"
  local url="http://127.0.0.1:$PORT/$path"

  if [ ! -f "$classes/target/classes/$marker" ]; then
    echo "missing marker $marker under $classes" >&2
    return 1
  fi

  local cp="$classes/target/classes"
  if [ -n "$test_classes" ] && [ -d "$test_classes" ]; then
    cp="$cp:$test_classes"
  fi

  local -a extra_args
  read -r -a extra_args <<< "$jvm_args"

  ( cd "$classes" && exec "$J" "${extra_args[@]}" -cp "$cp" "$server" "$PORT" ) > "$log" 2>&1 &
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

  sleep 3
  python3 "$DIR/metrics_snapshot.py" --pid "$PID" --label "$label.$pname.idle" \
    | tee "$OUT/$label.$pname.idle.json"

  python3 "$DIR/perf_probe.py" --url "$url" --seconds "$SECS" --warmup 3 \
    --concurrency "$CONCURRENCY" --processes "$PROCESSES" --pid "$PID" --label "$label.$pname" \
    | tee "$OUT/$label.$pname.json"
  local rc=${PIPESTATUS[0]}
  cleanup
  return $rc
}

for path in hello bulk64k; do
  run_variant "$1" "$2" "$path" "$SERVER_A" "$MARKER_A" "${A_TEST_CLASSES:-}" "${ARGS_A}" || exit 1
  run_variant "$3" "$4" "$path" "$SERVER_B" "$MARKER_B" "${B_TEST_CLASSES:-}" "${ARGS_B}" || exit 1
done
