#!/usr/bin/env bash
# A5: ProASP (built from source, amd64 container: emulated ~2x, 7 GB limit). One model per shot.
source "$(cd "$(dirname "$0")" && pwd)/lib.sh"
export EXT_SHOT_TIMEOUT="${EXT_SHOT_TIMEOUT:-600}"
S=42
# Ground explosion, maxAS=1: ProASP with the paper's constraint as data, ProASP with the sel/1 reformulation,
# AlphaInc, Alpha rebuilt and clingo MSS at maxAS=1 for reference.
for d in 12 20 500 1000; do
    for c in proasp-selforbid proasp alpha-mss alpha-rebuilt; do
        run "a5-ge$d-$c" timeout 3600 bash "$W/run-groundexp-1as.sh" "$c" "$d" 10 $S
    done
done
run "a5-ge12-clingo-mss" timeout 1800 bash "$W/run-groundexp-1as.sh" clingo-mss 12 10 $S
# Coloring add-only 1000/4000, 20 shots
run "a5-colgrow-proasp" timeout 3600 bash "$W/run-coloring-grow.sh" proasp 1000 4000 20 $S
# Cutedge 100/30: hybrid, plus the split diagnostic of rebuttal section 8e
SHOTS=10 run "a5-ce100-proasp-hybrid" timeout 3600 bash "$W/run-cutedge.sh" proasp 100 30 $S
edges="$E/cutedge/instances/edges-100-30-s$S.lp"
grep '^edge(' "$edges" > "$TMPDIR/ce100-edges.lp"
sed 's/^edge(/keep(/' "$TMPDIR/ce100-edges.lp" > "$TMPDIR/ce100-keep.lp"
run "a5-ce100-splitA-compiled-keepdelete" timeout 1800 $PROASP_RUNNER once "$EXT/proasp/cutedge-A" "$TMPDIR/ce100-edges.lp"
run "a5-ce100-splitB-grounded-closure" timeout 1800 $PROASP_RUNNER once "$EXT/proasp/cutedge-B" "$TMPDIR/ce100-keep.lp"
# Gardener hybrid, own path (paper protocol); plans logged for an independent clingo validation
for inst in "100 6 2" "200 12 10"; do
    set -- $inst
    PROASP_PLANS_OUT="$LOGS/a5-gard$1-plans.txt" run "a5-gard$1-proasp" timeout 3600 bash "$W/run-gardener.sh" proasp "$1" "$2" "$3" 20 $S
done
