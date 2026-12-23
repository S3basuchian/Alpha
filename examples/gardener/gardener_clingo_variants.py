#!/usr/bin/env python3
"""Rebuttal check for reviewer He9g Q2: can the clingo-MSS Gardener encoding declare its anchors
(#external gardRoot/frogRoot) step by step instead of over the whole grid?

Two variants of the paper's clingo-MSS driver (examples/gardener/gardener_clingo.py), same window
encoding, same instance spec, same skittish-frog RNG:

  mss-step   : ONE long-lived Control. Each shot k adds a NEW program part shot(k) whose rules are
               indexed by k and whose anchors are declared in that part (facts; externals would behave
               identically since the part is new). clingo instantiates a rule only when its part is
               grounded against the atoms declared so far, so declaring anchors per shot forces the
               window rules to be re-instantiated per shot. All earlier windows stay in the program.
  mss-region : the paper's MSS driver (window grounded ONCE with externals), but the externals are
               restricted to the cells each anchor can possibly reach within the run: gardener start
               +- (shots+1) Manhattan, each frog start +- shots. Uses run-length knowledge clingo
               would not have in an open-ended loop.
  batch      : the paper's clingo-rebuilt column, for reference (fresh Control per shot).

Usage: gardener_clingo_variants.py <batch|mss-step|mss-region> <W> <h> <frogs> <shots> <seed> [spec]
"""
import os
import random
import sys
import time

import clingo

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from gardener_clingo import SHOW_PLAN, window_rules, legal_hops, read_instance  # noqa: E402


def step_rules(h, guarded=False):
    """The paper's coupled window encoding with every window atom indexed by the shot parameter k.
    guarded=True adds #external active(k) and guards the choice rule and both constraints with it, so an
    old window can be switched off (its move atoms become false, its rules derive nothing)."""
    g = ", active(k)" if guarded else ""
    r = [f"#program shot(k).",
         "#external active(k)." if guarded else "",
         "playerAt(C,R,0,k) :- gardRoot(C,R,k).",
         "danger(F,C,R,0,k) :- frogRoot(F,C,R,k).",
         f"1 {{ move(T,D,k) : dir(D) }} 1 :- step(T){g}.",
         "playerAt(C,R2,T,k) :- playerAt(C,R,T1,k), T1=T-1, step(T), move(T,1,k), R2=R+1, free(C,R2).",
         "playerAt(C,R2,T,k) :- playerAt(C,R,T1,k), T1=T-1, step(T), move(T,2,k), R2=R-1, free(C,R2).",
         "playerAt(C2,R,T,k) :- playerAt(C,R,T1,k), T1=T-1, step(T), move(T,3,k), C2=C+1, free(C2,R).",
         "playerAt(C2,R,T,k) :- playerAt(C,R,T1,k), T1=T-1, step(T), move(T,4,k), C2=C-1, free(C2,R).",
         "playerAt(C,R,T,k) :- playerAt(C,R,T1,k), T1=T-1, step(T), move(T,1,k), R2=R+1, wall(C,R2).",
         "playerAt(C,R,T,k) :- playerAt(C,R,T1,k), T1=T-1, step(T), move(T,2,k), R2=R-1, wall(C,R2).",
         "playerAt(C,R,T,k) :- playerAt(C,R,T1,k), T1=T-1, step(T), move(T,3,k), C2=C+1, wall(C2,R).",
         "playerAt(C,R,T,k) :- playerAt(C,R,T1,k), T1=T-1, step(T), move(T,4,k), C2=C-1, wall(C2,R).",
         "haspos(T,k) :- playerAt(C,R,T,k).",
         f":- step(T), not haspos(T,k){g}.",
         "danger(F,C,R,T,k) :- danger(F,C,R,T1,k), T1=T-1, step(T), playerAt(C,R,T,k).",
         "danger(F,C,R2,T,k) :- danger(F,C,R,T1,k), T1=T-1, step(T), playerAt(PC,PR,T,k), R<PR, R2=R+1.",
         "danger(F,C,R2,T,k) :- danger(F,C,R,T1,k), T1=T-1, step(T), playerAt(PC,PR,T,k), R>PR, R2=R-1.",
         "danger(F,C2,R,T,k) :- danger(F,C,R,T1,k), T1=T-1, step(T), playerAt(PC,PR,T,k), C<PC, C2=C+1.",
         "danger(F,C2,R,T,k) :- danger(F,C,R,T1,k), T1=T-1, step(T), playerAt(PC,PR,T,k), C>PC, C2=C-1.",
         f":- playerAt(C,R,T,k), danger(F,C,R,T,k){g}."]
    return "\n".join(r)


def region_rules(w, h, nf, gard, frogs, shots):
    """Paper's MSS encoding, externals restricted to the reachable anchor regions."""
    base = window_rules(w, h, nf, anchors_external=True)
    base = base.replace("#external gardRoot(C,R) : cell(C,R).", "#external gardRoot(C,R) : greg(C,R).")
    base = base.replace("#external frogRoot(F,C,R) : frogid(F), cell(C,R).", "#external frogRoot(F,C,R) : freg(F,C,R).")
    facts = []
    rg = shots + 1
    for c in range(max(1, gard[0] - rg), min(w, gard[0] + rg) + 1):
        for r in range(max(1, gard[1] - rg), min(w, gard[1] + rg) + 1):
            if abs(c - gard[0]) + abs(r - gard[1]) <= rg:
                facts.append(f"greg({c},{r}).")
    for i, f in enumerate(frogs):
        for c in range(max(1, f[0] - shots), min(w, f[0] + shots) + 1):
            for r in range(max(1, f[1] - shots), min(w, f[1] + shots) + 1):
                if abs(c - f[0]) + abs(r - f[1]) <= shots:
                    facts.append(f"freg({i+1},{c},{r}).")
    return base + "\n" + " ".join(facts), len(facts)


def main():
    mode, w, h, nf, shots, seed = sys.argv[1], *[int(x) for x in sys.argv[2:7]]
    rng = random.Random(seed)
    gard, frogs, walls = read_instance(sys.argv[7])
    assert len(frogs) == nf
    wall_facts = "".join(f"free({c},{r}). " if (c, r) not in walls else f"wall({c},{r}). "
                         for c in range(1, w + 1) for r in range(1, w + 1))
    wall_facts += "".join(f"wall({c},0). wall({c},{w+1}). " for c in range(0, w + 2))
    wall_facts += "".join(f"wall(0,{r}). wall({w+1},{r}). " for r in range(1, w + 1))
    print(f"gardener-clingo-variant mode={mode} W={w} h={h} frogs={nf} shots={shots} seed={seed}")

    ctl = None
    ground_time = 0.0
    prev_ext = []
    if mode == "mss-region":
        t0 = time.time()
        ctl = clingo.Control(["1"])
        rules, nreg = region_rules(w, h, nf, gard, frogs, shots)
        ctl.add("base", [], rules + SHOW_PLAN + wall_facts)
        ctl.ground([("base", [])])
        ground_time = time.time() - t0
        print(f"  one-time MSS grounding over {nreg} region cells: {ground_time:.2f}s")
    elif mode in ("mss-step", "mss-step-act"):
        t0 = time.time()
        ctl = clingo.Control(["1"])
        ctl.add("base", [], f"dir(1..4). step(1..{h}).\n#show move/3.\n" + wall_facts)
        ctl.add("shot", ["k"], step_rules(h, guarded=(mode == "mss-step-act")))
        ctl.ground([("base", [])])
        ground_time = time.time() - t0
        print(f"  base facts grounding: {ground_time:.2f}s")

    total = 0.0
    for shot in range(shots):
        t0 = time.time()
        if mode == "batch":
            ctl = clingo.Control(["1"])
            anchors = [f"gardRoot({gard[0]},{gard[1]})."]
            anchors += [f"frogRoot({i+1},{c},{r})." for i, (c, r) in enumerate(frogs)]
            ctl.add("base", [], window_rules(w, h, nf, anchors_external=False) + SHOW_PLAN + wall_facts + "\n".join(anchors))
            ctl.ground([("base", [])])
        elif mode in ("mss-step", "mss-step-act"):
            anchors = [f"gardRoot({gard[0]},{gard[1]},{shot})."]
            anchors += [f"frogRoot({i+1},{c},{r},{shot})." for i, (c, r) in enumerate(frogs)]
            ctl.add(f"anchors{shot}", [], "\n".join(anchors))
            ctl.ground([("shot", [clingo.Number(shot)]), (f"anchors{shot}", [])])
            if mode == "mss-step-act":
                if shot > 0:
                    ctl.assign_external(clingo.Function("active", [clingo.Number(shot - 1)]), False)
                ctl.assign_external(clingo.Function("active", [clingo.Number(shot)]), True)
        else:
            for sym in prev_ext:
                ctl.assign_external(sym, False)
            prev_ext = []
            g = clingo.Function("gardRoot", [clingo.Number(gard[0]), clingo.Number(gard[1])])
            ctl.assign_external(g, True)
            prev_ext.append(g)
            for i, (c, r) in enumerate(frogs):
                fr = clingo.Function("frogRoot", [clingo.Number(i + 1), clingo.Number(c), clingo.Number(r)])
                ctl.assign_external(fr, True)
                prev_ext.append(fr)
        plan = {}
        with ctl.solve(yield_=True) as handle:
            for model in handle:
                for sym in model.symbols(shown=True):
                    if sym.name == "move" and (not mode.startswith("mss-step") or sym.arguments[2].number == shot):
                        plan[sym.arguments[0].number] = sym.arguments[1].number
                break
        sec = time.time() - t0
        total += sec
        if not plan:
            print(f"shot {shot}: UNSAT — stopping (survived {shot} shots)")
            print(f"RESULT mode={mode} survived={shot}/{shots} totalSolve={total:.3f}")
            sys.exit(1)
        d = plan[1]
        dc, dr = {1: (0, 1), 2: (0, -1), 3: (1, 0), 4: (-1, 0)}[d]
        tgt = (gard[0] + dc, gard[1] + dr)
        if 1 <= tgt[0] <= w and 1 <= tgt[1] <= w and tgt not in walls:
            gard = tgt
        newfrogs = []
        for i, f in enumerate(frogs):
            nxt = rng.choice(legal_hops(f, gard, w, walls))
            if nxt == gard:
                print(f"shot {shot}: CAPTURE — conformance broken")
                sys.exit(1)
            newfrogs.append(nxt)
        frogs = newfrogs
        print(f"shot {shot:3d}: solve={sec:.3f}s gard={gard}", flush=True)
    extra = f" (+ {ground_time:.2f}s one-time grounding)" if mode != "batch" else ""
    print(f"total {mode} solve: {total:.3f}s{extra}")
    print(f"RESULT mode={mode} survived={shots}/{shots} totalSolve={total:.3f}")


if __name__ == "__main__":
    main()
