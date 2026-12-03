#!/usr/bin/env python3
"""clingo multi-shot on the original tohE.lp (incmode loop reimplemented to time each shot)."""
import sys, time, clingo
enc, disks = sys.argv[1], int(sys.argv[2])
ctl = clingo.Control(["1"])
ctl.add("base", [], open(enc).read().replace("#include <incmode>.", "") +
        "\n#program check(t).\n#external query(t).\n#program base.\npeg(a;b;c). disk(1..%d). init_on(1..%d,a). goal_on(1..%d,c).\n" % (disks, disks, disks))
tot, st = 0.0, ""
for step in range(0, 2 ** disks):
    t0 = time.time()
    parts = [("check", [clingo.Number(step)])]
    if step > 0:
        ctl.release_external(clingo.Function("query", [clingo.Number(step - 1)]))
        parts.append(("step", [clingo.Number(step)]))
    else:
        parts.append(("base", []))
    ctl.ground(parts)
    ctl.assign_external(clingo.Function("query", [clingo.Number(step)]), True)
    r = ctl.solve()
    tot += time.time() - t0
    st += "S" if r.satisfiable else "U"
print("TOTAL clingo-mss %.3fs status=%s" % (tot, st))
