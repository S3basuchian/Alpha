#!/usr/bin/env bash
# Gather the results of a finished run.sh submission. On the cluster head node, in the same checkout:
#
#     RUN_DIR=$HOME/ijcai-run-2026-12 bash experiments/copperbench/gather.sh
#
# 1. refuses while jobs of yours are still queued or running (FORCE=1 gathers anyway, e.g. a partial look),
# 2. checks completeness: every (job, configuration, instance) of jobs.list must have a stdout.log,
# 3. runs collect.py: results_long.csv, results_wide.csv, results_summary.csv, tables.tex, summary.txt in RUN_DIR,
# 4. packs RUN_DIR (CSVs, tables, every stdout.log and runsolver log) into $HOME/results-<RUN_DIR name>-<date>.tgz
#    and prints the scp command to copy it to the laptop.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RUN_DIR="${RUN_DIR:?set RUN_DIR to the directory run.sh submitted from}"
RUN_DIR="$(cd "$RUN_DIR" && pwd)"
PY="${PYTHON:-python3}"
[[ -s "$HERE/jobs.list" ]] || { echo "ERROR: $HERE/jobs.list missing (setup.sh writes it; was this checkout used to submit?)" >&2; exit 1; }

# 1. Queue empty?
if command -v squeue >/dev/null 2>&1; then
    left="$(squeue -u "$USER" -h | wc -l | tr -d ' ')"
    if [[ "$left" != 0 ]]; then
        echo "$left job(s) of yours still queued or running:"
        squeue -u "$USER" -h -o "%.30j %.8T" | sort | uniq -c | head -20
        [[ "${FORCE:-0}" == 1 ]] || { echo "Not gathering yet (FORCE=1 to gather a partial state)." >&2; exit 1; }
        echo "FORCE=1: gathering a PARTIAL state."
    fi
fi

# 2. Completeness: copperbench writes <job>/<config>/<instance>/run1/stdout.log per run.
echo "==> completeness"
missing=0
for j in $(cat "$HERE/jobs.list"); do
    exp=$(( $(grep -c . "$HERE/$j.configs") * $(grep -c . "$HERE/$j.instances") ))
    got=0; [[ -d "$RUN_DIR/$j" ]] && got="$(find "$RUN_DIR/$j" -name stdout.log -path '*/run1/*' | wc -l | tr -d ' ')"
    flag=""; [[ "$got" -lt "$exp" ]] && { flag="   <-- $((exp - got)) missing"; missing=$((missing + exp - got)); }
    printf "    %-22s %5d / %5d runs%s\n" "$j" "$got" "$exp" "$flag"
done
[[ "$missing" == 0 ]] || echo "    WARNING: $missing runs have no stdout.log (never started, or the job died before the wrapper ran)"

# 3. Collect.
echo "==> collect.py"
"$PY" "$HERE/postprocess/collect.py" --results-dir "$RUN_DIR" --summary > "$RUN_DIR/summary.txt" 2> "$RUN_DIR/collect.err" \
    || { echo "collect.py failed:" >&2; tail -20 "$RUN_DIR/collect.err" >&2; exit 1; }
grep -E '^wrote|answer counts' "$RUN_DIR/summary.txt" | sed 's/^/    /'
grep -E 'ALARM' "$RUN_DIR/collect.err" | sed 's/^/    /' || true
echo "    $(grep -c 'note:' "$RUN_DIR/collect.err" || true) cells with unfinished samples (details: $RUN_DIR/collect.err)"

# 4. Pack.
{ echo "commit $(git -C "$HERE" rev-parse HEAD)"; git -C "$HERE" status --short | head -50; } > "$RUN_DIR/checkout-state.txt"
out="$HOME/results-$(basename "$RUN_DIR")-$(date +%F).tgz"
tar czf "$out" -C "$RUN_DIR" .
echo "==> packed $(du -h "$out" | cut -f1) into $out"
echo
name="$(basename "$out" .tgz)"
echo "On the laptop, from the repository root:"
echo "    mkdir -p paper/server-results/$name"
echo "    scp $(hostname -f 2>/dev/null || hostname):$out paper/server-results/"
echo "    tar xzf paper/server-results/$name.tgz -C paper/server-results/$name"
