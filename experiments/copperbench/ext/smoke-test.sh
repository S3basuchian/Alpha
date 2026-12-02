#!/usr/bin/env bash
# Smoke test of every EXT config on tiny instances, without copperbench/SLURM. Writes a copperbench-like tree
# <OUT>/<bench>/<config>/<instance>/run1/stdout.log and runs collect.py on it, so the wrappers AND the
# postprocessor are exercised end to end. Each line prints PASS (RESULT_SECONDS present) or FAIL.
#
#   bash experiments/copperbench/ext/smoke-test.sh [OUT]          (default OUT=ext/tmp/smoke)
#
# On a Mac set the external commands first, e.g.
#   DLV2=$PWD/experiments/copperbench/ext/vendor/dlv2/dlv-2.1.2-arm64
#   IDLV2_CMD="bash $PWD/experiments/copperbench/ext/idlv2-docker.sh"
#   PROASP_RUNNER="bash $PWD/experiments/copperbench/ext/proasp-docker.sh"
#   TMPDIR=$PWD/experiments/copperbench/ext/tmp   (temp dirs must be visible inside the containers)
# SKIP_PROASP=1 skips the ProASP configs (each compiles for ~1 min).
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CB="$(cd "$HERE/.." && pwd)"
REPO_ROOT="$(cd "$CB/../.." && pwd)"
W="$CB/wrappers"
OUT="${1:-$HERE/tmp/smoke}"
rm -rf "$OUT"; mkdir -p "$OUT"
export EXT_TMPDIR="${EXT_TMPDIR:-$HERE/tmp}"
PY="${PYTHON:-python3}"
fails=0

# tiny instance files
"$PY" "$REPO_ROOT/examples/groundexp/gen_dom.py" 8 > "$REPO_ROOT/examples/groundexp/instances/dom-8.lp"
if [[ ! -f "$REPO_ROOT/examples/cutedge/instances/edges-100-3-s42.lp" ]]; then
    "$PY" "$REPO_ROOT/examples/cutedge/gen_cutedge.py" 100 3 42 >/dev/null
    mv "$REPO_ROOT/examples/cutedge/instances/edges-100-3.lp" "$REPO_ROOT/examples/cutedge/instances/edges-100-3-s42.lp"
fi
f="$REPO_ROOT/examples/gardener/instances/inst-W30-f2-d5-s42.spec"
[[ -s "$f" ]] || "$PY" "$REPO_ROOT/examples/gardener/gen_gardener_instance.py" 30 2 42 10 5 3 > "$f"

t() {  # t <benchdir> <wrapper> <config> <args...>
    local bench="$1" wr="$2" cfg="$3"; shift 3
    local d="$OUT/$bench/$cfg/$(echo "$*" | tr ' ' '-')/run1"
    mkdir -p "$d"
    local t0=$SECONDS
    bash "$W/$wr" "$cfg" "$@" > "$d/stdout.log" 2>&1
    if grep -q '^RESULT_SECONDS=' "$d/stdout.log"; then
        echo "PASS  $bench $cfg $*  ($(grep '^RESULT_SECONDS=' "$d/stdout.log" | cut -d= -f2)s, wall $((SECONDS - t0))s)"
    else
        echo "FAIL  $bench $cfg $*  (see $d/stdout.log)"; tail -3 "$d/stdout.log" | sed 's/^/        /'; fails=$((fails + 1))
    fi
}

t groundexp-nsonly run-groundexp.sh alpha-nsonly 8 3 42
t groundexp-sys run-groundexp.sh dlv2-rebuilt 8 3 42
t groundexp-sys run-groundexp.sh idlv2 8 3 42
SHOTS=3 t cutedge-nsonly run-cutedge.sh alpha-nsonly 100 3 42
SHOTS=3 t cutedge-sys run-cutedge.sh dlv2-rebuilt 100 3 42
SHOTS=3 t cutedge-sys run-cutedge.sh idlv2 100 3 42
t reach-nsonly run-reach.sh alpha-nsonly 1000 4 3 42
t reach-sys run-reach.sh dlv2-rebuilt 1000 4 3 42
t reach-sys run-reach.sh idlv2 1000 4 3 42
SHOTS=4 t coloring-nsonly run-coloring.sh alpha-nsonly 30 120 42
SHOTS=4 t coloring-sys run-coloring.sh dlv2-rebuilt 30 120 42
t coloring-grow-nsonly run-coloring-grow.sh alpha-nsonly 30 120 3 42
t coloring-grow-sys run-coloring-grow.sh dlv2-rebuilt 30 120 3 42
t coloring-grow-sys run-coloring-grow.sh idlv2 30 120 3 42
t gardener-nsonly run-gardener.sh alpha-nsonly 30 4 2 3 42
t gardener-sys run-gardener.sh clingo-mss-step-act 30 4 2 3 42
t gardener-sys run-gardener.sh dlv2-rebuilt 30 4 2 3 42
t gardener-sys run-gardener.sh idlv2 30 4 2 3 42
for c in alpha-mss alpha-nsonly alpha-rebuilt clingo-rebuilt; do t coloring-nl run-coloring-nl.sh "$c" 30 120 3 10 42; done
for c in alpha-mss alpha-nsonly clingo-rebuilt; do t gardener-nl run-gardener-nl.sh "$c" 30 4 2 3 42; done
if [[ "${SKIP_PROASP:-0}" != 1 ]]; then
    t groundexp-1as run-groundexp-1as.sh proasp 8 3 42
    t groundexp-1as run-groundexp-1as.sh proasp-selforbid 8 3 42
    t groundexp-1as run-groundexp-1as.sh alpha-mss 8 3 42
    SHOTS=3 t cutedge-sys run-cutedge.sh proasp 100 3 42
    t coloring-grow-sys run-coloring-grow.sh proasp 30 120 3 42
    t gardener-sys run-gardener.sh proasp 30 4 2 3 42
fi

echo "==> collect.py on the smoke tree"
"$PY" "$CB/postprocess/collect.py" --results-dir "$OUT" --summary groundexp >/dev/null 2>"$OUT/collect.err" || fails=$((fails + 1))
cat "$OUT/results_summary.csv" | column -t -s, | head -60
echo "==> $fails failure(s)"
exit $fails
