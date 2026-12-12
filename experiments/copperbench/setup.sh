#!/usr/bin/env bash
# Setup for the whole benchmark matrix (run.sh calls it; run it alone to inspect what would be submitted).
#
#     bash experiments/copperbench/setup.sh
#
# 1. builds the standalone Alpha classpath (installDist),
# 2. expands each domain's committed <domain>.sizes into seeded instance rows and pre-generates every instance
#    file deterministically (so parallel SLURM jobs never race to create one),
# 3. reads the `matrix` file (domain -> configurations, optional row filters) and renders one copperbench job per
#    (domain, row filter) group: <job>.configs, <job>.instances, <job>.json (from job.json.in). A job without a
#    filter is named after its domain; a filtered one <domain>.c<col>-<value> (e.g. groundexp.c3-1).
#
# Every wrapper announces the DOMAIN as its benchmark, so collect.py joins the split jobs back together.
#
# Env (all optional):
#   DOMAINS       space-separated subset of the matrix domains (default: all)
#   CONFIGS       space-separated subset of the configurations (default: every one the matrix lists); a matrix
#                 cell outside it is skipped, e.g. CONFIGS="alpha-rebuilt alpha-nsonly alpha-selective
#                 alpha-completion alpha-mss" reruns only the Alpha columns after a code change
#   BASE_SEED     first seed (default 42); sample k uses seed BASE_SEED+k
#   NUM_SAMPLES   random instances per size row (default 10; queens is deterministic and runs once per row)
#   PARTITION     SLURM partition (default sunnycove)
#   JOB_TIMEOUT   copperbench wall cap per run in seconds (default 1800)   JOB_MEM  memory cap in MB (default 64000)
#   PYTHON        python interpreter (default python3)
#
# What the seed varies, per domain:
#   groundexp        nothing (dom(1..N) is fixed, forbid-all is deterministic): timing repetition only
#   cutedge          the random graph; each solver drives its own cut sequence on it
#   reach            the random directed graph (which edges arrive)
#   coloring*        base graph + edit stream, generated inside the Java driver from (V,E,seed); the other systems
#                    replay Alpha's per-shot program dumps, so all of them solve the identical states
#   gardener         the garden (walls, frogs); each solver drives its own walk
#   hamilton         the graph (planted Hamiltonian cycle + random edges)
#   staffing         everything: conflict graph, leads, unavailability, acquaintance graph H, the rotation stream
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$HERE/../.." && pwd)"
EXAMPLES="$REPO_ROOT/examples"
PY="${PYTHON:-python3}"
PARTITION="${PARTITION:-sunnycove}"
BASE_SEED="${BASE_SEED:-42}"
NUM_SAMPLES="${NUM_SAMPLES:-10}"
JOB_TIMEOUT="${JOB_TIMEOUT:-1800}"
JOB_MEM="${JOB_MEM:-64000}"

source "$HERE/matrix.sh"
ALL_DOMAINS="$(matrix_domains)"
DOMAINS="${DOMAINS:-$ALL_DOMAINS}"
for d in $DOMAINS; do
    [[ " $ALL_DOMAINS " == *" $d "* ]] || { echo "ERROR: unknown domain $d (matrix has: $ALL_DOMAINS)" >&2; exit 1; }
done

if [[ -n "${CONFIGS:-}" ]]; then
    for c in $CONFIGS; do
        found=0; for d in $DOMAINS; do for m in $(matrix_configs "$d"); do [[ "${m%@*}" == "$c" ]] && found=1; done; done
        [[ "$found" == 1 ]] || { echo "ERROR: configuration $c is not in the matrix for domains: $DOMAINS" >&2; exit 1; }
    done
fi

SEEDS=(); for ((k=0; k<NUM_SAMPLES; k++)); do SEEDS+=($((BASE_SEED + k))); done
read_sizes() { grep -vE '^\s*(#|$)' "$HERE/$1.sizes"; }

echo "==> repo root: $REPO_ROOT"
echo "==> domains: $DOMAINS"
echo "==> configurations: ${CONFIGS:-all in the matrix}"
echo "==> seeds ${SEEDS[0]}..${SEEDS[${#SEEDS[@]}-1]} ($NUM_SAMPLES per size row)"

# 1. Build.
echo "==> building alpha-cli-app (installDist) ..."
( cd "$REPO_ROOT" && ./gradlew --quiet :alpha-cli-app:installDist )
[[ -d "$REPO_ROOT/alpha-cli-app/build/install/alpha-cli-app/lib" ]] || { echo "ERROR: installDist produced no lib/" >&2; exit 1; }

# 2. Instance rows (= size row + seed) and instance files, per domain, into $TMP_ROWS/<domain>.
TMP_ROWS="$(mktemp -d)"; trap 'rm -rf "$TMP_ROWS"' EXIT
gen_rows() {  # gen_rows <domain>: print the instance rows, creating the files they need
    local d="$1" s f
    case "$d" in
      groundexp)          # <N> <shots> <maxAS> <seed>
        mkdir -p "$EXAMPLES/groundexp/instances"
        while read -r N SHOTS MAXAS; do
            f="$EXAMPLES/groundexp/instances/dom-$N.lp"
            [[ -s "$f" ]] || "$PY" "$EXAMPLES/groundexp/gen_dom.py" "$N" > "$f"
            for s in "${SEEDS[@]}"; do echo "$N $SHOTS $MAXAS $s"; done
        done < <(read_sizes groundexp) ;;
      cutedge)            # <V> <pct> <seed>
        mkdir -p "$EXAMPLES/cutedge/instances"
        while read -r V P; do
            for s in "${SEEDS[@]}"; do
                f="$EXAMPLES/cutedge/instances/edges-$V-$P-s$s.lp"
                if [[ ! -s "$f" ]]; then   # gen_cutedge.py writes a fixed name: rename to the seeded one
                    "$PY" "$EXAMPLES/cutedge/gen_cutedge.py" "$V" "$P" "$s" >/dev/null
                    mv "$EXAMPLES/cutedge/instances/edges-$V-$P.lp" "$f"
                fi
                echo "$V $P $s"
            done
        done < <(read_sizes cutedge) ;;
      reach)              # <V> <Emult> <shots> <seed>
        mkdir -p "$EXAMPLES/reach/instances"
        while read -r V M SHOTS; do
            for s in "${SEEDS[@]}"; do
                f="$EXAMPLES/reach/instances/edges-rand-v$V-e$((V * M))-s$s.lp"
                [[ -s "$f" ]] || "$PY" "$EXAMPLES/reach/gen-random-graph.py" --vertices "$V" --edges "$((V * M))" --seed "$s" > "$f"
                echo "$V $M $SHOTS $s"
            done
        done < <(read_sizes reach) ;;
      coloring|coloring-grow)   # size row + <seed>; the Java driver generates the graph
        while read -r row; do for s in "${SEEDS[@]}"; do echo "$row $s"; done; done < <(read_sizes "$d") ;;
      gardener)           # <W> <h> <frogs> <shots> <seed>
        mkdir -p "$EXAMPLES/gardener/instances"
        while read -r W H F SHOTS; do
            for s in "${SEEDS[@]}"; do
                f="$EXAMPLES/gardener/instances/inst-W$W-f$F-d5-s$s.spec"
                # -s, not -f: a failed generation must not leave an empty file that later passes the wrapper's check
                [[ -s "$f" ]] || "$PY" "$EXAMPLES/gardener/gen_gardener_instance.py" "$W" "$F" "$s" 10 5 3 > "$f" \
                    || { rm -f "$f"; echo "FATAL: gardener instance generation failed for $f" >&2; exit 1; }
                echo "$W $H $F $SHOTS $s"
            done
        done < <(read_sizes gardener) ;;
      hamilton)           # <n> <m> <seed>
        mkdir -p "$EXAMPLES/hamilton/instances"
        while read -r N M; do
            for s in "${SEEDS[@]}"; do
                f="$EXAMPLES/hamilton/instances/hc-n$N-m$M-s$s.lp"
                [[ -s "$f" ]] || "$PY" "$EXAMPLES/hamilton/gen_hc.py" "$N" "$M" "$s" > "$f"
                echo "$N $M $s"
            done
        done < <(read_sizes hamilton) ;;
      staffing)           # <P> <seed>: one shot-file directory per instance
        mkdir -p "$EXAMPLES/staffing/instances"
        while read -r P; do
            for s in "${SEEDS[@]}"; do
                f="$EXAMPLES/staffing/instances/p$P-s$s"
                [[ -s "$f/shot-20.add.lp" ]] || "$PY" "$EXAMPLES/staffing/gen_staffing.py" "$P" "$s" "$f" \
                    || { rm -rf "$f"; echo "FATAL: staffing instance generation failed for $f" >&2; exit 1; }
                echo "$P $s"
            done
        done < <(read_sizes staffing) ;;
      queens)             # <lo> <hi>: deterministic, one run per row
        read_sizes queens ;;
      *) echo "FATAL: no instance generator for domain $d" >&2; exit 1 ;;
    esac
}
echo "==> instances"
for d in $DOMAINS; do
    gen_rows "$d" > "$TMP_ROWS/$d"
    echo "    $d: $(wc -l < "$TMP_ROWS/$d" | tr -d ' ') instance rows"
done

# 3. Matrix -> jobs.
rm -f "$HERE"/*.configs "$HERE"/*.instances "$HERE"/*.json   # stale jobs of an earlier setup
echo "==> jobs (timeout ${JOB_TIMEOUT}s, mem ${JOB_MEM} MB, partition $PARTITION)"
JOBS=""; total=0
for d in $DOMAINS; do
    cfgs="$(matrix_configs "$d")"
    if [[ -n "${CONFIGS:-}" ]]; then
        cfgs="$(for c in $cfgs; do if [[ " $CONFIGS " == *" ${c%@*} "* ]]; then echo "$c"; fi; done | tr '\n' ' ')"
        [[ -n "${cfgs// /}" ]] || continue
    fi
    filters="$(for c in $cfgs; do [[ "$c" == *@* ]] && echo "${c#*@}" || echo "-"; done | sort -u)"
    for flt in $filters; do
        if [[ "$flt" == "-" ]]; then
            job="$d"
            for c in $cfgs; do [[ "$c" == *@* ]] || echo "$c"; done > "$HERE/$job.configs"
            cp "$TMP_ROWS/$d" "$HERE/$job.instances"
        else
            col="${flt%%=*}"; val="${flt#*=}"; job="$d.c$col-$val"
            for c in $cfgs; do [[ "$c" == *"@$flt" ]] && echo "${c%@*}"; done > "$HERE/$job.configs"
            awk -v c="$col" -v v="$val" '$c == v' "$TMP_ROWS/$d" > "$HERE/$job.instances"
        fi
        sed -e "s#__REPO_ROOT__#$REPO_ROOT#g" -e "s#__PARTITION__#$PARTITION#g" -e "s#__NAME__#$job#g" \
            -e "s#__WRAPPER__#run-$d.sh#g" -e "s#__CONFIGS__#$job.configs#g" \
            -e "s#__TIMEOUT__#$JOB_TIMEOUT#g" -e "s#__MEM__#$JOB_MEM#g" "$HERE/job.json.in" > "$HERE/$job.json"
        nc=$(grep -c . "$HERE/$job.configs"); ni=$(grep -c . "$HERE/$job.instances")
        printf "    %-22s %3d configs x %4d instances = %5d runs   (%s)\n" "$job" "$nc" "$ni" $((nc * ni)) \
            "$(tr '\n' ' ' < "$HERE/$job.configs")"
        total=$((total + nc * ni)); JOBS="$JOBS $job"
    done
done
echo "$JOBS" | tr ' ' '\n' | grep . > "$HERE/jobs.list"
chmod +x "$HERE"/wrappers/run-*.sh 2>/dev/null || true
echo "==> $total runs in $(grep -c . "$HERE/jobs.list") copperbench jobs (listed in jobs.list)"
