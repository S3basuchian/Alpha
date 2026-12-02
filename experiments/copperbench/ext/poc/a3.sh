#!/usr/bin/env bash
# A3: Gardener, clingo step-wise multi-shot (mss-step-act) vs clingo rebuilt vs AlphaInc vs Alpha rebuilt,
# 20 shots, seed 42, own-path protocol (each config plans its own walk), max RSS via /usr/bin/time -l.
source "$(cd "$(dirname "$0")" && pwd)/lib.sh"
SEED="${SEED:-42}"
IFS=',' read -r -a INST_ARR <<< "${INSTS:-100 6 2,200 12 10,500 12 25}"   # comma-separated "W h frogs"
for inst in "${INST_ARR[@]}"; do
    set -- $inst; w=$1; h=$2; f=$3
    spec="$E/gardener/instances/inst-W$w-f$f-d5-s$SEED.spec"
    [[ -s "$spec" ]] || python3 "$E/gardener/gen_gardener_instance.py" "$w" "$f" "$SEED" 10 5 3 > "$spec"
    for c in clingo-rebuilt clingo-mss-step-act alpha-mss alpha-rebuilt; do
        GARDENER_DIAGNOSE=1 run "a3-W$w-h$h-f$f-s$SEED-$c" /usr/bin/time -l timeout 1800 bash "$W/run-gardener.sh" "$c" "$w" "$h" "$f" 20 "$SEED"
    done
done
