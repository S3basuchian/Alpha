"""Shared helpers for the external-system drivers under experiments/copperbench/ext/.

All drivers follow the same output contract as the repository's clingo drivers so the copperbench
wrappers can grep them:
    shot <k>: <seconds>s <SAT|UNSAT|TIMEOUT|MEMOUT|ERROR> [extra]
    total <label> time: <seconds>s over <n> shots (<completed>/<requested> completed)
    RESULT_SHOTS_DONE=<completed>/<requested>
    RESULT_PEAK_RSS_MB=<mb>
A run that did not complete every requested shot prints the total of the shots it did, but the
wrapper only emits RESULT_SECONDS when all shots completed (same rule as run-gardener.sh).
"""
import os
import subprocess
import sys
import threading
import time

try:
    import psutil  # optional: per-shot peak RSS + memory cap enforcement
except ImportError:  # pragma: no cover
    psutil = None

# Default caps; the copperbench runsolver caps (1800 s / 64 GB) are the real limits on the server.
SHOT_TIMEOUT = float(os.environ.get("EXT_SHOT_TIMEOUT", "1800"))
MEM_CAP_MB = float(os.environ.get("EXT_MEM_CAP_MB", "62000"))


def _tree_rss_mb(proc):
    try:
        procs = [proc] + proc.children(recursive=True)
    except Exception:
        return 0.0
    total = 0
    for p in procs:
        try:
            total += p.memory_info().rss
        except Exception:
            pass
    return total / (1024 * 1024)


def run_capped(cmd, timeout=None, mem_cap_mb=None, stdin_text=None, cwd=None):
    """Run cmd (list) to completion under a wall-clock and an RSS cap.

    Returns dict(wall, rc, out, err, peak_mb, status) with status in ok|timeout|memout. Wall time is
    measured around the child process only (input files must be written before calling).
    """
    timeout = SHOT_TIMEOUT if timeout is None else timeout
    mem_cap_mb = MEM_CAP_MB if mem_cap_mb is None else mem_cap_mb
    t0 = time.time()
    p = subprocess.Popen(cmd, stdin=subprocess.PIPE if stdin_text is not None else subprocess.DEVNULL,
                         stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, cwd=cwd)
    peak = [0.0]
    status = ["ok"]
    stop = threading.Event()

    def watch():
        if psutil is None:
            return
        try:
            pp = psutil.Process(p.pid)
        except Exception:
            return
        while not stop.is_set():
            m = _tree_rss_mb(pp)
            peak[0] = max(peak[0], m)
            if m > mem_cap_mb:
                status[0] = "memout"
                try:
                    for c in pp.children(recursive=True):
                        c.kill()
                    pp.kill()
                except Exception:
                    pass
                return
            stop.wait(0.2)

    th = threading.Thread(target=watch, daemon=True)
    th.start()
    try:
        out, err = p.communicate(input=stdin_text, timeout=timeout)
    except subprocess.TimeoutExpired:
        status[0] = "timeout"
        p.kill()
        out, err = p.communicate()
    wall = time.time() - t0
    stop.set()
    th.join(timeout=1)
    # ru_maxrss over all waited-for children (monotone, so a cumulative peak): catches short-lived
    # processes the 0.2 s poll misses. Bytes on macOS, KiB on Linux.
    try:
        import resource
        ru = resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss
        peak[0] = max(peak[0], ru / (1024 * 1024) if sys.platform == "darwin" else ru / 1024)
    except Exception:
        pass
    return {"wall": wall, "rc": p.returncode, "out": out or "", "err": err or "", "peak_mb": peak[0],
            "status": status[0]}


def emit_shot(k, secs, verdict, extra=""):
    print(f"shot {k}: {secs:.3f}s {verdict} {extra}".rstrip(), flush=True)


def emit_total(label, total, done, requested, peak_mb):
    print(f"total {label} time: {total:.3f}s over {done} shots ({done}/{requested} completed)", flush=True)
    print(f"RESULT_SHOTS_DONE={done}/{requested}", flush=True)
    print(f"RESULT_PEAK_RSS_MB={peak_mb:.0f}", flush=True)


def die(msg, code=2):
    print(msg, file=sys.stderr)
    sys.exit(code)
