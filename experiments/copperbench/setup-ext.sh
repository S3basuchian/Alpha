#!/usr/bin/env bash
# Setup for the EXTENSION benchmarks (IJCAI resubmission). Run AFTER setup.sh (which builds Alpha and writes
# the paper's <bench>.instances), on the cluster head node:
#
#     bash experiments/copperbench/setup.sh
#     bash experiments/copperbench/setup-ext.sh
#
# It never touches the six original benchmarks' files. It (1) checks the external systems are installed,
# (2) expands every ext size grid into a seeded <name>.instances and generates the instance files it needs,
# (3) renders one copperbench <name>.json per ext benchmark from ext/ext.json.in.
#
# Ext benchmarks (name -> wrapper, configs, instances):
#   <bench>-nsonly     (6x) the paper's own instance lists, config alpha-nsonly only (N_s-only ablation column)
#   <bench>-plain      (6x) the paper's own instance lists, config alpha-plain only (session without
#                      previous-answer-set guidance and restarts, i.e. the session as measured for AAAI)
#   <bench>-retention  (6x) the paper's own instance lists, configs alpha-selective and alpha-closedworld
#                      (learned / completion nogoods kept under conditions instead of dropped)
#   queens             clingo's incremental n-Queens (board grows by one row and column per shot)
#   groundexp-sys      DLV2 rebuilt + Incremental-DLV2 on ground explosion (maxAS=2)
#   groundexp-1as      ground explosion at maxAS=1: Alpha/clingo re-run + ProASP (paper constraint / sel reformulation)
#   cutedge-sys        DLV2 rebuilt, Incremental-DLV2, ProASP hybrid
#   reach-sys          DLV2 rebuilt, Incremental-DLV2
#   coloring-sys       DLV2 rebuilt (Table 4 mixed edits)
#   coloring-grow-sys  DLV2 rebuilt, Incremental-DLV2, ProASP
#   gardener-sys       clingo mss-step-act, DLV2 rebuilt, Incremental-DLV2, ProASP hybrid
#   coloring-nl        N_l ablation near the 5-colouring threshold (alpha-mss / alpha-nsonly / rebuilt)
#   gardener-nl        N_l ablation on a replayed trajectory (alpha-mss / alpha-nsonly / clingo recorder)
#
# Env: same as setup.sh (PARTITION, BASE_SEED, NUM_SAMPLES, PYTHON) plus
#   EXT_BENCHES   space-separated subset of the names above (default: all)
#   EXT_TIMEOUT   copperbench wall cap for the ext jobs (default 1800)   EXT_MEM (MB, default 64000)
#   DLV2, IDLV2_CMD, PROASP_HOME  external binaries (defaults: ext/vendor/..., see paper/ijcai-server-runbook.md)
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$HERE/../.." && pwd)"
EXAMPLES="$REPO_ROOT/examples"
EXT="$HERE/ext"
PY="${PYTHON:-python3}"
PARTITION="${PARTITION:-sunnycove}"
BASE_SEED="${BASE_SEED:-42}"
NUM_SAMPLES="${NUM_SAMPLES:-10}"
EXT_TIMEOUT="${EXT_TIMEOUT:-1800}"
EXT_MEM="${EXT_MEM:-64000}"
ALL_EXT="groundexp-nsonly cutedge-nsonly reach-nsonly coloring-nsonly coloring-grow-nsonly gardener-nsonly
         groundexp-sys groundexp-1as cutedge-sys reach-sys coloring-sys coloring-grow-sys gardener-sys
         coloring-nl gardener-nl
         groundexp-plain cutedge-plain reach-plain coloring-plain coloring-grow-plain gardener-plain queens
         groundexp-retention cutedge-retention reach-retention coloring-retention coloring-grow-retention gardener-retention"
EXT_BENCHES="${EXT_BENCHES:-$ALL_EXT}"

SEEDS=(); for ((k=0; k<NUM_SAMPLES; k++)); do SEEDS+=($((BASE_SEED + k))); done
read_sizes() { grep -vE '^\s*(#|$)' "$HERE/$1.sizes"; }

# 1. External systems present? (warn only: a missing system just makes its config's jobs fail fast)
DLV2="${DLV2:-$EXT/vendor/dlv2/dlv-2.1.2-linux-x86_64}"
IDLV2_BIN="${IDLV2_CMD:-$EXT/vendor/FullIncr-LPNMR-Results/bin/incremental-dlv2}"
PROASP_HOME="${PROASP_HOME:-$EXT/vendor/ProASP}"
echo "==> external systems"
{ "$DLV2" --version 2>&1 | head -1 | sed 's/^/    dlv2: /'; } || echo "    WARNING: DLV2 not runnable at $DLV2"
[[ -x "${IDLV2_BIN%% *}" ]] && echo "    incremental-dlv2: ${IDLV2_BIN}" || echo "    WARNING: incremental-dlv2 not executable at $IDLV2_BIN"
[[ -x "$PROASP_HOME/dist/proasp" ]] && echo "    proasp: $PROASP_HOME (built)" || echo "    WARNING: ProASP not built at $PROASP_HOME (run make there)"
[[ -f "$EXAMPLES/gardener/gardener_clingo_variants.py" ]] || echo "    WARNING: examples/gardener/gardener_clingo_variants.py missing (commit it!)"

wrapper_of() {  # ext benchmark name -> wrapper script
    case "$1" in
        *-nsonly)        echo "run-${1%-nsonly}.sh" ;;
        *-plain)         echo "run-${1%-plain}.sh" ;;
        *-retention)     echo "run-${1%-retention}.sh" ;;
        queens)          echo "run-queens.sh" ;;
        groundexp-1as)   echo "run-groundexp-1as.sh" ;;
        coloring-nl)     echo "run-coloring-nl.sh" ;;
        gardener-nl)     echo "run-gardener-nl.sh" ;;
        *-sys)           echo "run-${1%-sys}.sh" ;;
    esac
}
configs_of() { case "$1" in *-nsonly) echo "nsonly.configs" ;; *-plain) echo "plain.configs" ;; *-retention) echo "retention.configs" ;; *) echo "$1.configs" ;; esac; }

gen_gardener_spec() {  # W F seed
    local f="$EXAMPLES/gardener/instances/inst-W$1-f$2-d5-s$3.spec"
    mkdir -p "$EXAMPLES/gardener/instances"
    [[ -s "$f" ]] || "$PY" "$EXAMPLES/gardener/gen_gardener_instance.py" "$1" "$2" "$3" 10 5 3 > "$f" \
        || { rm -f "$f"; echo "FATAL: gardener instance generation failed for $f" >&2; exit 1; }
}

# 2. Instance lists (+ files).
echo "==> instances (NUM_SAMPLES=$NUM_SAMPLES, seeds ${SEEDS[0]}..${SEEDS[${#SEEDS[@]}-1]})"
for b in $EXT_BENCHES; do
    inst="$HERE/$b.instances"
    case "$b" in
      queens)
        read_sizes queens > "$inst" ;;
      *-nsonly|*-plain|*-retention)
        base="${b%-nsonly}"; base="${base%-plain}"; base="${base%-retention}"
        [[ -s "$HERE/$base.instances" ]] || { echo "FATAL: $base.instances missing — run setup.sh first" >&2; exit 1; }
        cp "$HERE/$base.instances" "$inst" ;;
      groundexp-sys|groundexp-1as)
        : > "$inst"
        while read -r N SHOTS; do
            f="$EXAMPLES/groundexp/instances/dom-$N.lp"
            [[ -f "$f" ]] || "$PY" "$EXAMPLES/groundexp/gen_dom.py" "$N" > "$f"
            for s in "${SEEDS[@]}"; do echo "$N $SHOTS $s" >> "$inst"; done
        done < <(read_sizes "$b") ;;
      cutedge-sys)
        : > "$inst"
        while read -r V P; do
            for s in "${SEEDS[@]}"; do
                f="$EXAMPLES/cutedge/instances/edges-$V-$P-s$s.lp"
                if [[ ! -f "$f" ]]; then
                    "$PY" "$EXAMPLES/cutedge/gen_cutedge.py" "$V" "$P" "$s" >/dev/null
                    mv "$EXAMPLES/cutedge/instances/edges-$V-$P.lp" "$f"
                fi
                echo "$V $P $s" >> "$inst"
            done
        done < <(read_sizes "$b") ;;
      reach-sys)
        : > "$inst"
        while read -r V M SHOTS; do
            for s in "${SEEDS[@]}"; do
                f="$EXAMPLES/reach/instances/edges-rand-v$V-e$((V * M))-s$s.lp"
                [[ -f "$f" ]] || "$PY" "$EXAMPLES/reach/gen-random-graph.py" --vertices "$V" --edges "$((V * M))" --seed "$s" > "$f"
                echo "$V $M $SHOTS $s" >> "$inst"
            done
        done < <(read_sizes "$b") ;;
      coloring-sys)
        : > "$inst"
        while read -r V E; do for s in "${SEEDS[@]}"; do echo "$V $E $s" >> "$inst"; done; done < <(read_sizes "$b") ;;
      coloring-grow-sys)
        : > "$inst"
        while read -r V E SHOTS; do for s in "${SEEDS[@]}"; do echo "$V $E $SHOTS $s" >> "$inst"; done; done < <(read_sizes "$b") ;;
      coloring-nl)
        : > "$inst"
        while read -r V E SHOTS CAP; do for s in "${SEEDS[@]}"; do echo "$V $E $SHOTS $CAP $s" >> "$inst"; done; done < <(read_sizes "$b") ;;
      gardener-sys|gardener-nl)
        : > "$inst"
        while read -r W H F SHOTS; do
            for s in "${SEEDS[@]}"; do gen_gardener_spec "$W" "$F" "$s"; echo "$W $H $F $SHOTS $s" >> "$inst"; done
        done < <(read_sizes "$b") ;;
      *) echo "FATAL: unknown ext benchmark $b" >&2; exit 1 ;;
    esac
    echo "    $b.instances: $(wc -l < "$inst") lines x $(grep -c . "$HERE/$(configs_of "$b")") configs"
done

# 3. copperbench JSON configs.
echo "==> rendering ext copperbench configs (partition=$PARTITION, timeout=$EXT_TIMEOUT s, mem=$EXT_MEM MB)"
for b in $EXT_BENCHES; do
    sed -e "s#__REPO_ROOT__#$REPO_ROOT#g" -e "s#__PARTITION__#$PARTITION#g" \
        -e "s#__NAME__#$b#g" -e "s#__WRAPPER__#$(wrapper_of "$b")#g" -e "s#__CONFIGS__#$(configs_of "$b")#g" \
        -e "s#__TIMEOUT__#$EXT_TIMEOUT#g" -e "s#__MEM__#$EXT_MEM#g" \
        "$EXT/ext.json.in" > "$HERE/$b.json"
done
chmod +x "$HERE"/wrappers/run-*.sh 2>/dev/null || true
echo "==> done. Submit with:  EXT_BENCHES=\"...\" bash experiments/copperbench/run-ext.sh"
