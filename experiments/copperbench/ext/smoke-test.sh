#!/usr/bin/env bash
# Smoke test of the WHOLE benchmark matrix on tiny instances, without copperbench/SLURM: every (domain, configuration)
# cell of experiments/copperbench/matrix runs once through its wrapper. Writes a copperbench-like tree
# <OUT>/<domain>/<config>/<instance>/run1/stdout.log and runs collect.py on it, so the wrappers AND the postprocessor
# are exercised end to end. Each line prints PASS (RESULT_SECONDS present) or FAIL.
#
#   bash experiments/copperbench/ext/smoke-test.sh [OUT]          (default OUT=ext/tmp/smoke)
#
# Env: DOMAINS (subset), SKIP_PROASP=1 (skip the ProASP cells; each compiles for about 30 s natively).
# On a Mac set the external commands first, e.g.
#   DLV2=$PWD/experiments/copperbench/ext/vendor/dlv2/dlv-2.1.2-arm64
#   IDLV2_CMD="bash $PWD/experiments/copperbench/ext/idlv2-docker.sh"
#   PROASP_RUNNER="bash $PWD/experiments/copperbench/ext/proasp-docker.sh"
#   TMPDIR=$PWD/experiments/copperbench/ext/tmp   (temp dirs must be visible inside the containers)
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CB="$(cd "$HERE/.." && pwd)"
REPO_ROOT="$(cd "$CB/../.." && pwd)"
W="$CB/wrappers"
OUT="${1:-$HERE/tmp/smoke}"
rm -rf "$OUT"; mkdir -p "$OUT"
export EXT_TMPDIR="${EXT_TMPDIR:-$HERE/tmp}"
mkdir -p "$EXT_TMPDIR"
PY="${PYTHON:-python3}"
source "$CB/matrix.sh"
DOMAINS="${DOMAINS:-$(matrix_domains)}"
fails=0; passes=0

# tiny instance files
mkdir -p "$REPO_ROOT/examples/groundexp/instances" "$REPO_ROOT/examples/cutedge/instances" \
         "$REPO_ROOT/examples/hamilton/instances" "$REPO_ROOT/examples/gardener/instances"
"$PY" "$REPO_ROOT/examples/groundexp/gen_dom.py" 8 > "$REPO_ROOT/examples/groundexp/instances/dom-8.lp"
if [[ ! -f "$REPO_ROOT/examples/cutedge/instances/edges-100-3-s42.lp" ]]; then
    "$PY" "$REPO_ROOT/examples/cutedge/gen_cutedge.py" 100 3 42 >/dev/null
    mv "$REPO_ROOT/examples/cutedge/instances/edges-100-3.lp" "$REPO_ROOT/examples/cutedge/instances/edges-100-3-s42.lp"
fi
[[ -s "$REPO_ROOT/examples/staffing/instances/p4-s42/shot-20.add.lp" ]] || "$PY" "$REPO_ROOT/examples/staffing/gen_staffing.py" 4 42 "$REPO_ROOT/examples/staffing/instances/p4-s42"
"$PY" "$REPO_ROOT/examples/hamilton/gen_hc.py" 16 26 42 > "$REPO_ROOT/examples/hamilton/instances/hc-n16-m26-s42.lp"
f="$REPO_ROOT/examples/gardener/instances/inst-W30-f2-d5-s42.spec"
[[ -s "$f" ]] || "$PY" "$REPO_ROOT/examples/gardener/gen_gardener_instance.py" 30 2 42 10 5 3 > "$f"

# tiny_rows <domain>: one or more tiny instance rows (the size row + seed, as setup.sh writes them)
tiny_rows() {
    case "$1" in
        groundexp)       echo "8 3 2 42"; echo "8 3 1 42" ;;
        cutedge)         echo "100 3 42" ;;
        reach)           echo "1000 4 3 42" ;;
        coloring)        echo "30 120 42" ;;
        coloring-grow)   echo "30 120 3 42" ;;
        staffing)        echo "4 42" ;;
        gardener)        echo "30 4 2 3 42" ;;
        hamilton)        echo "16 26 42" ;;
        queens)          echo "4 8" ;;
        *) echo "no tiny instance for domain $1" >&2; return 1 ;;
    esac
}

t() {  # t <domain> <config> <args...>
    local dom="$1" cfg="$2"; shift 2
    local d="$OUT/$dom/$cfg/$(echo "$*" | tr ' ' '-')/run1"
    mkdir -p "$d"
    local t0=$SECONDS
    SHOTS="${SMOKE_SHOTS:-}" bash "$W/run-$dom.sh" "$cfg" "$@" > "$d/stdout.log" 2>&1
    if grep -q '^RESULT_SECONDS=' "$d/stdout.log"; then
        echo "PASS  $dom $cfg $*  ($(grep '^RESULT_SECONDS=' "$d/stdout.log" | cut -d= -f2)s, wall $((SECONDS - t0))s)"
        passes=$((passes + 1))
    else
        echo "FAIL  $dom $cfg $*  (see $d/stdout.log)"; tail -3 "$d/stdout.log" | sed 's/^/        /'; fails=$((fails + 1))
    fi
}

for dom in $DOMAINS; do
    # cutedge and coloring take their shot count from SHOTS (paper: 10 / 20); keep the smoke run short
    case "$dom" in cutedge) SMOKE_SHOTS=3 ;; coloring) SMOKE_SHOTS=4 ;; *) SMOKE_SHOTS="" ;; esac
    for c in $(matrix_configs "$dom"); do
        cfg="${c%@*}"
        [[ "$cfg" == proasp* && "${SKIP_PROASP:-0}" == 1 ]] && continue
        while read -r row; do
            if [[ "$c" == *@* ]]; then   # row filter col=value
                flt="${c#*@}"; col="${flt%%=*}"; val="${flt#*=}"
                [[ "$(echo "$row" | awk -v c="$col" '{print $c}')" == "$val" ]] || continue
            fi
            # shellcheck disable=SC2086
            t "$dom" "$cfg" $row
        done < <(tiny_rows "$dom")
    done
done

echo "==> collect.py on the smoke tree"
"$PY" "$CB/postprocess/collect.py" --results-dir "$OUT" > "$OUT/collect.out" 2> "$OUT/collect.err" \
    || { echo "collect.py FAILED:"; tail -5 "$OUT/collect.err"; fails=$((fails + 1)); }
grep -E 'ALARM|answer counts' "$OUT/collect.out" "$OUT/collect.err" | sed 's/^[^:]*://'
grep -q ALARM "$OUT/collect.err" && fails=$((fails + 1))
echo "==> $passes passed, $fails failure(s)"
exit $fails
