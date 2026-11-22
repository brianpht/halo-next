#!/usr/bin/env bash
#
# Runs one halo-next macro workload against a DB directory on local NVMe.
#
# Usage: run-macro.sh WORKLOAD TIER [DB_DIR]
#   WORKLOAD  FILL_SEQUENCE|FILL_RANDOM|READ_RANDOM|RANDOM_UPDATE|READ_AND_UPDATE|COMPACTION|SOAK
#   TIER      smoke|small|medium|release
#   DB_DIR    DB directory (default /data/db)
#
# Env:
#   HALO_BENCH_RESULTS  results root (default /data/results)
#   DROP_CACHES=1       drop the page cache before the run (needs root)
#   TASKSET_CPUS        cpu list to pin to (e.g. "2-5")
#   BENCH_THREADS / BENCH_READS / BENCH_WRITE_RATE / BENCH_DURATION  optional overrides
#
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(dirname "$HERE")"

WORKLOAD="${1:?usage: run-macro.sh WORKLOAD TIER [DB_DIR]}"
TIER="${2:?usage: run-macro.sh WORKLOAD TIER [DB_DIR]}"
DB_DIR="${3:-/data/db}"

java_bin() {
    if [ -x "$ROOT/jre/bin/java" ]; then echo "$ROOT/jre/bin/java";
    elif [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then echo "$JAVA_HOME/bin/java";
    else command -v java; fi
}

JAVA="$(java_bin)"
RESULTS="${HALO_BENCH_RESULTS:-/data/results}/benchmark"
mkdir -p "$RESULTS" "$DB_DIR"

if [ "${DROP_CACHES:-0}" = "1" ] && [ "$(id -u)" = "0" ]; then
    sync
    echo 3 > /proc/sys/vm/drop_caches
    echo "[run-macro] dropped page cache"
fi

ADD_OPENS="--add-opens java.base/jdk.internal.misc=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED --add-opens java.base/java.util.zip=ALL-UNNAMED"
TASKSET=""
[ -n "${TASKSET_CPUS:-}" ] && TASKSET="taskset -c ${TASKSET_CPUS}"

PROPS="-Dhalo.bench.workload=$WORKLOAD -Dhalo.bench.tier=$TIER -Dhalo.bench.dir=$DB_DIR -Dhalo.bench.out=$RESULTS"
[ -n "${BENCH_THREADS:-}" ] && PROPS="$PROPS -Dhalo.bench.threads=$BENCH_THREADS"
[ -n "${BENCH_READS:-}" ] && PROPS="$PROPS -Dhalo.bench.reads=$BENCH_READS"
[ -n "${BENCH_WRITE_RATE:-}" ] && PROPS="$PROPS -Dhalo.bench.writeRate=$BENCH_WRITE_RATE"
[ -n "${BENCH_DURATION:-}" ] && PROPS="$PROPS -Dhalo.bench.duration=$BENCH_DURATION"

echo "[run-macro] $WORKLOAD / $TIER / db=$DB_DIR / results=$RESULTS"
# shellcheck disable=SC2086
exec $TASKSET "$JAVA" $ADD_OPENS $PROPS \
    -cp "$ROOT/benchmark/lib/*" \
    io.justrade.halonext.benchmark.BenchmarkRunner
