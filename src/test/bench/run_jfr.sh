#!/bin/bash
# run_jfr.sh [label] [seconds] [path] — allocation profile of a live server.
#
# Starts BenchServer on BENCH_PORT (default 18082), warms it up, records
# jdk.ObjectAllocationSample via jcmd while a keep-alive load runs, then
# prints the hottest allocation sites through analyze_jfr.py.
#
# env: JAVA_HOME (JDK 25), BENCH_PORT, CONC (connections, default 16), TOP.
set -o pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/../../.." && pwd)"
PORT="${BENCH_PORT:-18082}"
LABEL="${1:-alloc}"
DURATION="${2:-10}"
PATHNAME="${3:-hello}"
CONCURRENCY="${CONC:-16}"

# create the output directory BEFORE any redirection into it
OUT="$ROOT/target/bench-jfr"
mkdir -p "$OUT"

export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 25 2>/dev/null)}"
J="$JAVA_HOME/bin/java"; [ -x "$J" ] || J=java
JCMD="$JAVA_HOME/bin/jcmd"; [ -x "$JCMD" ] || JCMD=jcmd
MVN="${MVN:-/Users/dylan/Program/apache-maven-3.9.10/bin/mvn}"
[ -x "$MVN" ] || MVN=mvn

if [ ! -f "$ROOT/target/classes/com/beeico/httpserver/ServerImpl.class" ] \
   || [ ! -f "$ROOT/target/test-classes/com/beeico/httpserver/bench/BenchServer.class" ]; then
  (cd "$ROOT" && "$MVN" -q -DskipTests test-compile) || exit 1
fi

URL="http://127.0.0.1:$PORT/$PATHNAME"
LOG="$OUT/$LABEL.server.log"
JFR="$OUT/$LABEL.jfr"
PID=""

cleanup() {
  if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
    curl -s -m 2 "http://127.0.0.1:$PORT/__shutdown" >/dev/null 2>&1
    kill "$PID" 2>/dev/null || true
    wait "$PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

nohup "$J" -Dcom.beeico.httpserver.http2.overPlaintextEnabled=true \
  -Dcom.beeico.httpserver.request.maxBodySize=1mb \
  -cp "$ROOT/target/classes:$ROOT/target/test-classes" \
  com.beeico.httpserver.bench.BenchServer "$PORT" > "$LOG" 2>&1 &
PID=$!

ready=0
for _ in $(seq 1 50); do
  if curl -fsS -m 1 "http://127.0.0.1:$PORT/hello" >/dev/null 2>&1; then
    ready=1
    break
  fi
  sleep 0.2
done
if [ "$ready" -ne 1 ]; then
  echo "server did not start; see $LOG" >&2
  exit 1
fi

python3 "$DIR/perf_probe.py" --url "$URL" --seconds 3 --warmup 1 \
  --concurrency "$CONCURRENCY" > "$OUT/$LABEL.warmup.json" || exit 1

"$JCMD" "$PID" JFR.start name=alloc settings=profile filename="$JFR" >/dev/null || {
  echo "JFR.start failed; see $LOG" >&2
  exit 1
}

python3 "$DIR/perf_probe.py" --url "$URL" --seconds "$DURATION" --warmup 0 \
  --concurrency "$CONCURRENCY" --pid "$PID" --label "$LABEL" \
  | tee "$OUT/$LABEL.probe.json" || exit 1

"$JCMD" "$PID" JFR.stop name=alloc >/dev/null || true
cleanup
PID=""

python3 "$DIR/analyze_jfr.py" "$JFR" --top "${TOP:-25}" | tee "$OUT/$LABEL.alloc.txt"
echo "JFR: $JFR"
