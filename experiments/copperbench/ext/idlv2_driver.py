#!/usr/bin/env python3
"""Incremental-DLV2 driver: ONE long-lived incremental-dlv2 process per run, driven interactively through
its XML command protocol on stdin, own-sequence per benchmark (the next shot's input depends on the
current model, exactly as in the Alpha/clingo drivers).

Protocol (bin/incremental-dlv2 from github.com/DeMaCS-UNICAL/FullIncr-LPNMR-Results, see its template.xml):
    <load path="rules.lp"/>                      rules: fixed after the first <run/>
    <load background="true" path="facts.lp"/>    persistent facts
    <load path="shotfacts.lp"/>  <run/>          per-run facts: FORGOTTEN after the next <run/>
PITFALL: any fact that is not loaded with background="true" -- including facts written inside the rules
file (e.g. `start(1).`, `dir(1..4).`) -- disappears after the next <run/>. All persistent facts therefore
go into background files here; per-shot-only facts (Cutedge's current edge set, Gardener's anchors) are
re-supplied each run, which is also how the system expresses fact retraction.

Timing: --istats prints "ITERATION;LOAD_TIME;GROUND;SOLVE;TIME;MEMORY" per run on stderr; the reported
total is the sum of TIME (the system's own per-iteration time), as in the rebuttal. The driver also prints
the per-run wall time it observed (includes pipe/emulation overhead).

Usage (binary command from $IDLV2_CMD, default "incremental-dlv2"; e.g. ext/idlv2-docker.sh on a Mac):
  idlv2_driver.py groundexp <encoding.lp> <dom.lp> <shots> <maxAS>
  idlv2_driver.py cutedge   <encoding.lp> <edges.lp> <shots>
  idlv2_driver.py reach     <encoding.lp> <edges.lp> <shots>          (base + 1 edge/shot, shots+1 runs)
  idlv2_driver.py coloring  <dumpDir>                                  (Alpha's per-shot dumps, any stream)
  idlv2_driver.py hamilton  <encoding.lp> <instance.lp> <maxShots>     (cycle enumeration by rejection)
  idlv2_driver.py queens    <shotDir>                                  (examples/queens/gen_queens.py output)
  idlv2_driver.py gardener  <W> <h> <frogs> <shots> <seed> <spec> [trajectory]
Env: EXT_SHOT_TIMEOUT (default 1800), EXT_TMPDIR (must be visible to the binary, e.g. a mounted dir).
"""
import os
import queue
import random
import re
import shlex
import subprocess
import sys
import tempfile
import threading
import time
from glob import glob

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import extcommon as xc  # noqa: E402

IDLV2_CMD = shlex.split(os.environ.get("IDLV2_CMD", "incremental-dlv2"))
STATS_RE = re.compile(r"^(\d+);([0-9.eE+-]+);([0-9.eE+-]+);([0-9.eE+-]+);([0-9.eE+-]+);(\S*)\s*$")
ATOM_RE = {
    "sel": re.compile(r"\bsel\((\w+)\)"),
    "delete": re.compile(r"\bdelete\((\d+),(\d+)\)"),
    "move": re.compile(r"\bmove\((\d+),(\d+)\)"),
    "in": re.compile(r"\bin\((\d+),(\d+)\)"),
}


class IDLV:
    def __init__(self, n_models):
        self.tmp = tempfile.mkdtemp(prefix="idlv2-", dir=os.environ.get("EXT_TMPDIR"))
        self.nfile = 0
        cmd = IDLV2_CMD + ["--istats", "-n", str(n_models)]
        print(f"  cmd: {' '.join(cmd)}", flush=True)
        self.p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                  text=True, bufsize=1)
        self.out, self.err = queue.Queue(), queue.Queue()
        for stream, q in ((self.p.stdout, self.out), (self.p.stderr, self.err)):
            threading.Thread(target=self._pump, args=(stream, q), daemon=True).start()
        self.iteration = 0
        self.tot = {"time": 0.0, "load": 0.0, "ground": 0.0, "solve": 0.0, "wall": 0.0}
        self.stderr_tail = []

    @staticmethod
    def _pump(stream, q):
        for line in stream:
            q.put(line)
        q.put(None)

    def write(self, text):
        self.nfile += 1
        path = os.path.join(self.tmp, f"f{self.nfile:05d}.lp")
        with open(path, "w") as fh:
            fh.write(text)
        return path

    def load(self, text, background=False):
        path = self.write(text)
        bg = ' background="true"' if background else ""
        self.p.stdin.write(f'<load{bg} path="{path}" />\n')

    def run(self, timeout=None):
        """Issue <run/>; return (status, stats dict or None, models list)."""
        timeout = xc.SHOT_TIMEOUT if timeout is None else timeout
        t0 = time.time()
        try:
            self.p.stdin.write("<run />\n")
            self.p.stdin.flush()
        except BrokenPipeError:
            return "CRASH", None, []
        stats = None
        while stats is None:
            left = timeout - (time.time() - t0)
            if left <= 0:
                self.kill()
                return "TIMEOUT", None, []
            try:
                line = self.err.get(timeout=min(left, 1.0))
            except queue.Empty:
                if self.p.poll() is not None:
                    break
                continue
            if line is None:
                break
            m = STATS_RE.match(line.strip())
            if m and int(m.group(1)) == self.iteration:
                stats = {"load": float(m.group(2)), "ground": float(m.group(3)), "solve": float(m.group(4)),
                         "time": float(m.group(5)), "mem": m.group(6)}
            elif not line.startswith("ITERATION"):
                self.stderr_tail = (self.stderr_tail + [line.rstrip()])[-20:]
        wall = time.time() - t0
        if stats is None:
            rc = self.p.wait()
            # rc 137 = SIGKILL: under Docker --memory this is the container memory limit (OOM kill).
            return (f"KILLED(rc={rc})" if rc in (137, -9) else f"CRASH(rc={rc})"), None, []
        models, idle_since = [], time.time()
        while time.time() - idle_since < 0.3:
            try:
                line = self.out.get(timeout=0.05)
            except queue.Empty:
                continue
            if line is None:
                break
            idle_since = time.time()
            if line.startswith("{"):
                models.append(line.strip())
        self.iteration += 1
        stats["wall"] = wall
        for k in ("time", "load", "ground", "solve", "wall"):
            self.tot[k] += stats[k]
        return ("SAT" if models else "UNSAT"), stats, models

    def kill(self):
        try:
            self.p.kill()
        except Exception:
            pass

    def close(self):
        try:
            self.p.stdin.close()
            self.p.wait(timeout=10)
        except Exception:
            self.kill()


def shot_line(k, st, stats, extra=""):
    if stats:
        xc.emit_shot(k, stats["time"], st, f"[load {stats['load']:.3f} ground {stats['ground']:.3f} "
                                           f"solve {stats['solve']:.3f} wall {stats['wall']:.3f}] {extra}")
    else:
        print(f"shot {k}: - {st} {extra}", flush=True)


def finish(s, done, requested, label="idlv2"):
    t = s.tot
    print(f"  sums: TIME {t['time']:.3f}s = load {t['load']:.3f} + ground {t['ground']:.3f} + solve "
          f"{t['solve']:.3f}; observed wall {t['wall']:.3f}s", flush=True)
    if s.stderr_tail:
        print("  stderr tail: " + " | ".join(s.stderr_tail[-5:]))
    s.close()
    xc.emit_total(label, t["time"], done, requested, 0.0)


def strip_facts(text):
    """(rules, facts) split of a program text: lines ending in '.' without ':-' and not starting with
    '%' are facts. Sufficient for the benchmark encodings here (one statement per line)."""
    rules, facts = [], []
    for line in text.splitlines():
        s = line.strip()
        if not s or s.startswith("%"):
            continue
        (facts if (":-" not in s and s.endswith(".")) else rules).append(s)
    return "\n".join(rules) + "\n", "\n".join(facts) + "\n"


def bench_groundexp(enc_path, dom_path, shots, max_as):
    rules, facts = strip_facts(open(enc_path).read())
    s = IDLV(max_as)
    # Per-shot forbids as DATA for one fixed constraint (rules are fixed after the first run); equivalent
    # to the paper's ":- p(e,e,e,e,e,e)." since p(e,..,e) holds iff sel(e).
    s.load(rules + ":- p(X,X,X,X,X,X), forbid(X).\n")
    s.load(facts + open(dom_path).read(), background=True)
    done = 0
    for k in range(1, shots + 1):
        st, stats, models = s.run()
        found = []
        for m in models:
            for e in ATOM_RE["sel"].findall(m):
                if e not in found:
                    found.append(e)
        shot_line(k, st, stats, f"models={len(models)} forbid={found}")
        if stats is None:
            break
        done += 1
        if not found:
            print("  (no selected element to forbid: stopping)")
            break
        s.load("".join(f"forbid({e}).\n" for e in found), background=True)
    finish(s, done, shots)


def parse_edges(path):
    return [(int(a), int(b)) for a, b in re.findall(r"edge\((\d+)\s*,\s*(\d+)\)\.", open(path).read())]


def bench_cutedge(enc_path, edges_path, shots):
    rules, facts = strip_facts(open(enc_path).read())
    active = parse_edges(edges_path)
    s = IDLV(1)
    s.load(rules)
    if facts.strip():
        s.load(facts, background=True)
    done, cuts = 0, []
    for k in range(1, shots + 1):
        # The current edge set is per-run input: an edge not re-supplied is retracted.
        s.load("".join(f"edge({a},{b}).\n" for a, b in active))
        st, stats, models = s.run()
        picks = sorted((int(a), int(b)) for a, b in ATOM_RE["delete"].findall(models[0])) if models else []
        shot_line(k, st, stats, f"active={len(active)} cut={picks[0] if picks else None}")
        if stats is None:
            break
        done += 1
        if not picks:
            break
        if k < shots:
            active.remove(picks[0])
            cuts.append(picks[0])
    print(f"  cut sequence: {cuts}")
    finish(s, done, shots)


def bench_reach(enc_path, edges_path, shots):
    rules, facts = strip_facts(open(enc_path).read())
    edges = [l.strip() for l in open(edges_path) if l.startswith("edge(")]
    base = max(0, len(edges) - shots)
    s = IDLV(1)
    s.load(rules)
    s.load(facts + "\n".join(edges[:base]) + "\n", background=True)
    done = 0
    for k in range(0, shots + 1):
        if k > 0:
            s.load(edges[base + k - 1] + "\n", background=True)
        st, stats, _ = s.run()
        shot_line(k, st, stats, f"edges={base + k}")
        if stats is None:
            break
        done += 1
    finish(s, done, shots + 1)


UNIT_CONSTRAINT = re.compile(r"^:-\s*(\w+)\(([^()]*)\)\s*\.$")


def dump_stream(dump_dir):
    """Read Alpha's per-shot program dumps (shot-*.lp, full programs) as (base rules, [(facts, unit-constraint
    facts)]). Rules are fixed after the first run, so the unit constraints a later shot adds (coloring's
    constrain edit, ':- c3(17).') become DATA for one fixed constraint per predicate: fact nogood_c3(17) and
    rule ':- nogood_c3(X), c3(X).'. Any other rule a later shot adds is not expressible and stops the run."""
    files = sorted(glob(os.path.join(dump_dir, "shot-*.lp")))
    if not files:
        xc.die(f"no shot-*.lp dumps in {dump_dir}")
    base_rules, shots, preds = None, [], set()
    for f in files:
        rules, facts = strip_facts(open(f).read())
        plain, units = [], set()
        for r in rules.splitlines():
            m = UNIT_CONSTRAINT.match(r.strip())
            if m and "," not in m.group(2):
                units.add(f"nogood_{m.group(1)}({m.group(2)}).")
                preds.add(m.group(1))
            elif r.strip():
                plain.append(r.strip())
        if base_rules is None:
            base_rules = plain
        elif plain != base_rules:
            xc.die(f"{os.path.basename(f)} changes a rule other than a unit constraint: not expressible here")
        shots.append((set(facts.split("\n")) - {""}, units))
    rules = "\n".join(base_rules) + "\n" + "".join(f":- nogood_{p}(X), {p}(X).\n" for p in sorted(preds))
    return rules, shots, files


def bench_coloring(dump_dir):
    """Any coloring stream (mix, grow, rotate) from the dumps. A fact that is never retracted later is loaded
    once as background; a fact that is retracted at some shot is re-supplied as per-run input in every shot
    where it holds (the system's way of expressing retraction, as for Cutedge). Unit constraints: dump_stream."""
    rules, shots, files = dump_stream(dump_dir)
    volatile = set()
    for i in range(1, len(shots)):
        volatile |= shots[i - 1][0] - shots[i][0]
    print(f"  {len(volatile)} facts are retracted at some shot (per-run input), "
          f"{sum(len(u) for _, u in shots[-1:])} unit constraints by the last shot", flush=True)
    s = IDLV(1)
    s.load(rules)
    loaded = set()
    done = 0
    for k, ((facts, units), f) in enumerate(zip(shots, files), 1):
        new_bg = sorted((facts - volatile - loaded) | (units - loaded))
        if new_bg:
            s.load("\n".join(new_bg) + "\n", background=True)
            loaded |= set(new_bg)
        # Always load a per-run file: a run without one (once every retractable fact is gone) never returns.
        cur_vol = sorted(facts & volatile) or ["idlv2_perrun_placeholder."]
        s.load("\n".join(cur_vol) + "\n")
        st, stats, _ = s.run()
        shot_line(k, st, stats, os.path.basename(f))
        if stats is None:
            break
        done += 1
    finish(s, done, len(files))


def bench_hamilton(enc_path, inst_path, max_shots):
    """Hamiltonian-cycle enumeration by rejection. Rules are fixed after the first run, so the forbidden cycles
    are DATA for one fixed constraint: cycle K is forb(K) + its edges fe(K,X,Y), and
        differs(K) :- fe(K,X,Y), not in(X,Y).      :- forb(K), not differs(K).
    which is equivalent to the ground constraint ':- in(e1), ..., in(en).' the other systems add per cycle."""
    rules, facts = strip_facts(open(enc_path).read())
    s = IDLV(1)
    s.load(rules + "differs(K) :- fe(K,X,Y), not in(X,Y).\n:- forb(K), not differs(K).\n")
    s.load(facts + open(inst_path).read(), background=True)
    done, answers, finished = 0, 0, False
    for k in range(1, max_shots + 1):
        st, stats, models = s.run()
        shot_line(k, st, stats)
        if stats is None:
            break
        done += 1
        if st == "UNSAT":
            finished = True
            break
        answers += 1
        cyc = ATOM_RE["in"].findall(models[0])
        s.load(f"forb({k}).\n" + "".join(f"fe({k},{a},{b}).\n" for a, b in cyc), background=True)
    print(f"RESULT_ANSWERS={answers}")
    print(f"RESULT_FINISHED={1 if finished else 0}")
    finish(s, done, done if finished else max_shots)


def bench_queens(shot_dir):
    """Incremental n-Queens: the rules of base.lp once, each shot's new board facts as background."""
    files = sorted(glob(os.path.join(shot_dir, "shot-*.add.lp")), key=lambda f: int(re.findall(r"shot-(\d+)", f)[-1]))
    if not files:
        xc.die(f"no shot-*.add.lp in {shot_dir}")
    s = IDLV(1)
    s.load(open(os.path.join(shot_dir, "base.lp")).read())
    done = 0
    for k, f in enumerate(files, 1):
        s.load(open(f).read(), background=True)
        st, stats, _ = s.run()
        shot_line(k, st, stats)
        if stats is None:
            break
        done += 1
    finish(s, done, len(files))


def bench_gardener(w, h, nf, shots, seed, spec, traj_path=None):
    import gardener_window as gw
    gard, frogs, walls = gw.read_instance(spec)
    traj = gw.read_traj(traj_path, nf) if traj_path else None
    if traj:
        shots = min(shots, len(traj))
    rng = random.Random(seed)
    rules, dirstep = gw.split_rules_facts(w, h, nf)
    s = IDLV(1)
    s.load(rules)
    s.load(dirstep + gw.wall_facts(w, walls), background=True)
    done = 0
    for k in range(shots):
        s.load(gw.anchor_facts(gard, frogs))  # per-run: replaced by the next shot's anchors
        st, stats, models = s.run()
        plan = {int(t): int(d) for t, d in ATOM_RE["move"].findall(models[0])} if models else {}
        if st == "SAT" and 1 not in plan:
            st = "ERROR(no move(1,_))"
        shot_line(k, st, stats, f"gard={gard}")
        if st != "SAT":
            break
        done += 1
        d = traj[k][0] if traj else plan[1]
        gard, frogs, cap = gw.step_world(gard, frogs, d, w, walls, rng, traj[k][1] if traj else None)
        if cap:
            print(f"shot {k}: CAPTURE")
            break
    print(f"RESULT mode=idlv2 survived={done}/{shots} totalSolve={s.tot['time']:.3f}")
    finish(s, done, shots)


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
