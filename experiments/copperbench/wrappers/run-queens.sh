#!/usr/bin/env bash
# Incremental n-Queens (clingo's examples/clingo/incqueens) copperbench wrapper.
#
#   bash run-queens.sh <config> <LO> <HI>
#     <config> : any configuration of the matrix
#     <LO> <HI>: one shot per board size LO..HI (the first shot holds boards 1..LO); every shot adds one row and
#                one column. No seeds: the instance is fully determined by the sizes.
#
# Alpha runs the encoding of examples/queens/gen_queens.py (the clingo encoding with its #program parts turned
# into facts added per shot); clingo runs the original incqueens.lp; DLV2, Incremental-DLV2 and ProASP run the same
# shot files as Alpha (ProASP: the attack closure grounded, ext/proasp/queens; it is tight, target/5 is acyclic).
set -u
source "$(cd "$(dirname "$0")" && pwd)/_common.sh"

CONFIG="${1:?config token required}"
resolve_config
LO="${2:?first board size required}"
HI="${3:?last board size required}"
announce queens "$LO-$HI"
Q="$EXAMPLES/queens"

case "$CONFIG" in
  alpha-mss|alpha-rebuilt|alpha-nsonly)
    mode="live"; [[ "$CONFIG" == alpha-rebuilt ]] && mode="batch"
    [[ "$CONFIG" == alpha-nsonly ]] && JVM_EXTRA="$NSONLY_FLAG"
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
  dlv2-rebuilt|idlv2|proasp)
    DIR="$(mktemp -d "$EXT_TMPDIR/queens.XXXXXX")"; LOG="$(mktemp)"; trap 'rm -rf "$DIR" "$LOG"' EXIT
    "$PYTHON" "$Q/gen_queens.py" "$DIR" "$LO" "$HI"
    case "$CONFIG" in
      dlv2-rebuilt) run_ext "$LOG" "$PYTHON" "$EXT/dlv2_rebuilt.py" queens "$DIR" ;;
      idlv2)        run_ext "$LOG" "$PYTHON" "$EXT/idlv2_driver.py" queens "$DIR" ;;
      proasp)       run_ext "$LOG" $PROASP_RUNNER queens "$EXT/proasp/queens" "$DIR" ;;
    esac
    ;;
  *) die_unsupported "config $CONFIG for queens" ;;
esac
