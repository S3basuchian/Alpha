#!/usr/bin/env bash
# Graph 5-colouring, add-only growth NEAR THE 5-COLOURING THRESHOLD — the N_l ablation benchmark (ext
# benchmark "coloring-nl"). Same driver and protocol as run-coloring-grow.sh (rotation=grow: each shot adds
# one pendant vertex + edge), but on a small random base graph with average degree ~10-11 whose first solve
# is search-hard, and with a per-shot cap.
#
#   bash run-coloring-nl.sh <config> <V> <E> <SHOTS> <capSec> <seed>
#     <config> : alpha-mss (N_s+N_l) | alpha-nsonly (N_l dropped every shot) | alpha-rebuilt | clingo-rebuilt
#
# A shot that hits <capSec> is a TIMEOUT: for the live columns the driver stops the sequence there, so the
# run is unfinished (no RESULT_SECONDS); RESULT_LIVE_TIMEOUTS / RESULT_BATCH_TIMEOUTS report the counts.
# Pendants never make a colourable graph uncolourable, so any live UNSAT shot after a SAT base is a soundness
# alarm (RESULT_LIVE_UNSAT=<n>).
set -u
source "$(cd "$(dirname "$0")" && pwd)/_common.sh"

CONFIG="${1:?config token required}"
resolve_config
V="${2:?vertex count required}"
E="${3:?edge count required}"
SHOTS="${4:?shot count required}"
CAP="${5:?per-shot cap required}"
SEED="${6:?sample seed required}"
announce coloring-nl "$V-$E-$SHOTS-s$SEED"
MAIN="IncrementalColoringBenchmark"

case "$CONFIG" in
  alpha-mss|alpha-rebuilt|alpha-nsonly)
    label="live"; [[ "$CONFIG" == alpha-rebuilt ]] && label="batch"
    abl=""; [[ "$CONFIG" == alpha-nsonly ]] && abl="$NSONLY_FLAG"
    JVM_EXTRA="-Dcoloring.rotation=grow $abl" run_java "$MAIN" "$V" "$E" "$SHOTS" "$SEED" "$CAP"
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
  clingo-rebuilt)
    DUMP="$(mktemp -d)"; CLOG="$(mktemp)"; trap 'rm -rf "$DUMP" "$CLOG"' EXIT
    JVM_EXTRA="-Dcoloring.rotation=grow -DclingoDumpDir=$DUMP" run_java "$MAIN" "$V" "$E" "$SHOTS" "$SEED" "$CAP" >/dev/null
    "$PYTHON" "$EXAMPLES/coloring/clingo-coloring.py" "$DUMP" 2>&1 | tee "$CLOG"
    secs="$(grab_seconds 'total clingo rebuilt time:' "$CLOG")"
    [[ -n "$secs" ]] && emit "$secs"
    ;;
  *) echo "unknown config: $CONFIG" >&2; exit 2 ;;
esac
