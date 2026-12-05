#!/usr/bin/env python3
"""DLV2 single-shot ("DLV2 rebuilt") driver: a FRESH dlv2 process per shot on the full accumulated
program, exactly like the clingo-rebuilt columns. Per-shot time = process wall time (input file written
before the clock starts). Own-sequence protocol per benchmark, same as the clingo drivers.

Usage (DLV2 binary from $DLV2, default `dlv2` on PATH):
  dlv2_rebuilt.py groundexp <encoding.lp> <dom.lp> <shots> <maxAS>
  dlv2_rebuilt.py cutedge   <encoding.lp> <edges.lp> <shots>
  dlv2_rebuilt.py reach     <encoding.lp> <edges.lp> <shots>          (base + 1 edge/shot, shots+1 solves)
  dlv2_rebuilt.py coloring  <dumpDir>                                  (shot-NNN.lp dumps of the Alpha driver;
                                                                        any stream: mix, grow, rotate)
  dlv2_rebuilt.py hamilton  <encoding.lp> <instance.lp> <maxShots>     (cycle enumeration by rejection, until UNSAT)
  dlv2_rebuilt.py queens    <shotDir>                                  (examples/queens/gen_queens.py output)
  dlv2_rebuilt.py gardener  <W> <h> <frogs> <shots> <seed> <spec> [trajectory]

Env: EXT_SHOT_TIMEOUT (s, default 1800), EXT_MEM_CAP_MB (default 62000), EXT_TMPDIR.
"""
import os
import random
import re
import sys
import tempfile
from glob import glob

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import extcommon as xc  # noqa: E402

DLV2 = os.environ.get("DLV2", "dlv2")
ATOM_RE = {
    "sel": re.compile(r"\bsel\((\w+)\)"),
    "delete": re.compile(r"\bdelete\((\d+),(\d+)\)"),
    "move": re.compile(r"\bmove\((\d+),(\d+)\)"),
    "in": re.compile(r"\bin\((\d+),(\d+)\)"),
}


class Runner:
    def __init__(self):
        self.tmp = tempfile.mkdtemp(prefix="dlv2-", dir=os.environ.get("EXT_TMPDIR"))
        self.peak = 0.0

    def solve(self, program, n, filt):
        """Write program, run dlv2 -n n --filter=filt; return (secs, status, models[list of str])."""
        path = os.path.join(self.tmp, "prog.lp")
        with open(path, "w") as fh:
            fh.write(program)
        # NB: "-n <k>" (separate token). DLV2 2.1.2 silently parses "-n=<k>" as "all models".
        cmd = [DLV2, "--silent", "-n", str(n), f"--filter={filt}", path]
        r = xc.run_capped(cmd)
        self.peak = max(self.peak, r["peak_mb"])
        if r["status"] != "ok":
            return r["wall"], r["status"].upper(), []
        if r["rc"] not in (0, 10, 20, 30):
            sys.stderr.write(r["err"][-2000:])
            return r["wall"], f"ERROR(rc={r['rc']})", []
        models = [l for l in r["out"].splitlines() if l.startswith("{")]
        if not models:
            if "INCOHERENT" in r["out"]:
                return r["wall"], "UNSAT", []
            sys.stderr.write(r["out"][-2000:] + r["err"][-2000:])
            return r["wall"], "ERROR(no output)", []
        return r["wall"], "SAT", models


def bench_groundexp(enc_path, dom_path, shots, max_as):
    enc, dom = open(enc_path).read(), open(dom_path).read()
    run, cons, total, done = Runner(), "", 0.0, 0
    for k in range(1, shots + 1):
        secs, st, models = run.solve(enc + "\n" + dom + cons, max_as, "sel/1")
        xc.emit_shot(k, secs, st, f"models={len(models)}")
        if st not in ("SAT", "UNSAT"):
            break
        total += secs
        done += 1
        found = []
        for m in models:
            for e in ATOM_RE["sel"].findall(m):
                if e not in found:
                    found.append(e)
        if not found:
            print("  (no selected element to forbid: stopping, as the Alpha/clingo drivers do)")
            break
        cons += "".join(f":- p({e},{e},{e},{e},{e},{e}).\n" for e in found)
    xc.emit_total("dlv2 rebuilt", total, done, shots, run.peak)


def parse_edges(path):
    return [(int(a), int(b)) for a, b in re.findall(r"edge\((\d+)\s*,\s*(\d+)\)\.", open(path).read())]


def bench_cutedge(enc_path, edges_path, shots):
    enc = open(enc_path).read()
    active = parse_edges(edges_path)
    run, total, done, cuts = Runner(), 0.0, 0, []
    for k in range(1, shots + 1):
        facts = "".join(f"edge({a},{b}).\n" for a, b in active)
        secs, st, models = run.solve(enc + "\n" + facts, 1, "delete/2")
        picks = sorted((int(a), int(b)) for a, b in ATOM_RE["delete"].findall(models[0])) if models else []
        xc.emit_shot(k, secs, st, f"active={len(active)} cut={picks[0] if picks else None}")
        if st not in ("SAT", "UNSAT"):
            break
        total += secs
        done += 1
        if not picks:
            break
        if k < shots:
            active.remove(picks[0])
            cuts.append(picks[0])
    print(f"  cut sequence: {cuts}")
    xc.emit_total("dlv2 rebuilt", total, done, shots, run.peak)


def bench_reach(enc_path, edges_path, shots):
    enc = open(enc_path).read()
    edges = [l.strip() for l in open(edges_path) if l.startswith("edge(")]
    base = max(0, len(edges) - shots)
    run, total, done = Runner(), 0.0, 0
    for k in range(0, shots + 1):
        cur = edges[:base + k]
        secs, st, _ = run.solve(enc + "\n" + "\n".join(cur) + "\n", 1, "start/1")
        xc.emit_shot(k, secs, st, f"edges={len(cur)}")
        if st != "SAT":
            break
        total += secs
        done += 1
    xc.emit_total("dlv2 rebuilt", total, done, shots + 1, run.peak)


def bench_coloring(dump_dir):
    files = sorted(glob(os.path.join(dump_dir, "shot-*.lp")))
    if not files:
        xc.die(f"no shot-*.lp dumps in {dump_dir}")
    run, total, done = Runner(), 0.0, 0
    for k, f in enumerate(files, 1):
        secs, st, _ = run.solve(open(f).read(), 1, "v/1")
        xc.emit_shot(k, secs, st, os.path.basename(f))
        if st not in ("SAT", "UNSAT"):
            break
        total += secs
        done += 1
    xc.emit_total("dlv2 rebuilt", total, done, len(files), run.peak)


def bench_gardener(w, h, nf, shots, seed, spec, traj_path=None):
    import gardener_window as gw
    gard, frogs, walls = gw.read_instance(spec)
    assert len(frogs) == nf
    traj = gw.read_traj(traj_path, nf) if traj_path else None
    if traj:
        shots = min(shots, len(traj))
    rng = random.Random(seed)
    rules = gw.dlv_window_rules(w, h, nf)
    world = gw.wall_facts(w, walls)
    run, total, done = Runner(), 0.0, 0
    for k in range(shots):
        secs, st, models = run.solve(rules + "\n" + world + gw.anchor_facts(gard, frogs), 1, "move/2")
        plan = {int(t): int(d) for t, d in ATOM_RE["move"].findall(models[0])} if models else {}
        if st == "SAT" and 1 not in plan:
            st = "ERROR(no move(1,_))"
        xc.emit_shot(k, secs, st, f"gard={gard}")
        if st != "SAT":
            break
        total += secs
        done += 1
        d = traj[k][0] if traj else plan[1]
        gard, frogs, cap = gw.step_world(gard, frogs, d, w, walls, rng, traj[k][1] if traj else None)
        if cap:
            print(f"shot {k}: CAPTURE — conformance broken")
            break
    print(f"RESULT mode=dlv2-rebuilt survived={done}/{shots} totalSolve={total:.3f}")
    xc.emit_total("dlv2 rebuilt", total, done, shots, run.peak)


def bench_hamilton(enc_path, inst_path, max_shots):
    """Hamiltonian-cycle enumeration by rejection: each shot forbids the cycle found by the previous one with a
    ground constraint (the encoding Alpha and clingo run), until the program is UNSAT."""
    base = open(enc_path).read() + "\n" + open(inst_path).read()
    run, cons, total, done, answers, finished = Runner(), "", 0.0, 0, 0, False
    for k in range(1, max_shots + 1):
        secs, st, models = run.solve(base + "\n" + cons, 1, "in/2")
        xc.emit_shot(k, secs, st)
        if st not in ("SAT", "UNSAT"):
            break
        total += secs
        done += 1
        if st == "UNSAT":
            finished = True
            break
        answers += 1
        lits = sorted(f"in({a},{b})" for a, b in ATOM_RE["in"].findall(models[0]))
        cons += ":- " + ", ".join(lits) + ".\n"
    print(f"RESULT_ANSWERS={answers}")
    print(f"RESULT_FINISHED={1 if finished else 0}")
    xc.emit_total("dlv2 rebuilt", total, done, done if finished else max_shots, run.peak)


def queens_shots(shot_dir):
    """(base rules, [per-shot added facts]) of a gen_queens.py directory."""
    files = sorted(glob(os.path.join(shot_dir, "shot-*.add.lp")), key=lambda f: int(re.findall(r"shot-(\d+)", f)[-1]))
    if not files:
        xc.die(f"no shot-*.add.lp in {shot_dir}")
    return open(os.path.join(shot_dir, "base.lp")).read(), [open(f).read() for f in files]


def bench_queens(shot_dir):
    base, adds = queens_shots(shot_dir)
    run, prog, total, done = Runner(), base, 0.0, 0
    for k, add in enumerate(adds, 1):
        prog += add
        secs, st, _ = run.solve(prog, 1, "queen/2")
        xc.emit_shot(k, secs, st)
        if st not in ("SAT", "UNSAT"):
            break
        total += secs
        done += 1
    xc.emit_total("dlv2 rebuilt", total, done, len(adds), run.peak)


def main():
    if len(sys.argv) < 3:
        xc.die(__doc__)
    b, a = sys.argv[1], sys.argv[2:]
    if b == "groundexp":
        bench_groundexp(a[0], a[1], int(a[2]), int(a[3]))
    elif b == "cutedge":
        bench_cutedge(a[0], a[1], int(a[2]))
    elif b == "reach":
        bench_reach(a[0], a[1], int(a[2]))
    elif b == "coloring":
        bench_coloring(a[0])
    elif b == "hamilton":
        bench_hamilton(a[0], a[1], int(a[2]))
    elif b == "queens":
        bench_queens(a[0])
    elif b == "gardener":
        bench_gardener(int(a[0]), int(a[1]), int(a[2]), int(a[3]), int(a[4]), a[5], a[6] if len(a) > 6 else None)
    else:
        xc.die(f"unknown benchmark {b}\n{__doc__}")


if __name__ == "__main__":
    main()
