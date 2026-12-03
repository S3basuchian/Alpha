#!/usr/bin/env bash
# One command for every NEW experiment of the IJCAI resubmission. Run on the cluster head node:
#
#     RUN_DIR=$HOME/ijcai-run-2026-12 bash experiments/copperbench/run-ijcai.sh
#
# It submits
#   - the N_s-only ablation column for the six paper benchmarks        (<bench>-nsonly)
#   - the colouring rows where learned nogoods make a difference       (coloring-nl)
#   - the comparison with DLV2, Incremental-DLV2, ProASP and the step-wise clingo multi-shot Gardener encoding
#     (groundexp-sys, groundexp-1as, cutedge-sys, reach-sys, coloring-sys, coloring-grow-sys, gardener-sys)
# and deliberately NOT gardener-nl (the Gardener learned-nogood ablation was dropped).
#
# Steps: check the three external systems, build + generate the paper's instance lists (setup.sh), generate
# the extension instances and job configs (setup-ext.sh), then submit everything (run-ext.sh).
#
# Env (all optional):
#   RUN_DIR          where the output trees go (default: repo root). Use one fresh directory.
#   WITH_ORIGINAL=1  first re-run the six ORIGINAL benchmarks too (run-all.sh). This DELETES their output trees
#                    in RUN_DIR. Needed once, because the soundness fix changed the solver.
#   SMOKE=1          run ext/smoke-test.sh on a compute node first (about 10 minutes) and stop if it fails
#   FRESH=1          replace extension output trees that already exist in RUN_DIR (default: refuse)
#   PARTITION, NUM_SAMPLES, BASE_SEED, PYTHON, EXT_TIMEOUT, EXT_MEM, DLV2, IDLV2_CMD, PROASP_HOME
#                    passed through to setup.sh / setup-ext.sh
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$HERE/../.." && pwd)"
export RUN_DIR="${RUN_DIR:-$REPO_ROOT}"
PARTITION="${PARTITION:-sunnycove}"
export EXT_BENCHES="groundexp-nsonly cutedge-nsonly reach-nsonly coloring-nsonly coloring-grow-nsonly gardener-nsonly
                    coloring-nl
                    groundexp-plain cutedge-plain reach-plain coloring-plain coloring-grow-plain gardener-plain queens
                    groundexp-retention cutedge-retention reach-retention coloring-retention coloring-grow-retention gardener-retention
                    groundexp-sys groundexp-1as cutedge-sys reach-sys coloring-sys coloring-grow-sys gardener-sys"

command -v copperbench >/dev/null 2>&1 || { echo "ERROR: copperbench not on PATH" >&2; exit 1; }

# 1. The external systems must be there: a missing one would only show up as hundreds of failed jobs.
EXT="$HERE/ext"
DLV2_BIN="${DLV2:-$EXT/vendor/dlv2/dlv-2.1.2-linux-x86_64}"
IDLV2_BIN="${IDLV2_CMD:-$EXT/vendor/FullIncr-LPNMR-Results/bin/incremental-dlv2}"
PROASP_DIR="${PROASP_HOME:-$EXT/vendor/ProASP}"
missing=0
[[ -x "$DLV2_BIN" ]] || { echo "ERROR: DLV2 not found at $DLV2_BIN" >&2; missing=1; }
[[ -x "${IDLV2_BIN%% *}" ]] || { echo "ERROR: Incremental-DLV2 not found at $IDLV2_BIN" >&2; missing=1; }
[[ -x "$PROASP_DIR/dist/proasp" ]] || { echo "ERROR: ProASP not built at $PROASP_DIR" >&2; missing=1; }
[[ "$missing" == 0 ]] || exit 1

# 2. Refuse early if extension results are already there (run-ext.sh would stop half-way otherwise).
if [[ "${FRESH:-0}" != 1 ]]; then
    for b in $EXT_BENCHES; do
        [[ ! -e "$RUN_DIR/$b" ]] || { echo "ERROR: $RUN_DIR/$b exists (FRESH=1 to replace, or use a new RUN_DIR)" >&2; exit 1; }
    done
fi

# 3. Build, the paper's instance lists, and (optionally) the six original benchmarks.
if [[ "${WITH_ORIGINAL:-0}" == 1 ]]; then
    echo "==> [1/4] original six benchmarks (run-all.sh: builds, generates, submits)"
    bash "$HERE/run-all.sh"
else
    echo "==> [1/4] build + paper instance lists (setup.sh)"
    bash "$HERE/setup.sh"
fi

echo "==> [2/4] extension instances + job configs (setup-ext.sh)"
bash "$HERE/setup-ext.sh"

if [[ "${SMOKE:-0}" == 1 ]]; then
    echo "==> [3/4] smoke test on a $PARTITION node"
    srun -p "$PARTITION" --exclusive -t 60 bash "$EXT/smoke-test.sh"
else
    echo "==> [3/4] smoke test skipped (SMOKE=1 to run it first)"
fi

echo "==> [4/4] submitting the extension (run-ext.sh)"
bash "$HERE/run-ext.sh"

echo
echo "All new IJCAI experiments are submitted. When the queue is empty:"
echo "    python3 $HERE/postprocess/collect.py --results-dir \"$RUN_DIR\" --summary > \"$RUN_DIR/summary.txt\""
echo "    tar czf \$HOME/ijcai-results-\$(date +%F).tgz -C \"$RUN_DIR\" ."
