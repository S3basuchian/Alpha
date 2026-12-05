#!/usr/bin/env bash
# Graph 5-colouring under MIXED edits (grow / add-edge / retract / constrain) — copperbench wrapper, paper Table 4.
#
#   bash run-coloring.sh <config> <V> <E> <seed>         (any configuration of the matrix)
#     <V> <E>  : vertices / edges of the random base graph (|E| = 4|V|)    <seed> : sample seed
#
# 20 shots. The Alpha driver generates the base graph internally (JavaRandom) and records the model-dependent edit
# stream; every other system solves the per-shot full program dumps of that stream (coloring_dump / on_dumps), so all
# of them solve the identical programs. The constrain edit adds ':- cK(v).'; Incremental-DLV2 and ProASP take those
# as data for a fixed constraint (ProASP: program ext/proasp/coloring-forbid).
set -u
source "$(cd "$(dirname "$0")" && pwd)/_common.sh"

CONFIG="${1:?config token required}"
resolve_config
V="${2:?vertex count required}"
E="${3:?edge count required}"
SEED="${4:?sample seed required}"
announce coloring "$V-$E-s$SEED"
SHOTS="${SHOTS:-20}"
ROTATION="${ROTATION:-mix}"

case "$CONFIG" in
  alpha-mss|alpha-rebuilt|alpha-nsonly)
    label="live"; [[ "$CONFIG" == alpha-rebuilt ]] && label="batch"
    abl=""; [[ "$CONFIG" == alpha-nsonly ]] && abl="$NSONLY_FLAG"
    JVM_EXTRA="-Dcoloring.rotation=$ROTATION $abl" run_java IncrementalColoringBenchmark "$V" "$E" "$SHOTS" "$SEED"
    secs="$(grab_seconds "total $label:" "$JAVA_LOG")"
    [[ -n "$secs" ]] && emit "$secs"
    ;;
  *)
    coloring_dump "$ROTATION" "$V" "$E" "$SHOTS" "$SEED"
    on_dumps "$EXT/proasp/coloring-forbid"
    ;;
esac
