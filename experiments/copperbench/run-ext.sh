#!/usr/bin/env bash
# Generate + submit the EXTENSION benchmarks (see setup-ext.sh for the list). Does not touch the six original
# benchmarks' output trees. Run from the head node after setup.sh and setup-ext.sh:
#
#     EXT_BENCHES="groundexp-nsonly coloring-nl" bash experiments/copperbench/run-ext.sh
#
# Env: EXT_BENCHES (default: every <name>.json that setup-ext.sh rendered), RUN_DIR (default: repo root),
#      FRESH=1 to delete an existing <name>/ output tree first (default: refuse to overwrite).
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$HERE/../.." && pwd)"
RUN_DIR="${RUN_DIR:-$REPO_ROOT}"
ALL_EXT="groundexp-nsonly cutedge-nsonly reach-nsonly coloring-nsonly coloring-grow-nsonly gardener-nsonly
         groundexp-sys groundexp-1as cutedge-sys reach-sys coloring-sys coloring-grow-sys gardener-sys
         coloring-nl gardener-nl
         groundexp-plain cutedge-plain reach-plain coloring-plain coloring-grow-plain gardener-plain queens
         groundexp-retention cutedge-retention reach-retention coloring-retention coloring-grow-retention gardener-retention"
EXT_BENCHES="${EXT_BENCHES:-$ALL_EXT}"
command -v copperbench >/dev/null 2>&1 || { echo "ERROR: copperbench not on PATH" >&2; exit 1; }
mkdir -p "$RUN_DIR"; cd "$RUN_DIR"
for b in $EXT_BENCHES; do
    [[ -f "$HERE/$b.json" ]] || { echo "ERROR: $HERE/$b.json missing — run setup-ext.sh" >&2; exit 1; }
    if [[ -e "$RUN_DIR/$b" ]]; then
        [[ "${FRESH:-0}" == 1 ]] || { echo "ERROR: $RUN_DIR/$b exists (FRESH=1 to replace)" >&2; exit 1; }
        rm -rf "${RUN_DIR:?}/$b"
    fi
    echo "==> copperbench $b.json"
    copperbench "$HERE/$b.json"
    bj="$RUN_DIR/$b/batch_job.slurm"
    [[ -f "$bj" ]] && sed -i '/^#SBATCH --array=/ s/:$//' "$bj"   # same stray-colon fix as run-all.sh
    ( cd "$RUN_DIR/$b" && bash submit_all.sh )
done
echo "==> submitted: $EXT_BENCHES"
echo "    collect: python3 experiments/copperbench/postprocess/collect.py --results-dir \"$RUN_DIR\" --summary"
