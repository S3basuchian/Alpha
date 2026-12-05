#!/usr/bin/env python3
"""clingo counterpart of HamiltonEnumBenchmark: enumerate Hamiltonian cycles one shot at a time, each shot
forbidding the previously found cycle by a ground constraint, until UNSAT (or maxShots).

    mss      one long-lived Control; each forbid is added as its own program part and grounded incrementally
    rebuilt  a fresh Control per shot, grounding the encoding, the instance and every forbid so far

Only solve(+ground of the new part) is timed, matching the Alpha driver. Prints per-shot lines and
    total clingo <mss|rebuilt> time: <s>s
    RESULT_SHOTS_DONE=<k>/<k>   (k = shots actually solved; the run is complete when the last one is UNSAT)
    RESULT_ANSWERS=<number of cycles found>   RESULT_FINISHED=<1 if it ended UNSAT>

Usage: clingo_hc_enum.py <encoding.lp> <instance.lp> <mss|rebuilt> <maxShots>
"""
import sys
import time

import clingo

enc, inst, mode, max_shots = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4])
base = open(enc).read() + "\n" + open(inst).read()


def first_model(ctl):
    found = []
    with ctl.solve(yield_=True) as h:
        for m in h:
            found = sorted(str(s) for s in m.symbols(atoms=True) if s.name == "in")
            return True, found
    return False, found


forbids = []
total = 0.0
answers = 0
finished = False
ctl = None
if mode == "mss":
    ctl = clingo.Control(["--warn=none"])
    ctl.add("base", [], base)
    t0 = time.perf_counter()
    ctl.ground([("base", [])])
    total += time.perf_counter() - t0
shot = 0
for shot in range(1, max_shots + 1):
    t0 = time.perf_counter()
    if mode == "rebuilt":
        ctl = clingo.Control(["--warn=none"])
        ctl.add("base", [], base + "\n" + "\n".join(forbids))
        ctl.ground([("base", [])])
    elif forbids:
        part = f"f{shot}"
        ctl.add(part, [], forbids[-1])
        ctl.ground([(part, [])])
    sat, lits = first_model(ctl)
    dt = time.perf_counter() - t0
    total += dt
    print(f"shot {shot:4d} {dt:9.3f}s {'SAT' if sat else 'UNSAT'}", flush=True)
    if not sat:
        finished = True
        break
    answers += 1
    forbids.append(":- " + ", ".join(lits) + ".")
print(f"total clingo {mode} time: {total:.3f}s")
print(f"RESULT_SHOTS_DONE={shot}/{shot}")
print(f"RESULT_ANSWERS={answers}")
print(f"RESULT_FINISHED={1 if finished else 0}")
