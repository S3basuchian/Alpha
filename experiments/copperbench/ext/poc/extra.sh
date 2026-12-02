#!/usr/bin/env bash
# Follow-ups after chain.sh: (1) A2a band re-run on a quiet machine (the first pass ran under load ~200);
# (2) larger V at the same average degree; (3) A1 re-run on a quiet machine.
D="$(cd "$(dirname "$0")" && pwd)"
LOGS="$D/../poc-logs/quiet" STAGE=a V=120 EDGES="650 675" SEEDS="42 43 44 45 46 47 48 49" bash "$D/a2.sh"
LOGS="$D/../poc-logs/quiet" STAGE=a V=240 EDGES="1260 1320" SEEDS="42 43 44 45 46" bash "$D/a2.sh"
LOGS="$D/../poc-logs/quiet" bash "$D/a1.sh"
# (4) Gardener h=20 pairs re-run quietly on the SAME recorded trajectories (first pass partly under load ~250)
source "$D/lib.sh"; LOGS="$D/../poc-logs/quiet"; mkdir -p "$LOGS"
for s in 44 42 43; do
    spec="$E/gardener/instances/inst-W200-f10-d5-s$s.spec"; traj="$D/../poc-logs/traj-W200-h20-f10-s$s.txt"
    for v in nsonly kept; do
        flag="-Dgardener.diagnose=true"; [[ $v == nsonly ]] && flag="$flag $NSONLY"
        run "gardnl-h20-f10-s$s-r2-$v" $JAVA -Dgardener.shotCapSec=600 -Dgardener.heuristic=NAIVE $flag \
            -cp "$LIB" "$PKG.GardenerBenchmark" live 200 20 10 20 "$s" "$spec" "$traj"
    done
done
echo EXTRA_DONE
