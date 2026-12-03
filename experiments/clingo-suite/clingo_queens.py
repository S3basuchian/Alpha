#!/usr/bin/env python3
"""clingo multi-shot on the original incqueens.lp: one solve per board size lo..hi."""
import sys, time, clingo
enc, lo, hi = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
ctl = clingo.Control(["1"])
ctl.load(enc)
tot, st, parts = 0.0, "", []
for n in range(1, hi + 1):
    parts.append(("board", [clingo.Number(n)]))
    if n >= lo:
        t0 = time.time()
        ctl.ground(parts)
        parts = []
        r = ctl.solve()
        d = time.time() - t0
        tot += d
        st += "S" if r.satisfiable else "U"
print("TOTAL clingo-mss %.3fs status=%s" % (tot, st))
