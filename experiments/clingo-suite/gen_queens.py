#!/usr/bin/env python3
"""Shot files for clingo's incremental n-Queens (examples/clingo/incqueens): board grows by one row and column per shot."""
import os, sys
out, lo, hi = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
os.makedirs(out, exist_ok=True)
BASE = """queen(X,Y) :- cell(X,Y), not nqueen(X,Y).
nqueen(X,Y) :- cell(X,Y), not queen(X,Y).
attack(X2,Y2,D) :- target(X,Y,X2,Y2,D), queen(X,Y).
attack(X2,Y2,D) :- target(X,Y,X2,Y2,D), attack(X,Y,D).
:- target(X,Y,X2,Y2,D), attack(X2,Y2,D), queen(X2,Y2).
:- rowreq(Y), not queen(1,Y), not attack(1,Y,h).
:- colreq(X), not queen(X,1), not attack(X,1,v).
"""
open(os.path.join(out, "base.lp"), "w").write(BASE)
def board(n):
    f = []
    t = lambda a, b, c, d, k: f.append(f"target({a},{b},{c},{d},{k}).")
    for x in range(1, n): t(n, x, x, n, "b")
    for y in range(2, n): t(y, n - 1, n, y - 1, "b")
    for x in range(1, n): t(x, n - 1, x + 1, n, "f")
    for y in range(1, n - 1): t(n - 1, y, n, y + 1, "f")
    hs = [(x, n, x - 1, n) for x in range(2, n + 1)] + [(n, y, n - 1, y) for y in range(1, n)]
    for (a, b, c, d) in hs:
        t(a, b, c, d, "h")
        t(b, a, d, c, "v")
    for x in range(1, n + 1): f.append(f"cell({x},{n}).")
    for y in range(1, n): f.append(f"cell({n},{y}).")
    f += [f"rowreq({n}).", f"colreq({n})."]
    return f
shot, pend = 0, []
for n in range(1, hi + 1):
    pend += board(n)
    if n >= lo:
        shot += 1
        open(os.path.join(out, f"shot-{shot}.add.lp"), "w").write("\n".join(pend) + "\n")
        pend = []
