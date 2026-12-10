#!/usr/bin/env bash
# THE one command for the experiments. On the cluster head node:
#
#     RUN_DIR=$HOME/run-2026-12 SMOKE=1 bash experiments/copperbench/run.sh
#
# It runs the whole benchmark matrix (file `matrix`): every domain
#     groundexp cutedge reach coloring coloring-grow gardener hamilton staffing queens
# with every configuration
#     alpha-rebuilt, the retention ladder alpha-nsonly / -dropall / -selective / -completion / -mss (= AlphaInc),
#     clingo-rebuilt, clingo-mss, dlv2-rebuilt, idlv2 (Incremental-DLV2), proasp
# (plus the two domain-specific encodings proasp-selforbid and clingo-mss-step-act; the one gap is ProASP on the
# maxAS=2 rows of groundexp, see the matrix).
#
# Steps: check the external systems, setup.sh (build, instances, one copperbench job per matrix group), optional
# smoke test on a compute node, then generate and submit every job.
#
# Env (all optional):
#   RUN_DIR      where the output trees go (default: repo root). Use one fresh directory per run.
#   FRESH=1      replace output trees that already exist in RUN_DIR (default: refuse before submitting anything)
#   DOMAINS      subset of the matrix domains (default for now: staffing only)
#   SMOKE=1      run ext/smoke-test.sh on a compute node first (about 15 minutes) and stop if it fails
#   PARTITION, NUM_SAMPLES, BASE_SEED, JOB_TIMEOUT, JOB_MEM, PYTHON   passed to setup.sh
#   DLV2, IDLV2_CMD, PROASP_HOME   the external systems (defaults: the vendored copies under ext/vendor)
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$HERE/../.." && pwd)"
export RUN_DIR="${RUN_DIR:-$REPO_ROOT}"
# Staffing-only run (2026-12): DOMAINS defaults to the new domain. Set DOMAINS="..." to run others.
export DOMAINS="${DOMAINS:-staffing}"
export PARTITION="${PARTITION:-sunnycove}"
EXT="$HERE/ext"

command -v copperbench >/dev/null 2>&1 || { echo "ERROR: copperbench not on PATH" >&2; exit 1; }

# 1. The external systems must be there: a missing one would only show up as hundreds of failed jobs.
DLV2_BIN="${DLV2:-$EXT/vendor/dlv2/dlv-2.1.2-linux-x86_64}"
IDLV2_BIN="${IDLV2_CMD:-$EXT/vendor/FullIncr-LPNMR-Results/bin/incremental-dlv2}"
PROASP_DIR="${PROASP_HOME:-$EXT/vendor/ProASP}"
missing=0
[[ -x "$DLV2_BIN" ]] || { echo "ERROR: DLV2 not found at $DLV2_BIN" >&2; missing=1; }
[[ -x "${IDLV2_BIN%% *}" ]] || { echo "ERROR: Incremental-DLV2 not found at $IDLV2_BIN" >&2; missing=1; }
[[ -x "$PROASP_DIR/dist/proasp" ]] || { echo "ERROR: ProASP not built at $PROASP_DIR (run make there)" >&2; missing=1; }
command -v "${CLINGO:-clingo}" >/dev/null 2>&1 || { echo "ERROR: clingo not on PATH" >&2; missing=1; }
"${PYTHON:-python3}" -c 'import clingo' 2>/dev/null || { echo "ERROR: python module clingo missing" >&2; missing=1; }
[[ "$missing" == 0 ]] || exit 1

# 2. Build, instances, jobs.
echo "==> [1/3] setup.sh"
bash "$HERE/setup.sh"
JOBS="$(cat "$HERE/jobs.list")"

# 3. Refuse early if results are already there.
if [[ "${FRESH:-0}" != 1 ]]; then
    for j in $JOBS; do
        [[ ! -e "$RUN_DIR/$j" ]] || { echo "ERROR: $RUN_DIR/$j exists (FRESH=1 to replace, or use a new RUN_DIR)" >&2; exit 1; }
    done
fi

if [[ "${SMOKE:-0}" == 1 ]]; then
    echo "==> [2/3] smoke test on a $PARTITION node"
    srun -p "$PARTITION" --exclusive -t 90 bash "$EXT/smoke-test.sh"
else
    echo "==> [2/3] smoke test skipped (SMOKE=1 to run it first)"
fi

echo "==> [3/3] generating and submitting $(echo $JOBS | wc -w | tr -d ' ') copperbench jobs from $RUN_DIR"
mkdir -p "$RUN_DIR"; cd "$RUN_DIR"
for j in $JOBS; do
    [[ -e "$RUN_DIR/$j" ]] && rm -rf "${RUN_DIR:?}/$j"
    copperbench "$HERE/$j.json"
    # copperbench template bug (through >=0.10.1): with exclusive=true a stray ':' ends up after
    # "#SBATCH --array=1-N", which sbatch rejects. Strip it (no-op once fixed upstream).
    bj="$RUN_DIR/$j/batch_job.slurm"
    [[ -f "$bj" ]] && sed -i '/^#SBATCH --array=/ s/:$//' "$bj"
    ( cd "$RUN_DIR/$j" && bash submit_all.sh )
    echo "    submitted $j"
done

echo
echo "Everything is submitted. When the queue is empty:"
echo "    python3 $HERE/postprocess/collect.py --results-dir \"$RUN_DIR\" --summary > \"$RUN_DIR/summary.txt\""
