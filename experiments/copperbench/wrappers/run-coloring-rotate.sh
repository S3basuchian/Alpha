#!/usr/bin/env bash
# Graph 5-colouring NEAR THE 5-COLOURING THRESHOLD under EDGE ROTATION — copperbench wrapper.
# Every shot retracts one random edge and adds one random new edge. The edit stream depends only on the seed (not on
# the answer sets), so every configuration solves the identical sequence of programs: the Alpha configurations
# directly, every other system on the per-shot program dumps (coloring_dump / on_dumps). This is the domain where the
# retention ladder separates (learned nogoods through the completion nogoods survive the rotation).
#
#   bash run-coloring-rotate.sh <config> <V> <E> <SHOTS> <capSec> <seed>     (any configuration of the matrix)
#
# A shot that hits <capSec> in an Alpha configuration is a TIMEOUT: the driver stops the sequence there, so the run
# is unfinished (no RESULT_SECONDS); RESULT_LIVE_TIMEOUTS / RESULT_BATCH_TIMEOUTS report the counts.
# RESULT_LIVE_UNSAT=<n> counts UNSAT shots (legitimate: a new edge can make the graph uncolourable).
set -u
source "$(cd "$(dirname "$0")" && pwd)/_common.sh"

CONFIG="${1:?config token required}"
resolve_config
V="${2:?vertex count required}"
E="${3:?edge count required}"
SHOTS="${4:?shot count required}"
CAP="${5:?per-shot cap required}"
SEED="${6:?sample seed required}"
announce coloring-rotate "$V-$E-$SHOTS-s$SEED"
MAIN="IncrementalColoringBenchmark"

case "$CONFIG" in
  alpha-mss|alpha-rebuilt|alpha-nsonly)
    label="live"; [[ "$CONFIG" == alpha-rebuilt ]] && label="batch"
    abl=""; [[ "$CONFIG" == alpha-nsonly ]] && abl="$NSONLY_FLAG"
    JVM_EXTRA="-Dcoloring.rotation=rotate $abl" run_java "$MAIN" "$V" "$E" "$SHOTS" "$SEED" "$CAP"
    lt="$(grep -oE 'total live: .*\(([0-9]+) timeout' "$JAVA_LOG" | grep -oE '\([0-9]+' | tr -d '(')"
    bt="$(grep -oE 'total batch: .*\(([0-9]+) timeout' "$JAVA_LOG" | grep -oE '\([0-9]+' | tr -d '(')"
    nl="$(grep -E '^  live  shot' "$JAVA_LOG" | grep -c '  UNSAT' || true)"
    nshots="$(grep -cE '^  live  shot' "$JAVA_LOG" || true)"
    echo "RESULT_LIVE_TIMEOUTS=${lt:-?}"; echo "RESULT_BATCH_TIMEOUTS=${bt:-?}"
    echo "RESULT_LIVE_UNSAT=$nl"; echo "RESULT_LIVE_SHOTS=$nshots"
    secs="$(grab_seconds "total $label:" "$JAVA_LOG")"
    if [[ "$label" == live ]]; then
        [[ "${lt:-1}" == 0 && "$nshots" == "$SHOTS" && -n "$secs" ]] && emit "$secs"
    else
        [[ "${bt:-1}" == 0 && -n "$secs" ]] && emit "$secs"
    fi
    ;;
  *)
    coloring_dump rotate "$V" "$E" "$SHOTS" "$SEED" "$CAP"
    on_dumps "$EXT/proasp/coloring"
    ;;
esac
