#!/bin/bash
# run_h2spec.sh — run the h2spec conformance suite against BenchServer.
#
# Exercises both an ordinary handler path (/large64k) and the pre-rendered
# reader-inline path (/hello). The only allowed failure is h2spec's 3.5/2
# invalid-preface case: BenchServer accepts HTTP/1.1 and h2c on the same port,
# so a non-HTTP/2 preface is answered with an HTTP/1.1 400 (the h2spec parser
# then reports unexpected EOF). Every other test must pass.
#
# env: JAVA_HOME (JDK 25), BENCH_PORT (default 18080), H2SPEC (binary path,
# default `h2spec` on PATH), MVN (default `mvn`).
set -o pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/../../.." && pwd)"
PORT="${BENCH_PORT:-18080}"
H2SPEC="${H2SPEC:-h2spec}"
MVN="${MVN:-mvn}"

if ! command -v "$H2SPEC" >/dev/null 2>&1 && [ ! -x "$H2SPEC" ]; then
  echo "h2spec binary not found: $H2SPEC (set H2SPEC or put h2spec on PATH)" >&2
  exit 127
fi
if [ ! -f "$ROOT/target/classes/com/beeico/bixi/ServerImpl.class" ] \
   || [ ! -f "$ROOT/target/test-classes/com/beeico/bixi/bench/BenchServer.class" ]; then
  (cd "$ROOT" && "$MVN" -q -DskipTests test-compile) || exit 1
fi

OUT="$ROOT/target/bench-h2spec"
mkdir -p "$OUT"

if curl -s -m 1 -o /dev/null "http://127.0.0.1:$PORT/hello" 2>/dev/null; then
  echo "port $PORT is already serving; stop that server before running h2spec" >&2
  exit 1
fi

J="$JAVA_HOME/bin/java"; [ -x "$J" ] || J=java
PID=""
cleanup() {
  if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
    curl -s -m 2 "http://127.0.0.1:$PORT/__shutdown" >/dev/null 2>&1 || true
    kill "$PID" 2>/dev/null || true
    wait "$PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

nohup "$J" -Dbeeico.bixi.http2.overPlaintextEnabled=true \
  -Dbeeico.bixi.request.maxBodySize=-1 \
  -cp "$ROOT/target/classes:$ROOT/target/test-classes" \
  com.beeico.bixi.bench.BenchServer "$PORT" > "$OUT/server.log" 2>&1 &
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
  echo "server did not start; see $OUT/server.log" >&2
  exit 1
fi

status=0
for target in hello large64k; do
  report="$OUT/h2spec-$target.xml"
  log="$OUT/h2spec-$target.log"
  echo "== h2spec -P /$target =="
  "$H2SPEC" -h 127.0.0.1 -p "$PORT" -P "/$target" -j "$report" > "$log" 2>&1 || true
  if ! python3 "$DIR/h2spec_verify.py" "$report" --log "$log"; then
    status=1
  fi
done
exit $status
