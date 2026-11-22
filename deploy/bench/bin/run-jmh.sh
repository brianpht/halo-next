#!/usr/bin/env bash
#
# Runs the halo-next JMH micro-benchmark suite at full rigor on the benchmark host.
# Extra args are passed through to JMH (e.g. a benchmark name regex).
#
# Env:
#   HALO_BENCH_RESULTS  results root (default /data/results)
#   JMH_FORKS           forks (default 3)
#   JMH_WARMUP          warmup iterations (default 5)
#   JMH_ITER            measurement iterations (default 5)
#   TASKSET_CPUS        optional cpu list to pin to (e.g. "2-5")
#
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(dirname "$HERE")"

java_bin() {
    if [ -x "$ROOT/jre/bin/java" ]; then echo "$ROOT/jre/bin/java";
    elif [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then echo "$JAVA_HOME/bin/java";
    else command -v java; fi
}

JAVA="$(java_bin)"
RESULTS="${HALO_BENCH_RESULTS:-/data/results}/jmh"
mkdir -p "$RESULTS"

ADD_OPENS="--add-opens java.base/jdk.internal.misc=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED --add-opens java.base/java.util.zip=ALL-UNNAMED"
FORKS="${JMH_FORKS:-3}"
WARMUP="${JMH_WARMUP:-5}"
ITER="${JMH_ITER:-5}"
TASKSET=""
[ -n "${TASKSET_CPUS:-}" ] && TASKSET="taskset -c ${TASKSET_CPUS}"

echo "[run-jmh] forks=$FORKS warmup=$WARMUP iter=$ITER results=$RESULTS"
# shellcheck disable=SC2086
exec $TASKSET "$JAVA" $ADD_OPENS -jar "$ROOT/jmh/benchmarks.jar" \
    -f "$FORKS" -wi "$WARMUP" -i "$ITER" \
    -prof gc \
    -jvmArgsAppend "$ADD_OPENS" \
    -rf json -rff "$RESULTS/results.json" \
    "$@"
