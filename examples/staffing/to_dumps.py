"""Write each shot's full program of a staffing shot-file instance as <outdir>/shot-NNN.lp (the per-shot program
dumps the DLV2 / Incremental-DLV2 / ProASP drivers read, as for the coloring domains).

    python3 to_dumps.py <instdir> <outdir> [--proasp]

--proasp adds the arithmetic of the pool order as data (first/1, notlast/1, nxt/2) for ext/proasp/staffing,
whose compiled encoding has no arithmetic.
"""
import os
import sys

d, out = sys.argv[1], sys.argv[2]
os.makedirs(out, exist_ok=True)
extra = []
base_lines = [l for l in open(os.path.join(d, "base.lp")).read().split("\n") if l.strip()]
base_set = set(base_lines)
if "--proasp" in sys.argv[3:]:
    n = int(next(l for l in base_lines if l.startswith("poolsize(")).split("(")[1].split(")")[0])
    extra = ["first(1)."] + [f"notlast({i})." for i in range(1, n)] + [f"nxt({i},{i + 1})." for i in range(1, n)]
facts, deleted = [], set()
k = 1
while os.path.exists(os.path.join(d, f"shot-{k}.add.lp")):
    rd = lambda p: [l.strip() for l in open(p) if l.strip()] if os.path.exists(p) else []
    dl, ad = rd(os.path.join(d, f"shot-{k}.del.lp")), rd(os.path.join(d, f"shot-{k}.add.lp"))
    facts = [f for f in facts if f not in dl] + [a for a in ad if a not in facts]
    deleted |= {x for x in dl if x in base_set}
    deleted -= set(ad)
    with open(os.path.join(out, f"shot-{k:03d}.lp"), "w") as f:
        f.write("\n".join([l for l in base_lines if l not in deleted] + facts + extra) + "\n")
    k += 1
