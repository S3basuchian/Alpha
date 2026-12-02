"""Gardener window programs for the DLV2-family drivers (plain DLV2 and Incremental-DLV2).

Same anchored relative-time window encoding as the paper's clingo-rebuilt column
(examples/gardener/gardener_clingo.py, window_rules(anchors_external=False)), rewritten into ASP-Core-2
choice syntax ("1 <= {..} <= 1") which DLV2 requires. The frog dynamics (legal_hops) and the instance
reader are imported from the clingo driver so every driver plays the identical game.
"""
import os
import sys

_GARD = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "..", "examples", "gardener")
sys.path.insert(0, os.path.abspath(_GARD))
try:
    import clingo  # noqa: F401  (gardener_clingo imports it at top level; only its main() uses it)
except ImportError:  # e.g. inside the ProASP container: stub it, the helpers below never touch it
    import types
    sys.modules["clingo"] = types.ModuleType("clingo")
from gardener_clingo import window_rules, legal_hops, read_instance  # noqa: E402,F401

DIRS = {1: (0, 1), 2: (0, -1), 3: (1, 0), 4: (-1, 0)}


def dlv_window_rules(w, h, nf):
    """Window rules (no facts besides dir/step) in DLV2 syntax."""
    r = window_rules(w, h, nf, anchors_external=False)
    r = r.replace("1 { move(T,D) : dir(D) } 1 :- step(T).", "1 <= { move(T,D) : dir(D) } <= 1 :- step(T).")
    assert "1 <= {" in r, "choice rule rewrite failed"
    return r


def split_rules_facts(w, h, nf):
    """(rules_without_facts, fact_text) — Incremental-DLV2 forgets facts that are not loaded as background,
    so dir/1 and step/1 must go into a background file, not the rules file."""
    lines = dlv_window_rules(w, h, nf).split("\n")
    rules = [l for l in lines if not (l.startswith("dir(") or l.startswith("step("))]
    facts = [l for l in lines if l.startswith("dir(") or l.startswith("step(")]
    return "\n".join(rules) + "\n", "\n".join(facts) + "\n"


def wall_facts(w, walls):
    out = []
    for c in range(1, w + 1):
        for r in range(1, w + 1):
            out.append(f"wall({c},{r})." if (c, r) in walls else f"free({c},{r}).")
    for c in range(0, w + 2):
        out.append(f"wall({c},0). wall({c},{w + 1}).")
    for r in range(1, w + 1):
        out.append(f"wall(0,{r}). wall({w + 1},{r}).")
    return "\n".join(out) + "\n"


def anchor_facts(gard, frogs):
    a = [f"gardRoot({gard[0]},{gard[1]})."]
    a += [f"frogRoot({i + 1},{c},{r})." for i, (c, r) in enumerate(frogs)]
    return "\n".join(a) + "\n"


def step_world(gard, frogs, d, w, walls, rng, traj_row=None):
    """Execute move d, then the frogs hop (own RNG, or the replayed trajectory row). Returns
    (gard, frogs, captured)."""
    dc, dr = DIRS[d]
    tgt = (gard[0] + dc, gard[1] + dr)
    if 1 <= tgt[0] <= w and 1 <= tgt[1] <= w and tgt not in walls:
        gard = tgt
    if traj_row is not None:
        return gard, list(traj_row), False
    newfrogs = []
    for f in frogs:
        nxt = rng.choice(legal_hops(f, gard, w, walls))
        if nxt == gard:
            return gard, frogs, True
        newfrogs.append(nxt)
    return gard, newfrogs, False


def read_traj(path, nf):
    traj = []
    for line in open(path):
        p = [int(x) for x in line.split()]
        if p:
            traj.append((p[0], [(p[1 + 2 * i], p[2 + 2 * i]) for i in range(nf)]))
    return traj
