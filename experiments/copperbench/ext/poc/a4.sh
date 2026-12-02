#!/usr/bin/env bash
# A4: DLV2 single-shot (fresh process per shot, native arm64) and Incremental-DLV2 (x86 binary in an amd64
# container: emulated, ~2x slower, 7 GB container limit) on all five domains; AlphaInc / clingo references
# on the same instances (seed 42). Per-shot cap 600 s inside the ext drivers.
source "$(cd "$(dirname "$0")" && pwd)/lib.sh"
export EXT_SHOT_TIMEOUT="${EXT_SHOT_TIMEOUT:-600}"
S=42
for c in dlv2-rebuilt idlv2 alpha-mss; do
    run "a4-ge12-$c"   timeout 3600 bash "$W/run-groundexp.sh" "$c" 12 10 $S
    run "a4-ge500-$c"  timeout 1200 bash "$W/run-groundexp.sh" "$c" 500 10 $S
    SHOTS=10 run "a4-ce100-$c" timeout 3600 bash "$W/run-cutedge.sh" "$c" 100 30 $S
    SHOTS=10 run "a4-ce200-$c" timeout 3600 bash "$W/run-cutedge.sh" "$c" 200 30 $S
    run "a4-reach10k-$c" timeout 1800 bash "$W/run-reach.sh" "$c" 10000 4 10 $S
    run "a4-colgrow-$c" timeout 1800 bash "$W/run-coloring-grow.sh" "$c" 1000 4000 20 $S
    run "a4-gard200-$c" timeout 3600 bash "$W/run-gardener.sh" "$c" 200 12 10 20 $S
    run "a4-gard500-$c" timeout 3600 bash "$W/run-gardener.sh" "$c" 500 12 25 20 $S
done
for c in clingo-rebuilt clingo-mss; do
    run "a4-reach10k-$c" timeout 1800 bash "$W/run-reach.sh" "$c" 10000 4 10 $S
    run "a4-colgrow-$c" timeout 1800 bash "$W/run-coloring-grow.sh" "$c" 1000 4000 20 $S
done
run "a4-ge12-clingo-rebuilt" timeout 1800 bash "$W/run-groundexp.sh" clingo-rebuilt 12 10 $S
run "a4-ce100-clingo-rebuilt" env SHOTS=10 timeout 1800 bash "$W/run-cutedge.sh" clingo-rebuilt 100 30 $S
