#!/usr/bin/env bash
# Ground explosion, MODEL-DEPENDENT forbid-all — copperbench wrapper.
# Each shot: enumerate up to maxAS answer sets, block ALL selected elements found (:- p(i,...,i).),
# re-solve. Own sequence per solver (like cutedge): every column drives its own forbid stream.
# copperbench passes, positionally:  $1 config   $2 domSize   $3 shots   $4 maxAS   $5 seed
# (the paper's table uses maxAS=2; the maxAS=1 rows exist for ProASP, which prints one model per run)
set -u
source "$(cd "$(dirname "$0")" && pwd)/_common.sh"

CONFIG="${1:?config token required}"
resolve_config
N="${2:?domain size required}"
SHOTS="${3:?shot count required}"
MAXAS="${4:?maxAS required}"
SEED="${5:?sample seed required}"
announce groundexp "$N-$SHOTS-as$MAXAS-s$SEED"

GE="$EXAMPLES/groundexp"
ENCODING="$GE/encoding.lp"
# maxAS=1: require a selection (encoding-select1.lp), else the empty answer set can come first and stop the run
[[ "$MAXAS" == 1 ]] && ENCODING="$GE/encoding-select1.lp"
DOM="$GE/instances/dom-$N.lp"
MAIN="IncrementalGroundExpModelForbidBenchmark"
[[ -f "$DOM" ]] || { mkdir -p "$GE/instances"; "$PYTHON" "$GE/gen_dom.py" "$N" > "$DOM"; }

# forbid-all is deterministic; the sample SEED is only a timing repetition (the instance is fixed).
case "$CONFIG" in
  alpha-mss|alpha-rebuilt|alpha-nsonly)
    m=mss; label="total mss:"; abl=""
    [[ "$CONFIG" == alpha-rebuilt ]] && { m=rebuilt; label="total rebuilt:"; }
    [[ "$CONFIG" == alpha-nsonly ]] && abl="$NSONLY_FLAG"
    abl="$abl -Dge.perShot=true"   # per-shot lines on stderr: an early stop on an empty selection stays visible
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
    # ProASP returns ONE model per run: only meaningful at maxAS=1 (the matrix runs it on those rows only).
    # proasp          = the paper's forbid constraint as data  (:- p(X,X,X,X,X,X), forbid(X).)
    # proasp-selforbid= equivalent reformulation on sel/1       (:- sel(X), forbid(X).)
    [[ "$MAXAS" == 1 ]] || die_unsupported "proasp needs maxAS=1"
    prog="$EXT/proasp/groundexp"; [[ "$CONFIG" == proasp-selforbid ]] && prog="$EXT/proasp/groundexp-selforbid"
    LOG="$(mktemp)"; trap 'rm -f "$LOG"' EXIT
    run_ext "$LOG" $PROASP_RUNNER groundexp "$prog" "$DOM" "$SHOTS"
    ;;
  *) echo "unknown config: $CONFIG" >&2; exit 2 ;;
esac
