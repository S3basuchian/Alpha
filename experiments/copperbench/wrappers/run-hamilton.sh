#!/usr/bin/env bash
# Hamiltonian-cycle enumeration by rejection — copperbench wrapper (the domain where the foundedness level of the
# retention ladder separates).
# Fixed graph (examples/hamilton/gen_hc.py: planted cycle + random edges); each shot finds one Hamiltonian cycle
# and adds a constraint forbidding it, until no cycle is left (last shot UNSAT). Every configuration runs to
# exhaustion, so all of them solve the same task (enumeration order differs, the set of cycles does not).
#
#   bash run-hamilton.sh <config> <n> <m> <seed>
#     <config> : any configuration of the matrix
# Alpha, clingo and DLV2 add each forbidden cycle as a ground constraint. Incremental-DLV2 and ProASP cannot change the
# program after the first run, so they get the cycles as data for one fixed equivalent constraint
# (':- forb(K), not differs(K).'); ProASP also needs reachability in a tight, layered form (ext/proasp/hamilton).
#
# RESULT_SECONDS only for a finished run (ended with the UNSAT shot). RESULT_ANSWERS = cycles found; it must be
# equal across configurations of one instance (a mismatch is a soundness alarm).
set -u
source "$(cd "$(dirname "$0")" && pwd)/_common.sh"

CONFIG="${1:?config token required}"
resolve_config
N="${2:?vertex count required}"
M="${3:?edge count required}"
SEED="${4:?sample seed required}"
announce hamilton "$N-$M-s$SEED"
H="$EXAMPLES/hamilton"
INST="$H/instances/hc-n$N-m$M-s$SEED.lp"
[[ -s "$INST" ]] || { echo "missing instance $INST (run setup.sh)" >&2; exit 1; }
MAX_SHOTS="${HAMILTON_MAX_SHOTS:-100000}"

case "$CONFIG" in
  alpha-mss|alpha-rebuilt|alpha-nsonly)
    mode="live"; [[ "$CONFIG" == alpha-rebuilt ]] && mode="batch"
    [[ "$CONFIG" == alpha-nsonly ]] && JVM_EXTRA="$NSONLY_FLAG"
    run_java HamiltonEnumBenchmark "$H/hc.lp" "$INST" "$mode" "$EXT_SHOT_TIMEOUT" "$MAX_SHOTS"
    secs="$(grab_seconds "total $mode:" "$JAVA_LOG")"
    [[ -n "$secs" ]] && grep -q '^RESULT_FINISHED=1' "$JAVA_LOG" && emit "$secs"
    ;;
  clingo-mss|clingo-rebuilt)
    mode="mss"; [[ "$CONFIG" == clingo-rebuilt ]] && mode="rebuilt"
    CLOG="$(mktemp)"; trap 'rm -f "$CLOG"' EXIT
    "$PYTHON" "$H/clingo_hc_enum.py" "$H/hc.lp" "$INST" "$mode" "$MAX_SHOTS" 2>&1 | tee "$CLOG"
    secs="$(grab_seconds "total clingo $mode time:" "$CLOG")"
    [[ -n "$secs" ]] && grep -q '^RESULT_FINISHED=1' "$CLOG" && emit "$secs"
    ;;
  dlv2-rebuilt|idlv2|proasp)
    LOG="$(mktemp)"; trap 'rm -f "$LOG"' EXIT
    case "$CONFIG" in
      dlv2-rebuilt) run_ext "$LOG" "$PYTHON" "$EXT/dlv2_rebuilt.py" hamilton "$H/hc.lp" "$INST" "$MAX_SHOTS" ;;
      idlv2)        run_ext "$LOG" "$PYTHON" "$EXT/idlv2_driver.py" hamilton "$H/hc.lp" "$INST" "$MAX_SHOTS" ;;
      proasp)       run_ext "$LOG" $PROASP_RUNNER hamilton "$EXT/proasp/hamilton" "$INST" "$MAX_SHOTS" ;;
    esac
    ;;
  *) die_unsupported "config $CONFIG for hamilton" ;;
esac
