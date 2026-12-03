#!/usr/bin/env python3
"""Shot files for Ricochet Robots: fixed horizon, a new target each shot, start = end of the previous round.
Usage: gen_robots.py <out> <board.lp> <robots.lp> <horizon> <rounds> <seed>"""
import os, sys, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from robots_common import read_board, trajectory
out, board, enc, H, rounds, seed = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4]), int(sys.argv[5]), int(sys.argv[6])
os.makedirs(out, exist_ok=True)
targets, init, barriers = read_board(board)
N = 16
DIRS = [(-1, 0), (1, 0), (0, -1), (0, 1)]
stop = set()
for (x, y, dx, dy) in barriers:
    stop.add((dx, dy, x, y)); stop.add((-dx, -dy, x + dx, y + dy))
RULES = """mv(M,T) :- time(T), act(M,R,DX,DY), not nmv(M,T).
nmv(M,T) :- time(T), act(M,R,DX,DY), not mv(M,T).
moved(T) :- mv(M,T).
:- time(T), not moved(T).
:- mv(M,T), mv(M2,T), M < M2.
move(R,DX,DY,T) :- mv(M,T), act(M,R,DX,DY).
movedr(R,T) :- mv(M,T), act(M,R,DX,DY).
pos(R,X,Y,0) :- init(R,X,Y).
halt(DX,DY,X0,Y0,T) :- pos(R,X,Y,T1), next(T1,T), shift(DX,DY,X0,Y0,X,Y), opp(DX,DY,EX,EY), not stop(EX,EY,X,Y).
goto(R,DX,DY,X,Y,T) :- pos(R,X,Y,T1), next(T1,T), dir(DX,DY).
goto(R,DX,DY,X2,Y2,T) :- goto(R,DX,DY,X,Y,T), shift(DX,DY,X,Y,X2,Y2), not stop(DX,DY,X,Y), not halt(DX,DY,X,Y,T).
cont(R,DX,DY,X,Y,T) :- goto(R,DX,DY,X,Y,T), shift(DX,DY,X,Y,X2,Y2), goto(R,DX,DY,X2,Y2,T).
pos(R,X,Y,T) :- move(R,DX,DY,T), goto(R,DX,DY,X,Y,T), not cont(R,DX,DY,X,Y,T).
pos(R,X,Y,T) :- pos(R,X,Y,T1), next(T1,T), not movedr(R,T).
:- mv(M,T1), next(T1,T), not goon(T1), not mv(M,T).
goon(T) :- target(R,X,Y), time(T), not pos(R,X,Y,T).
:- goon(T), horizon(T).
"""
f = [RULES]
m = 0
for r in sorted({r for r, _, _ in init}):
    for (dx, dy) in DIRS:
        m += 1; f.append(f"act({m},{r},{dx},{dy}).")
for (dx, dy) in DIRS:
    f.append(f"dir({dx},{dy}). opp({dx},{dy},{-dx},{-dy}).")
    for x in range(1, N + 1):
        for y in range(1, N + 1):
            if 1 <= x + dx <= N and 1 <= y + dy <= N:
                f.append(f"shift({dx},{dy},{x},{y},{x+dx},{y+dy}).")
for s in sorted(stop): f.append("stop(%d,%d,%d,%d)." % s)
for t in range(1, H + 1): f.append(f"time({t}). next({t-1},{t}).")
f.append(f"horizon({H}).")
open(os.path.join(out, "base.lp"), "w").write("\n".join(f) + "\n")
seq = trajectory(board, enc, H, rounds, seed)
json.dump(seq, open(os.path.join(out, "trajectory.json"), "w"))
prev = None
for i, (cur, tg) in enumerate(seq, 1):
    facts = [f"init({r},{x},{y})." for r, x, y in cur] + ["target(%s,%d,%d)." % tg]
    open(os.path.join(out, f"shot-{i}.add.lp"), "w").write("\n".join(facts) + "\n")
    if prev: open(os.path.join(out, f"shot-{i}.del.lp"), "w").write("\n".join(prev) + "\n")
    prev = facts
