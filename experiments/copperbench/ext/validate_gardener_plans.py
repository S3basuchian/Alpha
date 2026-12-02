#!/usr/bin/env python3
"""Independent check of plans produced by an external Gardener driver (e.g. ProASP, PROASP_PLANS_OUT): each
line "gc gr f1c f1r ... | d1 .. dh" is re-checked with clingo on the paper's clingo window encoding with the
plan's moves enforced; a plan is valid iff that program is satisfiable.

Usage: validate_gardener_plans.py <W> <h> <frogs> <spec> <plans.txt>
"""
import os
import sys

import clingo

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gardener_window as gw  # noqa: E402


def main():
    w, h, nf = int(sys.argv[1]), int(sys.argv[2]), int(sys.argv[3])
    _, _, walls = gw.read_instance(sys.argv[4])
    rules = gw.window_rules(w, h, nf, anchors_external=False)
    world = gw.wall_facts(w, walls)
    ok = bad = 0
    for line in open(sys.argv[5]):
        state, plan = line.split("|")
        v = [int(x) for x in state.split()]
        gard, frogs = (v[0], v[1]), [(v[2 + 2 * i], v[3 + 2 * i]) for i in range(nf)]
        moves = [int(x) for x in plan.split()]
        forced = "".join(f":- not move({t},{d}).\n" for t, d in enumerate(moves, 1))
        ctl = clingo.Control(["1"])
        ctl.add("base", [], rules + "\n" + world + gw.anchor_facts(gard, frogs) + forced)
        ctl.ground([("base", [])])
        sat = ctl.solve().satisfiable
        ok += 1 if sat else 0
        bad += 0 if sat else 1
        if not sat:
            print(f"INVALID plan at state {state.strip()}: {moves}")
    print(f"validated {ok + bad} plans: {ok} valid, {bad} invalid")
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    main()
