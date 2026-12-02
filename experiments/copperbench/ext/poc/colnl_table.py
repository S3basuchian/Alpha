#!/usr/bin/env python3
"""Per-seed table for the coloring-nl PoC logs: kept (alpha-mss) vs N_s-only, plus the batch (Alpha rebuilt)
column printed by the same JVM. Usage: colnl_table.py <logdir>"""
import glob
import os
import re
import statistics
import sys

d = sys.argv[1]
rows = {}
for f in glob.glob(os.path.join(d, "colnl-V*-E*-s*-alpha-*.log")):
    m = re.search(r"colnl-V(\d+)-E(\d+)-s(\d+)-alpha-(mss|nsonly)\.log$", f)
    if not m:
        continue
    v, e, s, c = m.groups()
    t = open(f).read()
    live = re.search(r"total live:\s+([0-9.]+)s", t)
    batch = re.search(r"total batch:\s+([0-9.]+)s", t)
    lto = re.search(r"RESULT_LIVE_TIMEOUTS=(\d+)", t)
    bto = re.search(r"RESULT_BATCH_TIMEOUTS=(\d+)", t)
    lun = re.search(r"RESULT_LIVE_UNSAT=(\d+)", t)
    rows.setdefault((int(v), int(e)), {}).setdefault(int(s), {})[c] = (
        float(live.group(1)) if live else None, float(batch.group(1)) if batch else None,
        int(lto.group(1)) if lto else -1, int(bto.group(1)) if bto else -1, int(lun.group(1)) if lun else -1)
for (v, e), seeds in sorted(rows.items()):
    print(f"\n### V={v} |E|={e} (avg degree {2 * e / v:.2f})")
    print("| seed | kept (s) | N_s-only (s) | ratio N_s/kept | rebuilt (s, kept run / N_s run) | timeouts live k/n, batch | live UNSAT |")
    print("|---|---|---|---|---|---|---|")
    ratios, kt, nt = [], 0.0, 0.0
    for s in sorted(seeds):
        k, n = seeds[s].get("mss"), seeds[s].get("nsonly")
        if not k or not n:
            continue
        r = n[0] / k[0] if k[0] else float("nan")
        clean = k[2] == 0 and n[2] == 0
        if clean:
            ratios.append(r)
            kt += k[0]
            nt += n[0]
        print(f"| {s} | {k[0]:.2f} | {n[0]:.2f} | {r:.2f}{'' if clean else ' (capped)'} | {k[1]:.2f} / {n[1]:.2f} | "
              f"{k[2]}/{n[2]}, {k[3]}/{n[3]} | {k[4]}/{n[4]} |")
    if ratios:
        print(f"\nclean pairs: {len(ratios)}; ratio median {statistics.median(ratios):.2f}, min {min(ratios):.2f}, "
              f"max {max(ratios):.2f}; pairs >= 1.5x: {sum(r >= 1.5 for r in ratios)}/{len(ratios)}; "
              f"kept slower: {sum(r < 1 for r in ratios)}; sum kept {kt:.1f}s vs N_s-only {nt:.1f}s ({nt / kt:.2f}x)")
