#!/usr/bin/env bash
# A1: N_s-only ablation on the paper's instances. Per seed: AlphaInc (N_l kept) and AlphaInc N_s-only back to
# back (order alternated per seed), plus Alpha rebuilt once per seed. Gardener: on the paper's own-path protocol
# AND on one clingo-recorded trajectory replayed to both live variants (identical states).
source "$(cd "$(dirname "$0")" && pwd)/lib.sh"
SEEDS="${SEEDS:-42 43 44}"

pair() {  # pair <name> <seed> <cmd-for-mss...>  (the nsonly variant replaces alpha-mss by alpha-nsonly)
    local name="$1" seed="$2"; shift 2
    local a=("$@") b=("${@/alpha-mss/alpha-nsonly}")
    if (( seed % 2 == 0 )); then run "$name-s$seed-kept" "${a[@]}"; run "$name-s$seed-nsonly" "${b[@]}"
    else run "$name-s$seed-nsonly" "${b[@]}"; run "$name-s$seed-kept" "${a[@]}"; fi
}

for s in $SEEDS; do
    # Ground explosion dom 1000, 20 shots, maxAS 2 (seed = repetition only)
    pair ge1000 "$s" bash "$W/run-groundexp.sh" alpha-mss 1000 20 "$s"
    # Cutedge 200/30, 10 shots (driver prints incremental AND batch; alpha-rebuilt column read from the same log)
    pair ce200 "$s" bash "$W/run-cutedge.sh" alpha-mss 200 30 "$s"
    # Reachability 10000/4, 20 shots (base + 1 edge/shot)
    pair reach10k "$s" bash "$W/run-reach.sh" alpha-mss 10000 4 20 "$s"
    run "reach10k-s$s-rebuilt" bash "$W/run-reach.sh" alpha-rebuilt 10000 4 20 "$s"
    # Coloring rotation (Table 4) 1000/4000, 20 shots; and add-only (Table 5) 1000/4000, 40 shots
    pair colmix "$s" bash "$W/run-coloring.sh" alpha-mss 1000 4000 "$s"
    pair colgrow "$s" bash "$W/run-coloring-grow.sh" alpha-mss 1000 4000 40 "$s"
    # Gardener W=200 h=12 10 frogs 20 shots, own path (paper protocol), diagnose on
    GARDENER_DIAGNOSE=1 pair gard200own "$s" bash "$W/run-gardener.sh" alpha-mss 200 12 10 20 "$s"
done
# rebuilt references once (seed 42) for the drivers that do not print it as a by-product
run "ge1000-s42-rebuilt" bash "$W/run-groundexp.sh" alpha-rebuilt 1000 20 42
run "gard200-s42-rebuilt" bash "$W/run-gardener.sh" alpha-rebuilt 200 12 10 20 42
# Gardener replayed trajectory: record once per seed with clingo-rebuilt, replay to both live variants
for s in $SEEDS; do
    spec="$E/gardener/instances/inst-W200-f10-d5-s$s.spec"
    traj="$LOGS/traj-W200-h12-f10-s$s.txt"
    run "gard200rec-s$s" python3 "$E/gardener/gardener_clingo.py" record 200 12 10 20 "$s" "$spec" "$traj"
    for v in kept nsonly; do
        flag="-Dgardener.diagnose=true"; [[ $v == nsonly ]] && flag="$flag $NSONLY"
        run "gard200rep-s$s-$v" $JAVA -Dgardener.shotCapSec=600 -Dgardener.heuristic=NAIVE $flag -cp "$LIB" \
            "$PKG.GardenerBenchmark" live 200 12 10 20 "$s" "$spec" "$traj"
    done
done
