#!/bin/bash
# run_validation_jfr.sh <scenario> <label> [seconds] [concurrency]
#
# scenarios:
#   h1small   plain /hello keep-alive load
#   h1browser /hello with 16 realistic browser request headers + Cookie
#   h1massive high-concurrency keep-alive load (default 300 connections)
#   tls       HTTPS /hello with certificate verification disabled
#   mixed     h1 keep-alive load + h2c H2Bench mux8 at the same time
#
# Records cpu-alloc.jfc (CPU-time + execution + allocation + GC pauses),
# writes JSON metrics and hotspot reports to target/bench-validation/.
#
# env: BENCH_PORT (18086), TLS_PORT (18443), H2_COUNT (20000),
#      EXTRA_JVM_ARGS, JAVA_HOME (JDK 25).
set -o pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/../../.." && pwd)"
SCENARIO="${1:?scenario required}"
LABEL="${2:?label required}"
SECS="${3:-10}"
CONCURRENCY="${4:-16}"

OUT="$ROOT/target/bench-validation"
mkdir -p "$OUT"

export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 25 2>/dev/null)}"
J="$JAVA_HOME/bin/java"; [ -x "$J" ] || J=java
JCMD="$JAVA_HOME/bin/jcmd"; [ -x "$JCMD" ] || JCMD=jcmd
MVN="${MVN:-/Users/dylan/Program/apache-maven-3.9.10/bin/mvn}"
[ -x "$MVN" ] || MVN=mvn
CP="$ROOT/target/classes:$ROOT/target/test-classes"
JFC="$DIR/cpu-alloc.jfc"

if [ ! -f "$ROOT/target/classes/com/beeico/httpserver/ServerImpl.class" ] \
   || [ ! -f "$ROOT/target/test-classes/com/beeico/httpserver/http2/H2Bench.class" ]; then
  (cd "$ROOT" && "$MVN" -q -DskipTests test-compile) || exit 1
fi

BROWSER_HEADERS=(
  "User-Agent: Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/131.0 Safari/537.36"
  "Accept: text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
  "Accept-Language: en-US,en;q=0.9,zh-CN;q=0.8"
  "Accept-Encoding: gzip, deflate, br"
  "Upgrade-Insecure-Requests: 1"
  "Sec-Fetch-Dest: document"
  "Sec-Fetch-Mode: navigate"
  "Sec-Fetch-Site: none"
  "Sec-Fetch-User: ?1"
  "Cache-Control: max-age=0"
  "Cookie: session=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U; theme=dark; lang=en-US; tracking=8f7c2a91-6b3d-4f0e-9c2a-1d5e7f9a0b3c"
  "Referer: https://www.example.com/dashboard"
  "Origin: https://www.example.com"
  "DNT: 1"
  "X-Requested-With: XMLHttpRequest"
  "X-Forwarded-For: 203.0.113.42"
)
BROWSER_ARGS=()
for h in "${BROWSER_HEADERS[@]}"; do
  BROWSER_ARGS+=(--header "$h")
done

case "$SCENARIO" in
  h1small|h1browser|h1massive|mixed) PORT="${BENCH_PORT:-18086}"; SERVER=com.beeico.httpserver.bench.BenchServer; SCHEME=http ;;
  tls) PORT="${TLS_PORT:-18443}"; SERVER=com.beeico.httpserver.bench.TlsBenchServer; SCHEME=https ;;
  *) echo "unknown scenario: $SCENARIO" >&2; exit 2 ;;
esac

LOG="$OUT/$LABEL.server.log"
JFR="$OUT/$LABEL.jfr"
PID=""
H2PID=""
read -r -a EXTRA_ARGS <<< "${EXTRA_JVM_ARGS:-}"

cleanup() {
  if [ -n "$H2PID" ] && kill -0 "$H2PID" 2>/dev/null; then
    kill "$H2PID" 2>/dev/null || true
    wait "$H2PID" 2>/dev/null || true
  fi
  if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
    if [ "$SCENARIO" != "tls" ]; then
      curl -s -m 2 "http://127.0.0.1:$PORT/__shutdown" >/dev/null 2>&1
    fi
    kill "$PID" 2>/dev/null || true
    wait "$PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

nohup "$J" "${EXTRA_ARGS[@]}" -Dcom.beeico.httpserver.http2.overPlaintextEnabled=true \
  -Dcom.beeico.httpserver.request.maxBodySize=1mb \
  -cp "$CP" "$SERVER" "$PORT" > "$LOG" 2>&1 &
PID=$!

ready=0
for _ in $(seq 1 60); do
  if [ "$SCHEME" = "https" ]; then
    curl -kfsS -m 1 "https://127.0.0.1:$PORT/hello" >/dev/null 2>&1 && { ready=1; break; }
  else
    curl -fsS -m 1 "http://127.0.0.1:$PORT/hello" >/dev/null 2>&1 && { ready=1; break; }
  fi
  sleep 0.2
done
if [ "$ready" -ne 1 ]; then
  echo "$SCENARIO: server did not start; see $LOG" >&2
  exit 1
fi

run_probe() {
  local label="$1" url="$2" conc="$3"
  shift 3
  python3 "$DIR/perf_probe.py" --url "$url" --seconds "$SECS" --warmup 0 \
    --concurrency "$conc" --pid "$PID" --label "$label" "$@" \
    | tee "$OUT/$label.json"
  return ${PIPESTATUS[0]}
}

URL="$SCHEME://127.0.0.1:$PORT/hello"
case "$SCENARIO" in
  h1small)
    run_probe "$LABEL.warm" "$URL" "$CONCURRENCY" --seconds 2 >/dev/null
    ;;
  h1browser)
    run_probe "$LABEL.warm" "$URL" "$CONCURRENCY" --seconds 2 "${BROWSER_ARGS[@]}" >/dev/null
    ;;
  h1massive)
    run_probe "$LABEL.warm" "$URL" 30 --seconds 2 >/dev/null
    CONCURRENCY="${MASSIVE_CONC:-300}"
    ;;
  tls)
    run_probe "$LABEL.warm" "$URL" "$CONCURRENCY" --seconds 2 --insecure >/dev/null
    ;;
  mixed)
    "$J" -cp "$CP" com.beeico.httpserver.http2.H2Bench "$PORT" seq 1000 > "$OUT/$LABEL.h2warm.txt" 2>&1
    run_probe "$LABEL.warm" "$URL" "$CONCURRENCY" --seconds 2 >/dev/null
    ;;
esac

"$JCMD" "$PID" JFR.start name=validation settings="$JFC" filename="$JFR" >/dev/null || {
  echo "JFR.start failed; see $LOG" >&2
  exit 1
}

rc=0
case "$SCENARIO" in
  h1small)
    run_probe "$LABEL" "$URL" "$CONCURRENCY" || rc=$?
    ;;
  h1browser)
    run_probe "$LABEL" "$URL" "$CONCURRENCY" "${BROWSER_ARGS[@]}" || rc=$?
    ;;
  h1massive)
    run_probe "$LABEL" "$URL" "$CONCURRENCY" || rc=$?
    ;;
  tls)
    run_probe "$LABEL" "$URL" "$CONCURRENCY" --insecure || rc=$?
    ;;
  mixed)
    "$J" -cp "$CP" com.beeico.httpserver.http2.H2Bench "$PORT" mux8 "${H2_COUNT:-20000}" \
      > "$OUT/$LABEL.h2.txt" 2>&1 &
    H2PID=$!
    run_probe "$LABEL.h1" "$URL" "$CONCURRENCY" || rc=$?
    wait "$H2PID" || rc=$?
    H2PID=""
    ;;
esac

"$JCMD" "$PID" JFR.stop name=validation >/dev/null || true
cleanup
PID=""

python3 "$DIR/analyze_jfr.py" "$JFR" --top 30 > "$OUT/$LABEL.alloc.txt"
python3 "$DIR/analyze_jfr_cpu.py" "$JFR" > "$OUT/$LABEL.cpu.txt"
echo "scenario=$SCENARIO label=$LABEL secs=$SECS conc=$CONCURRENCY rc=$rc"
echo "JFR: $JFR"
exit $rc
