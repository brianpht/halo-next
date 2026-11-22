#!/usr/bin/env bash
#
# Builds the self-contained halo-next benchmark runtime tarball.
# All compilation and dependency resolution happen here on the operator side;
# the benchmark host only extracts and runs java.
#
# Usage:
#   deploy/bench/build-artifacts.sh                 # bundle a pinned Temurin 21 JRE
#   SKIP_JRE=1 deploy/bench/build-artifacts.sh      # skip the JRE (use host java)
#   JRE_URL=... deploy/bench/build-artifacts.sh     # override the JRE download
#
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DEPLOY_DIR="$ROOT/deploy/bench"
OUT="$DEPLOY_DIR/halo-next-bench.tgz"
JRE_URL="${JRE_URL:-https://api.adoptium.net/v3/binary/latest/21/ga/linux/x64/jre/hotspot/normal/eclipse}"

echo "[build-artifacts] building jmhJar and benchmarkLib ..."
"$ROOT/gradlew" --quiet jmhJar benchmarkLib

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT

echo "[build-artifacts] staging JMH suite ..."
mkdir -p "$STAGE/jmh"
jmh_jar="$(ls "$ROOT"/build/libs/*-jmh.jar 2>/dev/null | head -n1 || true)"
if [ -z "$jmh_jar" ]; then
    echo "[build-artifacts] ERROR: no *-jmh.jar in build/libs" >&2
    exit 1
fi
cp "$jmh_jar" "$STAGE/jmh/benchmarks.jar"

echo "[build-artifacts] staging macro harness ..."
mkdir -p "$STAGE/benchmark/lib"
cp "$ROOT"/build/benchmark-lib/*.jar "$STAGE/benchmark/lib/"

echo "[build-artifacts] vendoring hdr-plot ..."
mkdir -p "$STAGE/hdr-plot"
cp "$ROOT"/tmp/hdr-plot/hdr_plot/hdr_plot.py "$STAGE/hdr-plot/"

echo "[build-artifacts] staging run scripts ..."
cp -r "$DEPLOY_DIR/bin" "$STAGE/bin"
chmod +x "$STAGE"/bin/*.sh

if [ "${SKIP_JRE:-0}" = "1" ]; then
    echo "[build-artifacts] SKIP_JRE=1, not bundling a JRE (host java will be used)"
else
    echo "[build-artifacts] downloading Temurin 21 JRE ..."
    mkdir -p "$STAGE/jre"
    curl -fsSL "$JRE_URL" -o "$STAGE/jre.tgz"
    tar -xzf "$STAGE/jre.tgz" -C "$STAGE/jre" --strip-components=1
    rm -f "$STAGE/jre.tgz"
fi

echo "[build-artifacts] packing $OUT ..."
tar -czf "$OUT" -C "$STAGE" .
echo "[build-artifacts] done: $OUT"
tar -tzf "$OUT" | sed 's/^/  /' | head -n 40
