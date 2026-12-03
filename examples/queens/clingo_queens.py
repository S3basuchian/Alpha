#!/usr/bin/env python3
"""clingo on the original incqueens.lp: one solve per board size lo..hi.
Usage: clingo_queens.py <incqueens.lp> <lo> <hi> [rebuilt]
multi-shot (default): one Control, part board(n) grounded per shot. rebuilt: a new Control per shot."""
import sys, time, clingo
enc, lo, hi = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
rebuilt = len(sys.argv) > 4
tot, st, parts, ctl = 0.0, "", [], None
for n in range(1, hi + 1):
    parts.append(("board", [clingo.Number(n)]))
    if n >= lo:
        t0 = time.time()
        if rebuilt or ctl is None:
            ctl = clingo.Control(["1"])
            ctl.load(enc)
            parts = [("board", [clingo.Number(k)]) for k in range(1, n + 1)] if rebuilt else parts
        ctl.ground(parts)
        parts = []
        r = ctl.solve()
        tot += time.time() - t0
        st += "S" if r.satisfiable else "U"
print("total clingo %s time: %.3fs status=%s" % ("rebuilt" if rebuilt else "mss", tot, st))
