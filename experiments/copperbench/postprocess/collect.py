#!/usr/bin/env python3
"""Collect the copperbench results of the benchmark matrix (experiments/copperbench/matrix) into CSVs and LaTeX tables.

Usage (from wherever the copperbench <job>/ output folders live, normally RUN_DIR):
    python3 experiments/copperbench/postprocess/collect.py [--results-dir .] [--summary] [DOMAIN ...]

Every run is keyed by the domain, configuration and instance its wrapper ANNOUNCED (RESULT_BENCH / RESULT_CONFIG /
RESULT_INSTANCE), so jobs that setup.sh split by a row filter (e.g. groundexp.c3-1) join their domain. A run's time is
the solver's own overall runtime (RESULT_SECONDS, summed over shots, excluding JVM startup). A run without it stopped
early on its own (Unfinished: early UNSAT, a per-shot cap inside a driver, a partial external run) or was killed by
runsolver: Timeout or Memout, whichever cap it hit, read from the runsolver log.

Aggregation per (domain, size row, configuration): the median over repeated runs of one seeded instance, then the MEAN
over the size's seeds (the paper averages over 10 random instances). A cell with some seeds unfinished shows the mean
over the finished ones and the number that failed in brackets; with none finished, the failure kind.

Outputs (into the results dir):
    results_long.csv     one row per run: domain, config, instance, seconds, status
    results_wide.csv     one row per (domain, size row): mean and sample sd for every configuration
    results_summary.csv  one row per (domain, size, config): samples, completed, mean/sd/min/max, failure kinds, flags
    tables.tex           per domain up to three tables (a table only shows configurations that ran on the domain):
                           main     Alpha rebuilt / AlphaInc / clingo rebuilt / clingo MSS (the paper's tables)
                           ladder   the retention ladder none / (dropall) / selective / completion / closedworld
                           systems  AlphaInc against clingo MSS, DLV2, Incremental-DLV2 and ProASP
                         each twice: main-text version (means) and appendix version (means with sd subscripts)
"""
import argparse
import csv
import os
import re
import statistics
import sys
from glob import glob

HERE = os.path.dirname(os.path.abspath(__file__))
SIZES_DIR = os.path.dirname(HERE)

# Every configuration of the matrix, in the column order of results_wide.csv.
ALL_CONFIGS = ["alpha-rebuilt", "alpha-nsonly", "alpha-dropall", "alpha-selective", "alpha-completion", "alpha-mss",
               "clingo-rebuilt", "clingo-mss", "clingo-mss-step-act", "dlv2-rebuilt", "idlv2", "proasp",
               "proasp-selforbid"]

# The three table kinds: (configuration, column header, group header). Consecutive columns of one group share a
# \multicolumn group header; when every column of a group shows the same failure kind, the cells merge.
TABLES = {
    "main": [("alpha-rebuilt", "Rebuilt", "Alpha"), ("alpha-mss", "AlphaInc", "Alpha"),
             ("clingo-rebuilt", "Rebuilt", "clingo"), ("clingo-mss", "MSS", "clingo")],
    "ladder": [("alpha-nsonly", "none", "AlphaInc, learned nogoods kept"),
               ("alpha-dropall", "dropall", "AlphaInc, learned nogoods kept"),
               ("alpha-selective", "selective", "AlphaInc, learned nogoods kept"),
               ("alpha-completion", "completion", "AlphaInc, learned nogoods kept"),
               ("alpha-mss", "closedworld", "AlphaInc, learned nogoods kept")],
    "systems": [("alpha-mss", "AlphaInc", ""), ("clingo-mss", "MSS", "clingo"),
                ("clingo-mss-step-act", "MSS step", "clingo"), ("dlv2-rebuilt", "DLV2", ""),
                ("idlv2", "I-DLV2", ""), ("proasp", "ProASP", "ProASP"), ("proasp-selforbid", "sel", "ProASP")],
}
TABLE_CAPTION = {
    "main": "",
    "ladder": r" Retention ladder: which learned nogoods AlphaInc keeps across shots "
              r"(closedworld is AlphaInc as in the main table).",
    "systems": r" Comparison with other systems (DLV2: a fresh process per shot; I-DLV2: Incremental-DLV2; "
               r"ProASP: compiled once, one process per shot).",
}


def read_sizes(domain):
    """The size rows of <domain>.sizes as lists of strings (comments and blank lines skipped)."""
    path = os.path.join(SIZES_DIR, f"{domain}.sizes")
    if not os.path.exists(path):
        return []
    return [l.split() for l in open(path) if l.strip() and not l.lstrip().startswith("#")]


# Per domain: how a size row maps to the instance key its wrapper announces (without the -s<seed> suffix), the row's
# label and extra columns in the table, and the table's headers and caption.
DOMAINS = {
    "groundexp": {
        "key": lambda r: f"{r[0]}-{r[1]}-as{r[2]}", "label": lambda r: r[0], "extra": lambda r: [r[1], r[2]],
        "row_head": r"$|\mathit{dom}|$", "extra_head": ["Shots", r"$\mathit{maxAS}$"],
        "caption": r"Ground explosion, model-dependent forbid-all (up to $\mathit{maxAS}$ answer sets per shot; "
                   r"ProASP prints one model, so it runs the $\mathit{maxAS}=1$ rows only).",
    },
    "cutedge": {
        "key": lambda r: f"{r[0]}-{r[1]}", "label": lambda r: f"{r[0]}/{r[1]}", "extra": lambda r: [],
        "row_head": r"$|V|/E_\%$", "extra_head": [], "caption": "Cutedge benchmark results.",
    },
    "reach": {
        "key": lambda r: f"{r[0]}-{r[1]}-{r[2]}", "label": lambda r: f"{r[0]}/{r[1]}", "extra": lambda r: [r[2]],
        "row_head": r"$|V|/E_{mult}$", "extra_head": ["Shots"],
        "caption": "Reachability benchmark results (full base + one edge per shot).",
    },
    "coloring": {
        "key": lambda r: f"{r[0]}-{r[1]}",
        "label": lambda r: f"{r[0]}/{r[1]}" + (r"$^{\dagger}$" if r[:2] == ["10", "40"] else ""),
        "extra": lambda r: [], "row_head": r"$|V|/|E|$", "extra_head": [],
        "caption": "Graph $5$-coloring benchmark results (mixed edits).",
        "footnote": r"$^{\dagger}$ UNSAT on every shot",
    },
    "coloring-grow": {
        "key": lambda r: f"{r[0]}-{r[1]}-{r[2]}", "label": lambda r: f"{r[0]}/{r[1]}", "extra": lambda r: [r[2]],
        "row_head": r"$|V|/|E|$", "extra_head": ["Shots"],
        "caption": r"Graph $5$-coloring monotone-growth benchmark results "
                   r"(\texttt{grow}: each shot adds one pendant vertex and edge).",
    },
    "gardener": {
        "key": lambda r: f"{r[0]}-{r[1]}-{r[2]}-{r[3]}", "label": lambda r: f"{r[0]}/{r[2]}",
        "extra": lambda r: [r[1]], "row_head": r"$W$/frogs", "extra_head": ["$h$"],
        "caption": r"Gardener: receding-horizon conformant planning ($W{\times}W$ garden, "
                   r"10\% walls, 20 shots; skittish frogs at ${\sim}2\%$ and ${\sim}5\%$ of $W$ "
                   r"placed uniformly at distance ${\geq}5$; lookahead horizon $h$).",
    },
    "hamilton": {
        "key": lambda r: f"{r[0]}-{r[1]}", "label": lambda r: f"{r[0]}/{r[1]}", "extra": lambda r: [],
        "row_head": r"$n/m$", "extra_head": [],
        "caption": r"Hamiltonian-cycle enumeration by rejection (each shot forbids the cycle found before, "
                   r"until UNSAT; $n$ vertices, $m$ edges incl.\ a planted cycle).",
    },
    "staffing": {
        # rows: P (candidates per lead; 30 leads, so H has 30P people)
        "key": lambda r: f"p{r[0]}", "label": lambda r: r[0], "extra": lambda r: [str(30 * int(r[0]))],
        "row_head": "$P$", "extra_head": ["people"],
        "caption": r"Staffing and scheduling under conflict-edge rotation (120 roles 5-coloured into time slots, "
                   r"30 lead roles staffed from pools of $P$ candidates, no 6 chosen people pairwise acquainted in "
                   r"$H \sim G(30P, 0.43)$; each of 20 shots rotates 5 conflict edges).",
    },
    "queens": {
        "key": lambda r: f"{r[0]}-{r[1]}", "label": lambda r: f"{r[0]}..{r[1]}", "extra": lambda r: [],
        "row_head": "board sizes", "extra_head": [],
        "caption": r"Incremental $n$-Queens (clingo's \texttt{incqueens}; one shot per board size).",
    },
}


RE_KV = {k: re.compile(rf"^RESULT_{k}=(.*)$", re.M)
         for k in ("BENCH", "CONFIG", "INSTANCE", "SECONDS", "SURVIVED", "UNFINISHED", "SHOTS_DONE",
                   "SPURIOUS_UNSAT", "PEAK_RSS_MB", "TRAJ_SHA", "LIVE_UNSAT", "LIVE_TIMEOUTS", "ANSWERS")}

# A run that finishes emits its own RESULT_SECONDS. A run that produced none was killed -- by
# runsolver hitting a cap, or by the OS/SLURM OOM-killer. runsolver enforces a wall-clock time limit
# (-W) whose value it echoes in the startup preamble and whose actual it reports at the end:
#     Enforcing wall clock limit ...: <N> seconds        Real time (s): <wall>
# Only a clear "ran (almost) to the wall limit" signature is a Timeout; every other kill is treated
# as a Memout (RSS at the cap, or an OOM-kill that bypassed runsolver's soft accounting and left no
# clean summary). Parsing the *enforced* wall limit per run keeps this correct whatever -W actually is.
RE_REAL = re.compile(r"^Real time \(s\):\s*([0-9.]+)", re.M)
RE_WALL_LIMIT = re.compile(r"Enforcing wall clock limit[^:]*:\s*(\d+)\s*seconds")

WALL_HIT = 0.95   # wall time >= this fraction of the enforced wall limit => Timeout


def _read(path):
    try:
        with open(path, "r", errors="replace") as fh:
            return fh.read()
    except OSError:
        return ""


def classify_failure(blob):
    """Classify a killed run (no RESULT_SECONDS) as Timeout / Memout from the runsolver log. Only a
    clear ran-to-the-wall-limit signature counts as Timeout; every other kill (RSS at the cap, or an
    early death / OOM-kill that bypassed runsolver's soft accounting) is reported as Memout."""
    real = RE_REAL.search(blob)
    wlim = RE_WALL_LIMIT.search(blob)
    wall = float(real.group(1)) if real else None
    wall_limit = int(wlim.group(1)) if wlim else None    # seconds
    # Ran (almost) to the wall limit -> Timeout (a memout would have been killed earlier).
    if wall is not None and wall_limit and wall >= WALL_HIT * wall_limit:
        return "Timeout"
    return "Memout"  # anything else that got killed -> treat as running out of memory


def _last(key, text):
    m = RE_KV[key].findall(text)
    return m[-1].strip() if m else None


def run_flags(stdout):
    """Diagnostic RESULT_ lines a wrapper may print besides the time (ext wrappers; gardener survival)."""
    flags = {}
    for k in ("SURVIVED", "SHOTS_DONE", "SPURIOUS_UNSAT", "PEAK_RSS_MB", "TRAJ_SHA", "LIVE_UNSAT", "LIVE_TIMEOUTS",
              "ANSWERS"):
        v = _last(k, stdout)
        if v is not None:
            flags[k] = v
    return flags


def is_unfinished(stdout):
    """The wrapper ran to completion but the solver stopped before the last shot (gardener early UNSAT,
    an ext driver's partial RESULT_SHOTS_DONE, a per-shot cap inside the driver). Such runs used to be
    classified as Memout (no runsolver wall-limit signature); they are now their own status."""
    if _last("UNFINISHED", stdout):
        return True
    for k in ("SURVIVED", "SHOTS_DONE"):
        v = _last(k, stdout)
        if v and "/" in v:
            a, b = v.split("/", 1)
            if a.strip() != b.strip():
                return True
    return False


# Ext drivers (extcommon.py): one "shot <k>: <s>s <STATUS> ..." line per shot, a "total <name> time: <s>s" line,
# and, when a groundexp forbid stream runs out of elements before the last requested shot, a stop marker. Alpha and
# clingo stop at the same point and report their time, so an ext run that stopped there is complete, not unfinished.
RE_EXT_SHOT = re.compile(r"^shot \d+: [0-9.]+s (\w+)", re.M)
RE_EXT_TOTAL = re.compile(r"^total [a-z0-9 -]+ time: ([0-9.]+)s", re.M)
RE_EXT_EXHAUSTED = re.compile(r"^\s*\((?:no selected element to forbid|empty selection: nothing to forbid)", re.M)


def ext_outcome(stdout):
    """(seconds, status) for an ext run without RESULT_SECONDS that the ext log explains, else None:
    the forbid stream ran out (complete, the driver's total time) or the driver's own per-shot cap
    (EXT_SHOT_TIMEOUT, just under runsolver's) or memory cap stopped a shot (Timeout / Memout)."""
    shots = RE_EXT_SHOT.findall(stdout)
    if not shots:
        return None
    if shots[-1] == "TIMEOUT":
        return None, "Timeout"
    if shots[-1] == "MEMOUT":
        return None, "Memout"
    total = RE_EXT_TOTAL.findall(stdout)
    if RE_EXT_EXHAUSTED.search(stdout) and total and all(s in ("SAT", "UNSAT") for s in shots):
        return float(total[-1]), "ok"
    return None


def parse_run(run_dir):
    """Return (config, instance, seconds_or_None, status) for one run<k>/ directory. A run with no
    RESULT_SECONDS either stopped early on its own (status Unfinished, see is_unfinished) or was killed by
    runsolver -> Timeout or Memout (whichever cap it hit first)."""
    stdout = _read(os.path.join(run_dir, "stdout.log"))
    cfg = RE_KV["CONFIG"].search(stdout)
    inst = RE_KV["INSTANCE"].search(stdout)
    secs = RE_KV["SECONDS"].search(stdout)
    config = cfg.group(1).strip() if cfg else None
    instance = inst.group(1).strip() if inst else None
    if secs:
        return config, instance, float(secs.group(1)), "ok"
    ext = ext_outcome(stdout)
    if ext:
        return config, instance, ext[0], ext[1]
    if is_unfinished(stdout):
        return config, instance, None, "Unfinished"
    blob = "".join(_read(p) for p in glob(os.path.join(run_dir, "*")) if os.path.isfile(p))
    return config, instance, None, classify_failure(blob)


def size_of(instance):
    """Strip the trailing -s<seed> sample suffix to get the instance-SIZE key of a .sizes row
    (e.g. "100-30-s42" -> "100-30", "1000-4000-10-s47" -> "1000-4000-10")."""
    return re.sub(r"-s\d+$", "", instance)


def sample_value(d):
    """One representative runtime for a single sample: median over its repeated runs, or None."""
    return statistics.median(d["secs"]) if d["secs"] else None


def cell(by_size, config, size, show_sd=False):
    """One table cell: mean seconds over the size's finished random samples, with a trailing
    ``(N)`` when N of the samples failed (e.g. ``1.23 (3)`` = mean of the 7 finished, 3 timed/mem-out
    — the bracket count does not distinguish the two). With ``show_sd`` (the appendix variant) the
    mean carries a ``$_{\\pm s}$`` subscript giving the sample standard deviation over the finished
    samples; the subscript is dropped when fewer than two samples finished (std undefined). If *every*
    sample failed, the failure kind (``Timeout`` or ``Memout``, whichever most samples hit) is shown
    instead. ``None`` means the config was not run there."""
    b = by_size.get((config, size))
    if b is None:
        return None  # config not run for this benchmark (e.g. coloring clingo-mss)
    n = b["n_samples"]
    finished = len(b["vals"])
    if finished == 0:
        # Every sample failed: report the kind most samples hit (tie -> Timeout, then Memout).
        counts = {k: b["status"].count(k) for k in ("Timeout", "Memout", "Unfinished")}
        return max(("Timeout", "Memout", "Unfinished"), key=lambda k: (counts[k], -("Timeout", "Memout", "Unfinished").index(k)))
    mean = statistics.mean(b["vals"])
    val = f"{mean:.2f}"
    if show_sd and finished >= 2:
        # Sample standard deviation over the finished random instances (the distributional / variation
        # measure surfaced only in the appendix tables). Skipped for n<2 (std undefined).
        val = rf"{mean:.2f}$_{{\pm{statistics.stdev(b['vals']):.2f}}}$"
    failed = n - finished
    if failed:
        val += f" ({failed})"  # mean over finished samples; N samples timed/mem-out
    return val


def sd_str(by_size, config, size):
    """Sample standard deviation (seconds, 2 dp) over a size's finished random samples for the extra
    per-column columns in results_wide.csv; "" when fewer than two finished or the config was not run."""
    b = by_size.get((config, size))
    if b is None or len(b["vals"]) < 2:
        return ""
    return f"{statistics.stdev(b['vals']):.2f}"


def collect_all(results_dir):
    """Every run under results_dir/*/**/run*/ (original AND ext benchmarks), keyed by the bench the wrapper
    ANNOUNCED (so e.g. groundexp-nsonly/ results join groundexp). Returns a list of run dicts."""
    runs = []
    for stdout_path in glob(os.path.join(results_dir, "*", "**", "run*", "stdout.log"), recursive=True):
        run_dir = os.path.dirname(stdout_path)
        stdout = _read(stdout_path)
        config, instance, secs, status = parse_run(run_dir)
        bench = _last("BENCH", stdout)
        if config is None or instance is None or bench is None:
            continue
        runs.append({"bench": bench, "config": config, "instance": instance, "size": size_of(instance),
                     "secs": secs, "status": status, "flags": run_flags(stdout), "dir": run_dir})
    return runs


def write_summary(results_dir, runs, echo=False):
    """results_summary.csv: one row per (announced bench, size, config) with the number of samples, how many
    COMPLETED all shots, mean / sample sd / min / max over the completed ones, the failure breakdown, and
    diagnostic flags (spurious UNSAT detections, live UNSAT shots, peak RSS, distinct replay trajectories).
    The mean is over completed samples only — n_completed says how many that is; never read a mean without it."""
    groups = {}
    for r in runs:
        groups.setdefault((r["bench"], r["size"], r["config"]), []).append(r)
    rows = []
    for (bench, size, config), rs in sorted(groups.items()):
        # one value per sample (median over repeated runs of the same instance)
        per_inst = {}
        for r in rs:
            per_inst.setdefault(r["instance"], []).append(r)
        vals, st = [], {"Timeout": 0, "Memout": 0, "Unfinished": 0}
        spurious = live_unsat = 0
        peaks, shas = [], set()
        for inst, rr in per_inst.items():
            ok = [r["secs"] for r in rr if r["secs"] is not None]
            if ok:
                vals.append(statistics.median(ok))
            else:
                st[rr[0]["status"]] = st.get(rr[0]["status"], 0) + 1
            for r in rr:
                f = r["flags"]
                spurious += 1 if f.get("SPURIOUS_UNSAT") else 0
                live_unsat += 1 if f.get("LIVE_UNSAT", "0") not in ("0", "") else 0
                if f.get("PEAK_RSS_MB"):
                    try:
                        peaks.append(float(f["PEAK_RSS_MB"]))
                    except ValueError:
                        pass
                if f.get("TRAJ_SHA"):
                    shas.add(f["TRAJ_SHA"])
        n = len(per_inst)
        rows.append([bench, size, config, n, len(vals),
                     f"{statistics.mean(vals):.3f}" if vals else "",
                     f"{statistics.stdev(vals):.3f}" if len(vals) >= 2 else "",
                     f"{min(vals):.3f}" if vals else "", f"{max(vals):.3f}" if vals else "",
                     st["Timeout"], st["Memout"], st["Unfinished"], spurious, live_unsat,
                     f"{max(peaks):.0f}" if peaks else "", len(shas) if shas else ""])
    header = ["bench", "size", "config", "n_samples", "n_completed", "mean_s", "sd_s", "min_s", "max_s",
              "n_timeout", "n_memout", "n_unfinished", "n_spurious_unsat", "n_runs_with_live_unsat",
              "max_peak_rss_mb", "n_distinct_traj"]
    path = os.path.join(results_dir, "results_summary.csv")
    with open(path, "w", newline="") as fh:
        w = csv.writer(fh)
        w.writerow(header)
        w.writerows(rows)
    print(f"wrote {path}  ({len(rows)} rows)")
    if echo:
        print(f"{'bench':<15} {'size':<16} {'config':<20} {'done':>7} {'mean':>10} {'sd':>9}  T/M/U  flags")
        for r in rows:
            flags = []
            if r[12]:
                flags.append(f"SPURIOUS_UNSAT x{r[12]}")
            if r[13]:
                flags.append(f"live-UNSAT runs x{r[13]}")
            if r[15] not in ("", 1):
                flags.append(f"{r[15]} distinct trajectories!")
            print(f"{r[0]:<15} {r[1]:<16} {r[2]:<20} {r[4]:>3}/{r[3]:<3} {r[5]:>10} {r[6]:>9}  "
                  f"{r[9]}/{r[10]}/{r[11]}  {' '.join(flags)}")
    for r in rows:
        if r[4] < r[3]:
            print(f"  note: {r[0]} {r[1]} {r[2]}: only {r[4]}/{r[3]} samples completed all shots "
                  f"(timeout {r[9]}, memout {r[10]}, unfinished {r[11]}) — mean is over the completed ones",
                  file=sys.stderr)


def check_answer_counts(runs):
    """Enumeration benchmarks (hamilton) print RESULT_ANSWERS: every FINISHED run of one instance must report the
    same number of answer sets, whatever the configuration. A mismatch is a soundness alarm."""
    per_inst = {}
    for r in runs:
        a = r["flags"].get("ANSWERS")
        if a is not None and r["secs"] is not None:
            per_inst.setdefault((r["bench"], r["instance"]), {}).setdefault(a.strip(), []).append(r["config"])
    bad = {k: v for k, v in per_inst.items() if len(v) > 1}
    for (bench, inst), counts in sorted(bad.items()):
        print(f"  ALARM: {bench} {inst}: answer counts differ across configs: {counts}", file=sys.stderr)
    if per_inst and not bad:
        print(f"answer counts agree on all {len(per_inst)} enumeration instances")


def by_size_of(runs, domain):
    """{(config, size): {'vals', 'n_samples', 'status'}} for one domain: per seeded instance the median over its runs,
    'vals' the finished samples, 'n_samples' all samples, 'status' every run's status (for the failure kind)."""
    per_inst = {}
    for r in runs:
        if r["bench"] == domain:
            per_inst.setdefault((r["config"], r["instance"]), []).append(r)
    by_size = {}
    for (config, instance), rs in per_inst.items():
        b = by_size.setdefault((config, size_of(instance)), {"vals": [], "n_samples": 0, "status": []})
        b["n_samples"] += 1
        ok = [r["secs"] for r in rs if r["secs"] is not None]
        if ok:
            b["vals"].append(statistics.median(ok))
        b["status"].extend(r["status"] for r in rs)
    return by_size


def latex_table(domain, kind, by_size, show_sd=False):
    """One table of one kind for one domain, or None when fewer than two of its configurations ran there."""
    spec = DOMAINS[domain]
    ran = {c for (c, _) in by_size}
    cols = [c for c in TABLES[kind] if c[0] in ran]
    if len(cols) < 2:
        return None
    rows = [r for r in read_sizes(domain) if any((c[0], spec["key"](r)) in by_size for c in cols)]
    if not rows:
        return None
    n_extra = len(spec["extra_head"])
    lead = 1 + n_extra
    caption = spec["caption"] + TABLE_CAPTION[kind]
    label = f"tab:{domain}" + ("" if kind == "main" else f"-{kind}")
    if show_sd:
        caption += r" Subscripts give the sample standard deviation over the randomly-seeded instances (seconds)."
        label += "-sd"
    # group spans over consecutive columns
    groups = []
    for i, (_, _, g) in enumerate(cols):
        if groups and groups[-1][0] == g:
            groups[-1][2] = i
        else:
            groups.append([g, i, i])
    out = [r"\begin{table}[t]", r"  \centering", r"  \small", rf"  \caption{{{caption}}}", rf"  \label{{{label}}}",
           rf"  \begin{{tabular}}{{r{'l' * n_extra}{'r' * len(cols)}}}", r"    \toprule"]
    if any(g for g, _, _ in groups):
        heads, rules = [], []
        for g, a, b in groups:
            heads.append(rf"\multicolumn{{{b - a + 1}}}{{c}}{{{g}}}" if b > a else g)
            if g:
                rules.append(rf"\cmidrule(lr){{{lead + a + 1}-{lead + b + 1}}}")
        out.append("    " + "& " * lead + " & ".join(heads) + r" \\")
        out.append("    " + " ".join(rules))
    out.append("    " + " & ".join([spec["row_head"]] + spec["extra_head"] + [h for _, h, _ in cols]) + r" \\")
    out.append(r"    \midrule")
    prev_label = None
    for r in rows:
        key = spec["key"](r)
        raw = [cell(by_size, c, key, show_sd) for c, _, _ in cols]
        parts = []
        for g, a, b in groups:
            seg = raw[a:b + 1]
            if g and len(seg) > 1 and len(set(seg)) == 1 and seg[0] in ("Timeout", "Memout"):
                parts.append(rf"\multicolumn{{{len(seg)}}}{{c}}{{{seg[0]}}}")
            else:
                parts += ["{--}" if v is None else v for v in seg]
        lab = spec["label"](r)
        if prev_label is not None and lab != prev_label and n_extra:
            out.append(r"    \hline")
        head_cell = "" if lab == prev_label else lab
        prev_label = lab
        out.append("    " + " & ".join([head_cell] + spec["extra"](r) + parts) + r" \\")
    out += [r"    \bottomrule", r"  \end{tabular}"]
    if spec.get("footnote") and any(spec["label"](r) != spec["label"](r).split("$")[0] for r in rows):
        out += [r"  \vspace{2pt}", rf"  {{\footnotesize {spec['footnote']}}}"]
    out.append(r"\end{table}")
    return "\n".join(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("domains", nargs="*", help="domains to tabulate (default: all)")
    ap.add_argument("--results-dir", default=".", help="dir holding the copperbench <job>/ folders")
    ap.add_argument("--summary", action="store_true", help="also print results_summary.csv to stdout")
    args = ap.parse_args()
    outdir = args.results_dir
    runs = collect_all(outdir)
    if not runs:
        print(f"warn: no runs found under {outdir}", file=sys.stderr)
    domains = args.domains or [d for d in DOMAINS if any(r["bench"] == d for r in runs)]

    with open(os.path.join(outdir, "results_long.csv"), "w", newline="") as fh:
        w = csv.writer(fh)
        w.writerow(["domain", "config", "instance", "seconds", "status", "run_dir"])
        for r in sorted(runs, key=lambda r: (r["bench"], r["config"], r["instance"], r["dir"])):
            w.writerow([r["bench"], r["config"], r["instance"], "" if r["secs"] is None else r["secs"],
                        r["status"], r["dir"]])

    wide, tex_main, tex_app = [], [], []
    for d in domains:
        if d not in DOMAINS:
            print(f"skip unknown domain {d}", file=sys.stderr)
            continue
        by_size = by_size_of(runs, d)
        spec = DOMAINS[d]
        for r in read_sizes(d):
            key = spec["key"](r)
            row = [d, key]
            for c in ALL_CONFIGS:
                row += [cell(by_size, c, key) or "", sd_str(by_size, c, key)]
            wide.append(row)
        for kind in TABLES:
            t = latex_table(d, kind, by_size)
            if t:
                tex_main.append(t)
                tex_app.append(latex_table(d, kind, by_size, show_sd=True))
        for (config, size), b in sorted(by_size.items()):
            if b["vals"] and len(b["vals"]) < b["n_samples"]:
                print(f"  note: {d} {config} {size}: {len(b['vals'])}/{b['n_samples']} "
                      f"samples finished (mean over finished)", file=sys.stderr)

    with open(os.path.join(outdir, "results_wide.csv"), "w", newline="") as fh:
        w = csv.writer(fh)
        w.writerow(["domain", "size"] + [x for c in ALL_CONFIGS for x in (c, c + " sd")])
        w.writerows(wide)
    with open(os.path.join(outdir, "tables.tex"), "w") as fh:
        fh.write(r"% Requires \usepackage{booktabs} in the preamble." + "\n")
        fh.write("\n% ===== Main text: mean runtime over the random instances. =====\n\n")
        fh.write("\n\n".join(tex_main) + "\n")
        fh.write("\n% ===== Appendix: the same means with a standard-deviation subscript. =====\n\n")
        fh.write("\n\n".join(tex_app) + "\n")

    write_summary(outdir, runs, echo=args.summary)
    check_answer_counts(runs)
    print(f"wrote {os.path.join(outdir, 'results_long.csv')}  ({len(runs)} runs)")
    print(f"wrote {os.path.join(outdir, 'results_wide.csv')}  ({len(wide)} rows)")
    print(f"wrote {os.path.join(outdir, 'tables.tex')}  ({len(tex_main)} tables + {len(tex_app)} appendix versions)")


if __name__ == "__main__":
    main()
