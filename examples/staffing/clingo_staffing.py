"""clingo on a staffing shot-file instance (base.lp, shot-K.del.lp / shot-K.add.lp), first answer set per shot.

    python3 clingo_staffing.py <instdir> rebuilt|mss

rebuilt: a fresh clingo Control per shot over base.lp (minus the base facts deleted so far) + the facts added so far.
mss:     one Control, grounded once; only facts that some shot deletes or adds become #external (assigned per shot),
         every other fact stays a plain fact. The mss total includes that one grounding.
Prints 'shot K <secs>s SAT|UNSAT' per shot and 'total clingo <mode> time: <secs>s (<done>/<shots> shots)'.
"""
import os
import sys
import time

import clingo

d, mode = sys.argv[1], sys.argv[2]
base_lines = open(os.path.join(d, "base.lp")).read().split("\n")
base_set = set(base_lines)


def read(p):
    return [l.strip() for l in open(p) if l.strip() and not l.strip().startswith("%")] if os.path.exists(p) else []


shots = []
k = 1
while os.path.exists(os.path.join(d, f"shot-{k}.add.lp")):
    shots.append((read(os.path.join(d, f"shot-{k}.del.lp")), read(os.path.join(d, f"shot-{k}.add.lp"))))
    k += 1


def solve(ctl):
    with ctl.solve(yield_=True) as h:
        for _ in h:
            return True
    return False


total, done = 0.0, 0
if mode == "rebuilt":
    facts, deleted = [], set()
    for i, (dl, ad) in enumerate(shots, 1):
        facts = [f for f in facts if f not in dl] + [a for a in ad if a not in facts]
        deleted |= {x for x in dl if x in base_set}
        deleted -= set(ad)
        t0 = time.time()
        ctl = clingo.Control(["--models=1"])
        ctl.add("base", [], "\n".join(l for l in base_lines if l not in deleted) + "\n" + "\n".join(facts))
        ctl.ground([("base", [])])
        sat = solve(ctl)
        s = time.time() - t0
        total += s
        done += 1
        print(f"shot {i} {s:.3f}s {'SAT' if sat else 'UNSAT'}", flush=True)
elif mode == "mss":
    volatile = set()
    for dl, ad in shots:
        volatile |= set(dl) | set(ad)
    t0 = time.time()
    ctl = clingo.Control(["--models=1"])
    prog = "\n".join(l for l in base_lines if l not in volatile)
    prog += "\n" + "\n".join("#external " + v for v in sorted(volatile))
    ctl.add("base", [], prog)
    ctl.ground([("base", [])])
    sym = {v: clingo.parse_term(v.rstrip(".")) for v in volatile}
    cur = {v for v in volatile if v in base_set}
    print(f"ground {time.time() - t0:.3f}s ({len(volatile)} externals)", flush=True)
    for i, (dl, ad) in enumerate(shots, 1):
        if i > 1:
            t0 = time.time()
        cur -= set(dl)
        cur |= set(ad)
        for v in volatile:
            ctl.assign_external(sym[v], v in cur)
        sat = solve(ctl)
        s = time.time() - t0
        total += s
        done += 1
        print(f"shot {i} {s:.3f}s {'SAT' if sat else 'UNSAT'}", flush=True)
else:
    sys.exit(f"unknown mode {mode}")
print(f"total clingo {mode} time: {total:.3f}s ({done}/{len(shots)} shots)", flush=True)
