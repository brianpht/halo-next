#!/usr/bin/env bash
#
# Renders a latency chart from the macro-harness .hgrm files using the vendored
# hdr-plot script. Overlays every .hgrm in the results directory as one series.
#
# Usage: plot.sh [OUTPUT_PNG]
#
# Env:
#   HALO_BENCH_RESULTS  results root (default /data/results)
#   PYTHON              python interpreter (default python3)
#
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(dirname "$HERE")"

RESULTS="${HALO_BENCH_RESULTS:-/data/results}/benchmark"
OUT="${1:-$RESULTS/latency.png}"
PY="${PYTHON:-python3}"

shopt -s nullglob
hgrms=("$RESULTS"/*.hgrm)
if [ "${#hgrms[@]}" -eq 0 ]; then
    echo "[plot] no .hgrm files in $RESULTS; run a latency workload first" >&2
    exit 1
fi

echo "[plot] plotting ${#hgrms[@]} file(s) -> $OUT"
exec "$PY" "$ROOT/hdr-plot/hdr_plot.py" \
    --noversion --units us --title "halo-next latency" --output "$OUT" "${hgrms[@]}"
