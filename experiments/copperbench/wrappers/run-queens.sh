#!/usr/bin/env bash
# Incremental n-Queens (clingo's examples/clingo/incqueens) copperbench wrapper.
#
#   bash run-queens.sh <config> <LO> <HI>
#     <config> : alpha-mss | alpha-plain | alpha-rebuilt | clingo-mss | clingo-rebuilt
#     <LO> <HI>: one shot per board size LO..HI (the first shot holds boards 1..LO); every shot adds one row and
#                one column. No seeds: the instance is fully determined by the sizes.
#
# Alpha runs the encoding of examples/queens/gen_queens.py (the clingo encoding with its #program parts turned
# into facts added per shot); clingo runs the original incqueens.lp.
set -u
source "$(cd "$(dirname "$0")" && pwd)/_common.sh"

CONFIG="${1:?config token required}"
resolve_config
LO="${2:?first board size required}"
HI="${3:?last board size required}"
announce queens "$LO-$HI"
Q="$EXAMPLES/queens"

case "$CONFIG" in
  alpha-mss|alpha-rebuilt)
    mode="live"; [[ "$CONFIG" == alpha-rebuilt ]] && mode="batch"
    DIR="$(mktemp -d)"; trap 'rm -rf "$DIR"' EXIT
    "$PYTHON" "$Q/gen_queens.py" "$DIR" "$LO" "$HI"
    run_java ShotFileBenchmark "$DIR" "$mode" "${QUEENS_CAP:-1790}"
    secs="$(grab_seconds "TOTAL $mode" "$JAVA_LOG")"
    [[ -n "$secs" ]] && emit "$secs"
    ;;
  clingo-mss|clingo-rebuilt)
    CLOG="$(mktemp)"; trap 'rm -f "$CLOG"' EXIT
    extra=""; [[ "$CONFIG" == clingo-rebuilt ]] && extra="rebuilt"
    "$PYTHON" "$Q/clingo_queens.py" "$Q/incqueens.lp" "$LO" "$HI" $extra 2>&1 | tee "$CLOG"
    secs="$(grab_seconds 'total clingo (mss|rebuilt) time:' "$CLOG")"
    [[ -n "$secs" ]] && emit "$secs"
    ;;
  *) die_unsupported "config $CONFIG for queens" ;;
esac
