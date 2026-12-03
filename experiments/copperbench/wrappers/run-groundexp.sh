#!/usr/bin/env bash
# Ground explosion, MODEL-DEPENDENT forbid-all (maxAS=2) — copperbench wrapper.
# Each shot: enumerate up to 2 answer sets, block ALL selected elements found (:- p(i,...,i).),
# re-solve. Own sequence per solver (like cutedge): every column drives its own forbid stream.
# copperbench passes, positionally:  $1 config   $2 domSize   $3 shots   $4 seed
set -u
source "$(cd "$(dirname "$0")" && pwd)/_common.sh"

MAXAS="${GE_MAXAS:-2}"   # GE_MAXAS=1 only for the ProASP comparison benchmark (groundexp-1as)
CONFIG="${1:?config token required}"
resolve_config
N="${2:?domain size required}"
SHOTS="${3:?shot count required}"
SEED="${4:?sample seed required}"
announce "${GE_BENCH_NAME:-groundexp}" "$N-$SHOTS-s$SEED"

GE="$EXAMPLES/groundexp"
ENCODING="$GE/encoding.lp"
DOM="$GE/instances/dom-$N.lp"
MAIN="IncrementalGroundExpModelForbidBenchmark"
[[ -f "$DOM" ]] || { mkdir -p "$GE/instances"; "$PYTHON" "$GE/gen_dom.py" "$N" > "$DOM"; }

# forbid-all is deterministic; the sample SEED is only a timing repetition (the instance is fixed).
case "$CONFIG" in
  alpha-mss|alpha-rebuilt|alpha-nsonly)
    m=mss; label="total mss:"; abl=""
    [[ "$CONFIG" == alpha-rebuilt ]] && { m=rebuilt; label="total rebuilt:"; }
    # alpha-nsonly (ext): N_s-only ablation; also logs per-shot lines (-Dge.perShot, stderr) so an early stop
    # on an empty selection is visible. The two original configs run exactly as before.
    [[ "$CONFIG" == alpha-nsonly ]] && abl="$NSONLY_FLAG -Dge.perShot=true"
    JVM_EXTRA="-Dge.forbidAll=true -Dge.mode=$m $abl" run_java "$MAIN" "$ENCODING" "$DOM" "$SHOTS" "$MAXAS" "$SEED"
    secs="$(grab_seconds "$label" "$JAVA_LOG")"
    [[ -n "$secs" ]] && emit "$secs"
    ;;
  clingo-rebuilt)
    LOG="$(mktemp)"; trap 'rm -f "$LOG"' EXIT
    "$PYTHON" "$GE/clingo-model-forbid.py" "$ENCODING" "$DOM" "$SHOTS" "$MAXAS" rebuilt 2>&1 | tee "$LOG"
    secs="$(grab_seconds 'total clingo rebuilt time:' "$LOG")"
    [[ -n "$secs" ]] && emit "$secs"
    ;;
  clingo-mss)
    LOG="$(mktemp)"; trap 'rm -f "$LOG"' EXIT
    "$PYTHON" "$GE/clingo-model-forbid.py" "$ENCODING" "$DOM" "$SHOTS" "$MAXAS" mss 2>&1 | tee "$LOG"
    secs="$(grab_seconds 'total clingo MSS wall time \(incl. base setup\):' "$LOG")"
    [[ -n "$secs" ]] && emit "$secs"
    ;;
  dlv2-rebuilt)
    LOG="$(mktemp)"; trap 'rm -f "$LOG"' EXIT
    run_ext "$LOG" "$PYTHON" "$EXT/dlv2_rebuilt.py" groundexp "$ENCODING" "$DOM" "$SHOTS" "$MAXAS"
    ;;
  idlv2)
    LOG="$(mktemp)"; trap 'rm -f "$LOG"' EXIT
    run_ext "$LOG" "$PYTHON" "$EXT/idlv2_driver.py" groundexp "$ENCODING" "$DOM" "$SHOTS" "$MAXAS"
    ;;
  proasp|proasp-selforbid)
    # ProASP returns ONE model per run: only meaningful with GE_MAXAS=1 (benchmark groundexp-1as).
    # proasp          = the paper's forbid constraint as data  (:- p(X,X,X,X,X,X), forbid(X).)
    # proasp-selforbid= equivalent reformulation on sel/1       (:- sel(X), forbid(X).)
    [[ "$MAXAS" == 1 ]] || die_unsupported "proasp needs GE_MAXAS=1"
    prog="$EXT/proasp/groundexp"; [[ "$CONFIG" == proasp-selforbid ]] && prog="$EXT/proasp/groundexp-selforbid"
    LOG="$(mktemp)"; trap 'rm -f "$LOG"' EXIT
    run_ext "$LOG" $PROASP_RUNNER groundexp "$prog" "$DOM" "$SHOTS"
    ;;
  *) echo "unknown config: $CONFIG" >&2; exit 2 ;;
esac
