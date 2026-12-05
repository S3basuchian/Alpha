#!/usr/bin/env bash
# A2: where does carrying learned nogoods (N_l) pay off?
#  (a) coloring add-only near the 5-colouring threshold: V=120, |E| in EDGES, 10 shots, 30 s per-shot cap,
#      seeds SEEDS; AlphaInc kept vs N_s-only back to back (the same JVM also prints Alpha rebuilt = batch).
#  (b) Gardener W=200, replayed clingo trajectory: h=20/10 frogs (claimed N_l win) and h=12/30 frogs (claimed
#      N_l loss); kept vs N_s-only on the identical state sequence.
source "$(cd "$(dirname "$0")" && pwd)/lib.sh"
STAGE="${STAGE:-a b}"

if [[ " $STAGE " == *" a "* ]]; then
    V="${V:-120}"; EDGES="${EDGES:-600 625 650 675 700}"; SEEDS="${SEEDS:-42 43 44 45 46}"
    SHOTS="${SHOTS:-10}"; CAP="${CAP:-30}"
    for e in $EDGES; do
        for s in $SEEDS; do
            if (( s % 2 == 0 )); then order="alpha-mss alpha-nsonly"; else order="alpha-nsonly alpha-mss"; fi
            for c in $order; do
                run "colnl-V$V-E$e-s$s-$c" bash "$W/run-coloring-rotate.sh" "$c" "$V" "$e" "$SHOTS" "$CAP" "$s"
            done
        done
    done
fi

if [[ " $STAGE " == *" b "* ]]; then
    GSEEDS="${GSEEDS:-42 43 44}"
    IFS=',' read -r -a GCFG_ARR <<< "${GCFGS:-20 10,12 30}"   # comma-separated "h frogs" pairs
    for cfg in "${GCFG_ARR[@]}"; do
        set -- $cfg; h=$1; f=$2
        for s in $GSEEDS; do
            spec="$E/gardener/instances/inst-W200-f$f-d5-s$s.spec"
            [[ -s "$spec" ]] || python3 "$E/gardener/gen_gardener_instance.py" 200 "$f" "$s" 10 5 3 > "$spec"
            traj="$LOGS/traj-W200-h$h-f$f-s$s.txt"
            run "gardnl-h$h-f$f-s$s-record" timeout 1500 python3 "$E/gardener/gardener_clingo.py" record 200 "$h" "$f" 20 "$s" "$spec" "$traj"
            if (( s % 2 == 0 )); then order="kept nsonly"; else order="nsonly kept"; fi
            for rep in ${REPS:-1}; do
                for v in $order; do
                    flag="-Dgardener.diagnose=true"; [[ $v == nsonly ]] && flag="$flag $NSONLY"
                    run "gardnl-h$h-f$f-s$s-r$rep-$v" $JAVA -Dgardener.shotCapSec=600 -Dgardener.heuristic=NAIVE $flag \
                        -cp "$LIB" "$PKG.GardenerBenchmark" live 200 "$h" "$f" 20 "$s" "$spec" "$traj"
                done
            done
        done
    done
fi
