#!/usr/bin/env bash
# Gardener, N_l ablation on an IDENTICAL replayed trajectory (ext benchmark "gardener-nl").
#
#   bash run-gardener-nl.sh <config> <W> <H> <F> <SHOTS> <seed>
#     <config> : alpha-mss    AlphaInc (N_s + N_l carried), replaying the recorded trajectory
#              | alpha-nsonly AlphaInc with N_l dropped every shot, replaying the same trajectory
#              | clingo-rebuilt  the recorder itself (clingo, fresh Control per shot, own path) — its time
#                             is the clingo-rebuilt reference on exactly this trajectory
#
# Every job first RECORDS the trajectory with clingo-rebuilt (deterministic: same spec + seed -> same plans ->
# same file; the sha256 is printed as RESULT_TRAJ_SHA so collect/the runbook can check that both Alpha
# variants replayed the identical sequence). Recording time is NOT part of the Alpha results. If clingo's own
# walk stops early (no safe plan), the trajectory is short and the run is marked unfinished.
#
# Both Alpha columns run with -Dgardener.diagnose=true: a live run that stops early re-solves the stuck state
# fresh and prints "DIAG: fresh solve of the same state: SAT" when the stop was the known spurious UNSAT.
set -u
source "$(cd "$(dirname "$0")" && pwd)/_common.sh"

CONFIG="${1:?config token required}"
resolve_config
W="${2:?garden size required}"
H="${3:?horizon required}"
F="${4:?frog count required}"
SHOTS="${5:?shot count required}"
SEED="${6:?sample seed required}"
announce gardener-nl "$W-$H-$F-$SHOTS-s$SEED"
SPEC="$EXAMPLES/gardener/instances/inst-W${W}-f${F}-d5-s${SEED}.spec"
[[ -s "$SPEC" ]] || { echo "missing instance spec $SPEC (run ext/setup-ext.sh)" >&2; exit 1; }

TRAJ="$(mktemp)"; RLOG="$(mktemp)"; trap 'rm -f "$TRAJ" "$RLOG"' EXIT
"$PYTHON" "$EXAMPLES/gardener/gardener_clingo.py" record "$W" "$H" "$F" "$SHOTS" "$SEED" "$SPEC" "$TRAJ" > "$RLOG" 2>&1
nlines=$(grep -c . "$TRAJ" || true)
echo "RESULT_TRAJ_SHA=$(shasum -a 256 "$TRAJ" 2>/dev/null | cut -c1-16 || sha256sum "$TRAJ" | cut -c1-16)"
echo "RESULT_TRAJ_LEN=$nlines"
if [[ "$nlines" != "$SHOTS" ]]; then
    echo "recorder (clingo own path) completed only $nlines/$SHOTS shots — trajectory unusable"
    tail -3 "$RLOG"
    echo "RESULT_UNFINISHED=1"
    exit 0
fi

case "$CONFIG" in
  clingo-rebuilt)
    cat "$RLOG"
    surv="$(grep -oE 'survived=[0-9]+/[0-9]+' "$RLOG" | tail -1)"; surv="${surv#survived=}"
    tot="$(grep -oE 'totalSolve=[0-9.]+' "$RLOG" | tail -1 | cut -d= -f2)"
    echo "RESULT_SURVIVED=$surv"
    [[ "$surv" == "$SHOTS/$SHOTS" && -n "$tot" ]] && emit "$tot"
    ;;
  alpha-mss|alpha-nsonly)
    abl="-Dgardener.diagnose=true"; [[ "$CONFIG" == alpha-nsonly ]] && abl="$abl $NSONLY_FLAG"
    JVM_EXTRA="-Dgardener.shotCapSec=1700 -Dgardener.heuristic=NAIVE $abl" \
        run_java GardenerBenchmark live "$W" "$H" "$F" "$SHOTS" "$SEED" "$SPEC" "$TRAJ"
    surv="$(grep -oE 'survived=[0-9]+/[0-9]+' "$JAVA_LOG" | tail -1)"; surv="${surv#survived=}"
    tot="$(grep -oE 'totalSolve=[0-9.]+' "$JAVA_LOG" | tail -1 | cut -d= -f2)"
    echo "RESULT_SURVIVED=$surv"
    grep -q "DIAG: fresh solve of the same state: SAT" "$JAVA_LOG" && echo "RESULT_SPURIOUS_UNSAT=1"
    [[ "$surv" == "$SHOTS/$SHOTS" && -n "$tot" ]] && emit "$tot"
    ;;
  *) echo "unknown config: $CONFIG" >&2; exit 2 ;;
esac
