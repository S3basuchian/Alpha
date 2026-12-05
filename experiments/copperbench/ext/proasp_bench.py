#!/usr/bin/env python3
"""ProASP driver (compilation-based ASP, github.com/MazzottaG/ProASP). Run it where ProASP was built
(natively on Linux x86-64, or inside the amd64 gcc:13 container on a Mac, see ext/proasp-docker.sh).

ProASP compiles ONE program into a Glucose-based solver that lives inside its own source tree, so each run
copies the built tree ($PROASP_HOME, default ext/vendor/ProASP) into a fresh temp dir, compiles the program
there (timed separately: "compile time"), then solves one instance file (facts) per shot with the generated
binary (`glucose-4.2.1/sources/simp/proasp -verb=0 -no-pre <facts>`), timing the process wall per shot.
The generated solver prints ONE model, so every protocol here is one model per shot. Program changes would
need a recompile, so per-shot constraints are expressed as DATA for a fixed compiled constraint
(Ground Explosion: `:- p(X,X,X,X,X,X), forbid(X).` + forbid/1 facts).

Program dirs (to_compile.asp = compiled into propagators, to_ground.asp = grounded part) under ext/proasp/.

Usage:
  proasp_bench.py groundexp <progdir> <dom.lp> <shots>
  proasp_bench.py coloring  <progdir> <dumpDir>                       (coloring-forbid for the mixed stream)
  proasp_bench.py reach     <progdir> <encoding.lp> <edges.lp> <shots>
  proasp_bench.py hamilton  <progdir> <instance.lp> <maxShots>
  proasp_bench.py queens    <progdir> <shotDir>
  proasp_bench.py cutedge   <progdir> <edges.lp> <shots>
  proasp_bench.py once      <progdir> <facts.lp>                       (single solve, e.g. split diagnostics)
  proasp_bench.py gardener  <progdir> <W> <h> <frogs> <shots> <seed> <spec> [trajectory]
Env: PROASP_HOME, EXT_SHOT_TIMEOUT, EXT_MEM_CAP_MB, EXT_TMPDIR, PROASP_COMPILE_TIMEOUT (default 3600).
"""
import os
import random
import re
import shutil
import subprocess
import sys
import tempfile
import time
from glob import glob

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import extcommon as xc  # noqa: E402

PROASP_HOME = os.environ.get("PROASP_HOME", os.path.join(HERE, "vendor", "ProASP"))
ATOM = re.compile(r"\b([a-z]\w*)\(([^()]*)\)")


class ProASP:
    def __init__(self, progdir):
        self.work = tempfile.mkdtemp(prefix="proasp-", dir=os.environ.get("EXT_TMPDIR"))
        self.home = os.path.join(self.work, "ProASP")
        shutil.copytree(PROASP_HOME, self.home, symlinks=True)
        self.inst = os.path.join(self.work, "instance.asp")
        self.peak = 0.0
        t0 = time.time()
        r = subprocess.run(["./dist/proasp", "--compile", "--source", ".",
                            "--propagators", os.path.join(os.path.abspath(progdir), "to_compile.asp"),
                            "--grounding", os.path.join(os.path.abspath(progdir), "to_ground.asp")],
                           cwd=self.home, capture_output=True, text=True,
                           timeout=float(os.environ.get("PROASP_COMPILE_TIMEOUT", "3600")))
        self.compile_time = time.time() - t0
        self.bin = os.path.join(self.home, "glucose-4.2.1", "sources", "simp", "proasp")
        ok = os.path.exists(self.bin)
        print(f"  compile time: {self.compile_time:.1f}s ({'ok' if ok else 'FAILED'}) program={progdir}", flush=True)
        if not ok:
            print((r.stdout + r.stderr)[-4000:])
            sys.exit(1)

    def solve(self, facts):
        with open(self.inst, "w") as fh:
            fh.write(facts)
        r = xc.run_capped([self.bin, "-verb=0", "-no-pre", self.inst])
        self.peak = max(self.peak, r["peak_mb"])
        if r["status"] != "ok":
            return r["wall"], r["status"].upper(), None
        if r["rc"] in (137, -9):
            return r["wall"], f"KILLED(rc={r['rc']}, container/OS memory limit)", None
        if "s UNSATISFIABLE" in r["out"]:
            return r["wall"], "UNSAT", None
        if "s SATISFIABLE" not in r["out"]:
            print((r["out"] + r["err"])[-2000:])
            return r["wall"], f"ERROR(rc={r['rc']})", None
        lines = r["out"].splitlines()
        i = max(k for k, l in enumerate(lines) if l.startswith("s SATISFIABLE"))
        return r["wall"], "SAT", lines[i - 1] if i > 0 else ""

    def close(self):
        shutil.rmtree(self.work, ignore_errors=True)


def atoms(model, name):
    return [tuple(a.split(",")) for n, a in ATOM.findall(model or "") if n == name]


def finish(s, total, done, req):
    print(f"  compile time (not in total): {s.compile_time:.1f}s")
    s.close()
    xc.emit_total("proasp", total, done, req, s.peak)


def bench_groundexp(progdir, dom_path, shots):
    s = ProASP(progdir)
    dom = open(dom_path).read()
    forbids, total, done = "", 0.0, 0
    for k in range(1, shots + 1):
        secs, st, model = s.solve(dom + forbids)
        sel = [a[0] for a in atoms(model, "sel")]
        xc.emit_shot(k, secs, st, f"sel={sel}")
        if st not in ("SAT", "UNSAT"):
            break
        total += secs
        done += 1
        if not sel:
            print("  (empty selection: nothing to forbid, stopping as the other drivers do)")
            break
        forbids += "".join(f"forbid({e}).\n" for e in sel)
    finish(s, total, done, shots)


UNIT_CONSTRAINT = re.compile(r"^:-\s*(\w+)\(([^(),]*)\)\s*\.$")


def bench_coloring(progdir, dump_dir):
    """Any coloring stream from Alpha's per-shot dumps. Facts of the shot = the instance; the unit constraints the
    mixed stream adds (':- c3(17).') become DATA nogood_c3(17) for the fixed compiled constraints of
    ext/proasp/coloring-forbid (a program change would need a recompile)."""
    s = ProASP(progdir)
    has_forbid = "nogood_" in open(os.path.join(progdir, "to_compile.asp")).read()
    files = sorted(glob(os.path.join(dump_dir, "shot-*.lp")))
    if not files:
        xc.die(f"no shot-*.lp dumps in {dump_dir}")
    total, done = 0.0, 0
    for k, f in enumerate(files, 1):
        facts = []
        for l in open(f):
            l = l.strip()
            if not l or l.startswith("%"):
                continue
            m = UNIT_CONSTRAINT.match(l)
            if m:
                if not has_forbid:
                    xc.die(f"{os.path.basename(f)} adds a constraint; use the coloring-forbid program")
                facts.append(f"nogood_{m.group(1)}({m.group(2)}).")
            elif ":-" not in l:
                facts.append(l)
        secs, st, _ = s.solve("\n".join(facts) + "\n")
        xc.emit_shot(k, secs, st, os.path.basename(f))
        if st not in ("SAT", "UNSAT"):
            break
        total += secs
        done += 1
    finish(s, total, done, len(files))


def bench_reach(progdir, enc_path, edges_path, shots):
    """Base + one edge per shot (the paper protocol, shots+1 solves). The encoding's facts (start/1) are data."""
    s = ProASP(progdir)
    facts = "".join(l for l in open(enc_path) if l.strip() and not l.startswith("%") and ":-" not in l)
    edges = [l.strip() for l in open(edges_path) if l.startswith("edge(")]
    base = max(0, len(edges) - shots)
    total, done = 0.0, 0
    for k in range(0, shots + 1):
        cur = edges[:base + k]
        secs, st, _ = s.solve(facts + "\n".join(cur) + "\n")
        xc.emit_shot(k, secs, st, f"edges={len(cur)}")
        if st != "SAT":
            break
        total += secs
        done += 1
    finish(s, total, done, shots + 1)


def bench_hamilton(progdir, inst_path, max_shots):
    """Hamiltonian-cycle enumeration by rejection (tight layered reachability); forbidden cycles as DATA (forb(K), fe(K,X,Y)) for the fixed
    compiled constraint ':- forb(K), not differs(K).' (equivalent to one ground constraint per cycle)."""
    s = ProASP(progdir)
    inst = open(inst_path).read()
    # ProASP checks no positive loops, so reachability must be tight: layered reach(V,I) over the steps 0..n given
    # as data (zero/1, succ/2), see ext/proasp/hamilton. A self-supporting reach/1 accepts disjoint subcycles.
    n = len(set(re.findall(r"\bv\((\d+)\)", inst)))
    inst += "zero(0).\n" + "".join(f"succ({i},{i + 1}).\n" for i in range(n))
    forbids, total, done, answers, finished = "", 0.0, 0, 0, False
    for k in range(1, max_shots + 1):
        secs, st, model = s.solve(inst + forbids)
        xc.emit_shot(k, secs, st)
        if st not in ("SAT", "UNSAT"):
            break
        total += secs
        done += 1
        if st == "UNSAT":
            finished = True
            break
        answers += 1
        forbids += f"forb({k}).\n" + "".join(f"fe({k},{a},{b}).\n" for a, b in atoms(model, "in"))
    print(f"RESULT_ANSWERS={answers}")
    print(f"RESULT_FINISHED={1 if finished else 0}")
    finish(s, total, done, done if finished else max_shots)


def bench_queens(progdir, shot_dir):
    """Incremental n-Queens: the cumulative board facts of examples/queens/gen_queens.py per shot."""
    s = ProASP(progdir)
    files = sorted(glob(os.path.join(shot_dir, "shot-*.add.lp")), key=lambda f: int(re.findall(r"shot-(\d+)", f)[-1]))
    if not files:
        xc.die(f"no shot-*.add.lp in {shot_dir}")
    facts, total, done = "", 0.0, 0
    for k, f in enumerate(files, 1):
        facts += open(f).read()
        secs, st, _ = s.solve(facts)
        xc.emit_shot(k, secs, st)
        if st not in ("SAT", "UNSAT"):
            break
        total += secs
        done += 1
    finish(s, total, done, len(files))


def bench_cutedge(progdir, edges_path, shots):
    s = ProASP(progdir)
    active = [(int(a), int(b)) for a, b in re.findall(r"edge\((\d+)\s*,\s*(\d+)\)\.", open(edges_path).read())]
    total, done = 0.0, 0
    for k in range(1, shots + 1):
        secs, st, model = s.solve("".join(f"edge({a},{b}).\n" for a, b in active))
        picks = sorted((int(a), int(b)) for a, b in atoms(model, "delete"))
        xc.emit_shot(k, secs, st, f"active={len(active)} cut={picks[0] if picks else None}")
        if st != "SAT":
            break
        total += secs
        done += 1
        if not picks:
            break
        if k < shots:
            active.remove(picks[0])
    finish(s, total, done, shots)


def bench_once(progdir, facts_path):
    s = ProASP(progdir)
    secs, st, model = s.solve(open(facts_path).read())
    xc.emit_shot(1, secs, st, f"model_atoms={len(ATOM.findall(model or ''))}")
    finish(s, secs if st in ("SAT", "UNSAT") else 0.0, 1 if st in ("SAT", "UNSAT") else 0, 1)


def gardener_world(w, h, walls):
    """Arithmetic-free world facts (ProASP grammar): free/wall, nb/5 neighbour table, succ/2, next/2."""
    d = {1: (0, 1), 2: (0, -1), 3: (1, 0), 4: (-1, 0)}
    out = ["zero(0)."] + [f"dir({i})." for i in range(1, 5)] + [f"step({t})." for t in range(1, h + 1)]
    out += [f"next({t - 1},{t})." for t in range(1, h + 1)]
    out += [f"succ({i},{i + 1})." for i in range(0, w + 1)]
    for c in range(1, w + 1):
        for r in range(1, w + 1):
            out.append(f"wall({c},{r})." if (c, r) in walls else f"free({c},{r}).")
            for k, (dc, dr) in d.items():
                out.append(f"nb({c},{r},{k},{c + dc},{r + dr}).")
    for c in range(0, w + 2):
        out.append(f"wall({c},0). wall({c},{w + 1}).")
    for r in range(1, w + 1):
        out.append(f"wall(0,{r}). wall({w + 1},{r}).")
    return "\n".join(out) + "\n"


def bench_gardener(progdir, w, h, nf, shots, seed, spec, traj_path=None):
    import gardener_window as gw
    gard, frogs, walls = gw.read_instance(spec)
    traj = gw.read_traj(traj_path, nf) if traj_path else None
    if traj:
        shots = min(shots, len(traj))
    rng = random.Random(seed)
    s = ProASP(progdir)
    world = gardener_world(w, h, walls)
    total, done = 0.0, 0
    plans_out = os.environ.get("PROASP_PLANS_OUT")
    pf = open(plans_out, "w") if plans_out else None
    for k in range(shots):
        secs, st, model = s.solve(world + gw.anchor_facts(gard, frogs))
        plan = {int(t): int(dd) for t, dd in atoms(model, "move")}
        if st == "SAT" and sorted(plan) != list(range(1, h + 1)):
            st = f"ERROR(bad plan {sorted(plan)})"
        xc.emit_shot(k, secs, st, f"gard={gard}")
        if st != "SAT":
            break
        if pf:
            pf.write(f"{gard[0]} {gard[1]} " + " ".join(f"{c} {r}" for c, r in frogs) + " | "
                     + " ".join(str(plan[t]) for t in range(1, h + 1)) + "\n")
        total += secs
        done += 1
        d = traj[k][0] if traj else plan[1]
        gard, frogs, cap = gw.step_world(gard, frogs, d, w, walls, rng, traj[k][1] if traj else None)
        if cap:
            print(f"shot {k}: CAPTURE")
            break
    if pf:
        pf.close()
    print(f"RESULT mode=proasp survived={done}/{shots} totalSolve={total:.3f}")
    finish(s, total, done, shots)


def main():
    if len(sys.argv) < 4:
        xc.die(__doc__)
    b, prog, a = sys.argv[1], sys.argv[2], sys.argv[3:]
    if b == "groundexp":
        bench_groundexp(prog, a[0], int(a[1]))
    elif b == "coloring":
        bench_coloring(prog, a[0])
    elif b == "cutedge":
        bench_cutedge(prog, a[0], int(a[1]))
    elif b == "once":
        bench_once(prog, a[0])
    elif b == "reach":
        bench_reach(prog, a[0], a[1], int(a[2]))
    elif b == "hamilton":
        bench_hamilton(prog, a[0], int(a[1]))
    elif b == "queens":
        bench_queens(prog, a[0])
    elif b == "gardener":
        bench_gardener(prog, int(a[0]), int(a[1]), int(a[2]), int(a[3]), int(a[4]), a[5], a[6] if len(a) > 6 else None)
    else:
        xc.die(f"unknown benchmark {b}")


if __name__ == "__main__":
    main()
