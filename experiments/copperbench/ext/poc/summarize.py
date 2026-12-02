#!/usr/bin/env python3
"""Summarize the laptop PoC logs (ext/poc-logs/*.log) into one line per run: total seconds, shots done,
early stops / UNSAT / DIAG lines, load average. Usage: summarize.py [pattern]"""
import glob
import os
import re
import sys

LOGS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "poc-logs")
pat = sys.argv[1] if len(sys.argv) > 1 else ""


def grab(rx, text, last=True):
    m = re.findall(rx, text, re.M)
    return (m[-1] if last else m[0]) if m else None


for f in sorted(glob.glob(os.path.join(LOGS, "*.log"))):
    name = os.path.basename(f)[:-4]
    if pat and not re.search(pat, name):
        continue
    t = open(f, errors="replace").read()
    parts = []
    for key, rx in [("RESULT", r"^RESULT_SECONDS=([0-9.]+)"),
                    ("live", r"total live:\s+([0-9.]+)s"), ("batch", r"total batch:\s+([0-9.]+)s"),
                    ("inc", r"total alpha time \(incremental\):\s*([0-9.]+)s"),
                    ("bat", r"total alpha time \(batch\):\s*([0-9.]+)s"),
                    ("mss", r"total mss:\s+([0-9.]+)s"), ("rebuilt", r"total rebuilt:\s+([0-9.]+)s"),
                    ("survived", r"survived=(\d+/\d+)"), ("totalSolve", r"totalSolve=([0-9.]+)"),
                    ("shots", r"^RESULT_SHOTS_DONE=(\S+)"), ("rss", r"^RESULT_PEAK_RSS_MB=(\S+)"),
                    ("maxrss_MB", r"^\s*(\d+)\s+maximum resident set size")]:
        v = grab(rx, t)
        if v is not None:
            if key == "maxrss_MB":
                v = f"{int(v) / 2**20:.0f}"
            parts.append(f"{key}={v}")
    for flag, rx in [("UNSAT-STOP", r"UNSAT-OR-TIMEOUT"), ("DIAG", r"DIAG: fresh solve of the same state: (\w+)"),
                     ("LIVE_TO", r"^RESULT_LIVE_TIMEOUTS=([1-9]\d*)"), ("BATCH_TO", r"^RESULT_BATCH_TIMEOUTS=([1-9]\d*)"), ("LIVE_UNSAT", r"^RESULT_LIVE_UNSAT=([1-9]\d*)"), ("KILLED", r"KILLED|MEMOUT"), ("ERROR", r"Exception|ERROR|Traceback")]:
        v = grab(rx, t)
        if v:
            parts.append(f"{flag}{'=' + v if flag in ('DIAG', 'LIVE_TO', 'BATCH_TO', 'LIVE_UNSAT') else ''}")
    done = grab(r"^POC_DONE (.*)$", t)
    print(f"{name:<45} {' '.join(parts)}   [{done or 'RUNNING'}]")
