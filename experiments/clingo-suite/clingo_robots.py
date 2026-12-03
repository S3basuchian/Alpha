#!/usr/bin/env python3
"""clingo multi-shot on the original robots.lp, replaying a generated trajectory.
Usage: clingo_robots.py <board.lp> <robots.lp> <horizon> <trajectory.json> [rebuilt]"""
import os, sys, json, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from robots_common import make_control, pos_atom, target_atom
board, enc, H, seq = sys.argv[1], sys.argv[2], int(sys.argv[3]), json.load(open(sys.argv[4]))
rebuilt = len(sys.argv) > 5
tot, st, ctl = 0.0, "", None
for cur, tg in seq:
    t0 = time.time()
    if ctl is None or rebuilt: ctl = make_control(board, enc, H)
    for p in cur: ctl.assign_external(pos_atom(*p), True)
    ctl.assign_external(target_atom(*tg), True)
    r = ctl.solve()
    for p in cur: ctl.assign_external(pos_atom(*p), False)
    ctl.assign_external(target_atom(*tg), False)
    tot += time.time() - t0
    st += "S" if r.satisfiable else "U"
print("TOTAL clingo-%s %.3fs status=%s" % ("rebuilt" if rebuilt else "mss", tot, st))
