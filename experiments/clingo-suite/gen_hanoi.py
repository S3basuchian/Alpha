#!/usr/bin/env python3
"""Shot files for clingo's incremental Towers of Hanoi (examples/gringo/toh): horizon grows by one step per shot."""
import os, sys
out, disks = sys.argv[1], int(sys.argv[2])
steps = 2 ** disks - 1
os.makedirs(out, exist_ok=True)
BASE = """on(D,P,0) :- init_on(D,P).
move(D,P,T) :- step(T), disk(D), peg(P), not nmove(D,P,T).
nmove(D,P,T) :- step(T), disk(D), peg(P), not move(D,P,T).
moved(T) :- move(D,P,T).
:- step(T), not moved(T).
:- move(D,P,T), move(D2,P2,T), D < D2.
:- move(D,P,T), move(D,P2,T), P < P2.
movedd(D,T) :- move(D,P,T).
on(D,P,T) :- move(D,P,T).
on(D,P,T) :- next(T1,T), on(D,P,T1), not movedd(D,T).
blocked(D1,P,T) :- next(T1,T), on(D,P,T1), below(D1,D).
blocked(D1,P,T) :- blocked(D,P,T), disk(D), below(D1,D).
:- move(D,P,T), below(D1,D), blocked(D1,P,T).
:- movedd(D,T), next(T1,T), on(D,P,T1), blocked(D,P,T).
:- on(D,P,T), on(D,P2,T), P < P2.
:- query(T), goal_on(D,P), not on(D,P,T).
"""
base = BASE + "peg(a). peg(b). peg(c).\n"
for d in range(1, disks + 1):
    base += f"disk({d}). init_on({d},a). goal_on({d},c). below({d-1},{d}).\n"
open(os.path.join(out, "base.lp"), "w").write(base)
for t in range(0, steps + 1):
    add = [f"query({t})."] + ([f"step({t}).", f"next({t-1},{t})."] if t > 0 else [])
    open(os.path.join(out, f"shot-{t+1}.add.lp"), "w").write("\n".join(add) + "\n")
    if t > 0:
        open(os.path.join(out, f"shot-{t+1}.del.lp"), "w").write(f"query({t-1}).\n")
