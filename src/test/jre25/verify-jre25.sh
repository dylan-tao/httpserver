#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
MVN="${MVN:-mvn}"
: "${JAVA_HOME:?JAVA_HOME must point to a JDK 25}"

cd "$ROOT"

"$MVN" -q -DskipTests clean package

JAR="$(ls target/beeico-bixi-server-*.jar | grep -Ev -- '-sources|-javadoc' | head -1)"
if [[ -z "$JAR" ]]; then
  echo "no core jar produced" >&2
  exit 1
fi

if unzip -l "$JAR" | grep -q 'META-INF/services/'; then
  echo "stale service metadata must not be packaged:" >&2
  unzip -l "$JAR" | grep 'META-INF/services/' >&2
  exit 1
fi

if unzip -p "$JAR" META-INF/MANIFEST.MF | grep -q '^Main-Class:'; then
  echo "core jar must not declare Main-Class" >&2
  exit 1
fi

if unzip -l "$JAR" | grep -qE 'DefaultHttpServerProvider|OptimizedHeaders|LazyRequestHeaders|HttpExchangeImpl|HttpsExchangeImpl|LinkHandler'; then
  echo "deleted Phase1-4 type found in core jar" >&2
  unzip -l "$JAR" | grep -E 'DefaultHttpServerProvider|OptimizedHeaders|LazyRequestHeaders|HttpExchangeImpl|HttpsExchangeImpl|LinkHandler' >&2
  exit 1
fi

REQUIRES="$(grep -E '^[[:space:]]*requires[[:space:]]' src/main/java/module-info.java | tr -d '[:space:]')"
if [[ "$REQUIRES" != "requiresjava.management;" ]]; then
  echo "module-info.java may require java.management and nothing else, found: $REQUIRES" >&2
  grep -En '^[[:space:]]*requires[[:space:]]' src/main/java/module-info.java >&2
  exit 1
fi

JDEPS="$("$JAVA_HOME/bin/jdeps" -s target/classes | sed '/^[[:space:]]*$/d' | sort)"
EXPECTED="com.beeico.bixi -> java.base
com.beeico.bixi -> java.management"
if [[ "$JDEPS" != "$EXPECTED" ]]; then
  echo "jdeps must report java.base and java.management only:" >&2
  echo "$JDEPS" >&2
  exit 1
fi

"$JAVA_HOME/bin/jlink" --no-header-files --no-man-pages --strip-debug \
  --add-modules java.base,java.management \
  --output target/jre25-runtime

rm -rf target/jre25-smoke-classes
"$JAVA_HOME/bin/javac" -cp "$JAR" -d target/jre25-smoke-classes src/test/extras/Jre25Smoke.java

target/jre25-runtime/bin/java -cp "$JAR:target/jre25-smoke-classes" Jre25Smoke
