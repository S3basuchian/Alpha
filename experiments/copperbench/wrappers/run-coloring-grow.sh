#!/usr/bin/env bash
# Graph 5-colouring, MONOTONE GROWTH (rotation=grow) — copperbench wrapper.
#
#   bash run-coloring-grow.sh <config> <V> <E> <SHOTS> <seed>     (any configuration of the matrix)
#     <V> <E>  : vertices / edges of the random base graph (|E| = 4|V|)
#     <SHOTS>  : number of incremental growth shots    <seed> : sample seed
#
# Every shot adds one pendant vertex + one edge to a random existing vertex: a monotone edit that never invalidates
# the current colouring. The base graph is easy to colour (degree 8, below the 5-colouring transition), so this
# isolates grounding / atom-store reuse. The Alpha driver generates the graph (JavaRandom, per-sample seed) and dumps
# each shot's full program; every other system solves those dumps (coloring_dump / on_dumps).
set -u
source "$(cd "$(dirname "$0")" && pwd)/_common.sh"

CONFIG="${1:?config token required}"
resolve_config
V="${2:?vertex count required}"
E="${3:?edge count required}"
SHOTS="${4:?shot count required}"
SEED="${5:?sample seed required}"
announce coloring-grow "$V-$E-$SHOTS-s$SEED"

case "$CONFIG" in
  alpha-mss|alpha-rebuilt|alpha-nsonly)
    label="live"; [[ "$CONFIG" == alpha-rebuilt ]] && label="batch"
    abl=""; [[ "$CONFIG" == alpha-nsonly ]] && abl="$NSONLY_FLAG"
    JVM_EXTRA="-Dcoloring.rotation=grow $abl" run_java IncrementalColoringBenchmark "$V" "$E" "$SHOTS" "$SEED"
    secs="$(grab_seconds "total $label:" "$JAVA_LOG")"
    [[ -n "$secs" ]] && emit "$secs"
    ;;
  *)
    coloring_dump grow "$V" "$E" "$SHOTS" "$SEED"
    on_dumps "$EXT/proasp/coloring"
    ;;
esac
