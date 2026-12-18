#!/bin/bash
# run_jfr_h2.sh [label] [count] [scenario] — JFR allocation profile under h2c load.
#
# Uses the repo's H2Bench load generator (seq / mux8 / upload256k /
# download64k / download1m, or "all" for seq + mux8). The server is the
# normal h1+h2 BenchServer; JFR is attached to the server JVM only.
#
# env: JAVA_HOME (JDK 25), BENCH_PORT (default 18082), TOP, CONC unused.
set -o pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/../../.." && pwd)"
PORT="${BENCH_PORT:-18084}"
LABEL="${1:-h2alloc}"
COUNT="${2:-20000}"
SCENARIO="${3:-all}"

OUT="$ROOT/target/bench-jfr"
mkdir -p "$OUT"

export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 25 2>/dev/null)}"
J="$JAVA_HOME/bin/java"; [ -x "$J" ] || J=java
JCMD="$JAVA_HOME/bin/jcmd"; [ -x "$JCMD" ] || JCMD=jcmd
MVN="${MVN:-/Users/dylan/Program/apache-maven-3.9.10/bin/mvn}"
[ -x "$MVN" ] || MVN=mvn
CP="$ROOT/target/classes:$ROOT/target/test-classes"

if [ ! -f "$ROOT/target/classes/com/beeico/httpserver/ServerImpl.class" ] \
   || [ ! -f "$ROOT/target/test-classes/com/beeico/httpserver/http2/H2Bench.class" ]; then
  (cd "$ROOT" && "$MVN" -q -DskipTests test-compile) || exit 1
fi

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
  -cp "$CP" com.beeico.httpserver.bench.BenchServer "$PORT" > "$LOG" 2>&1 &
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

"$J" -cp "$CP" com.beeico.httpserver.http2.H2Bench "$PORT" seq 2000 > "$OUT/$LABEL.warmup.txt" || exit 1

"$JCMD" "$PID" JFR.start name=alloc settings=profile filename="$JFR" >/dev/null || {
  echo "JFR.start failed; see $LOG" >&2
  exit 1
}

if [ "$SCENARIO" = "all" ]; then
  scenarios="seq mux8"
else
  scenarios="$SCENARIO"
fi
for sc in $scenarios; do
  "$J" -cp "$CP" com.beeico.httpserver.http2.H2Bench "$PORT" "$sc" "$COUNT" \
    | tee "$OUT/$LABEL.$sc.bench.txt" || exit 1
done

"$JCMD" "$PID" JFR.stop name=alloc >/dev/null || true
cleanup
PID=""

python3 "$DIR/analyze_jfr.py" "$JFR" --top "${TOP:-30}" | tee "$OUT/$LABEL.alloc.txt"
echo "JFR: $JFR"
