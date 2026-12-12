"""Staffing + scheduling instance generator (shot files for ShotFileBenchmark and the other drivers).

    python3 gen_staffing.py <P> <seed> <outdir>

120 roles are 5-coloured (colour = time slot) under a conflict graph of E random edges; 30 lead roles are each
staffed from their own pool of P candidates, taken in pool order (a candidate is skipped only for the next one; the
last is forced); a person is unavailable in 2 random slots; and no T chosen people may be pairwise acquainted in the
acquaintance graph H ~ G(30*P, p). Every shot rotates K conflict edges (retract K, add K new ones); SHOTS shots.
The seed draws everything (conflict graph, leads, unavailability, H, the rotation stream).

Writes <outdir>/base.lp (rules + facts) and <outdir>/shot-K.del.lp / shot-K.add.lp (one fact per line), K = 1..SHOTS.
Fixed parameters (env overrides): LEADS=30 E=675 K=5 SHOTS=20 T=6 HP=0.43.
EDGE_RULES=1: every conflict edge is the head-bearing rule e(a,b) :- role(a), role(b). instead of the fact e(a,b).
(same answer sets), so every shot retracts and adds rules.
"""
import os
import random
import sys

P, SEED, OUT = int(sys.argv[1]), int(sys.argv[2]), sys.argv[3]
L = int(os.environ.get("LEADS", "30"))
E = int(os.environ.get("E", "675"))
K = int(os.environ.get("K", "5"))
SHOTS = int(os.environ.get("SHOTS", "20"))
T = int(os.environ.get("T", "6"))
HP = float(os.environ.get("HP", "0.43"))
R = 120
EDGE_RULES = os.environ.get("EDGE_RULES") == "1"
edge = (lambda a, b: f"e({a},{b}) :- role({a}), role({b}).") if EDGE_RULES else (lambda a, b: f"e({a},{b}).")

rnd = random.Random(SEED)
os.makedirs(OUT, exist_ok=True)
C = ["c1", "c2", "c3", "c4", "c5"]
rules = [f"{c}(R) :- role(R), " + ", ".join(f"not {d}(R)" for d in C if d != c) + "." for c in C]
rules += [f":- e(V,W), {c}(V), {c}(W)." for c in C]
rules += ["reach(R,1) :- lead(R).",
          "pick(R,W) :- reach(R,I), cand(R,I,W), not skip(R,I).",
          "skip(R,I) :- reach(R,I), cand(R,I,W), poolsize(N), I < N, not pick(R,W).",
          "reach(R,J) :- reach(R,I), skip(R,I), J = I + 1.",
          "chosen(W) :- pick(R,W)."]
rules += [f":- pick(R,W), {c}(R), un{i}(W)." for i, c in enumerate(C, 1)]
X = [f"X{i}" for i in range(T)]
lits = []
for j in range(T):
    lits.append(f"chosen({X[j]})")
    lits += [f"h({X[i]},{X[j]})" for i in range(j)]
rules.append(":- " + ", ".join(lits) + ".")

facts = [f"role({x})." for x in range(1, R + 1)] + [f"poolsize({P})."]
w = 0
for x in sorted(rnd.sample(range(1, R + 1), L)):
    facts.append(f"lead({x}).")
    for i in range(1, P + 1):
        w += 1
        facts.append(f"cand({x},{i},{w}).")
        facts += [f"un{s}({w})." for s in rnd.sample(range(1, 6), 2)]
pairs = [(a, b) for a in range(1, R + 1) for b in range(a + 1, R + 1)]
G = set(rnd.sample(pairs, E))
facts += [edge(a, b) for a, b in sorted(G)]
hr = random.Random(f"H{SEED}")
N = L * P
facts += [f"h({a},{b})." for a in range(1, N + 1) for b in range(a + 1, N + 1) if hr.random() < HP]
with open(os.path.join(OUT, "base.lp"), "w") as f:
    f.write("\n".join(rules + facts) + "\n")
for s in range(1, SHOTS + 1):
    dl = rnd.sample(sorted(G), K)
    free = [q for q in pairs if q not in G]
    ad = rnd.sample(free, K)
    G.difference_update(dl)
    G.update(ad)
    with open(os.path.join(OUT, f"shot-{s}.del.lp"), "w") as f:
        f.write("".join(edge(a, b) + "\n" for a, b in dl))
    with open(os.path.join(OUT, f"shot-{s}.add.lp"), "w") as f:
        f.write("".join(edge(a, b) + "\n" for a, b in ad))
