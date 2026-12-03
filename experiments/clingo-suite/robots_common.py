"""Shared pieces for the Ricochet Robots port (clingo examples/clingo/robots)."""
import random, re, clingo

def strip_minimize(enc):
    return "\n".join(l for l in enc.splitlines() if not l.startswith("#minimize"))

def make_control(board, enc, horizon):
    """Original encoding, grounded once up to the fixed horizon; targets and start positions stay externals."""
    ctl = clingo.Control(["1"])
    ctl.add("base", [], open(board).read())
    ctl.add("base", [], strip_minimize(open(enc).read()))
    parts = [("base", [])]
    for t in range(1, horizon + 1):
        parts += [("trans", [clingo.Number(t)]), ("state", [clingo.Number(t)])]
    parts.append(("check", [clingo.Number(horizon)]))
    ctl.ground(parts)
    ctl.assign_external(clingo.Function("horizon", [clingo.Number(horizon)]), True)
    return ctl

def pos_atom(r, x, y):
    return clingo.Function("pos", [clingo.Function(r), clingo.Number(x), clingo.Number(y), clingo.Number(0)])

def target_atom(r, x, y):
    return clingo.Function("target", [clingo.Function(r), clingo.Number(x), clingo.Number(y)])

def read_board(board):
    txt = open(board).read()
    targets = [(r, int(x), int(y)) for r, x, y in re.findall(r"available_target\((\w+)\s*,\s*\w+\s*,\s*(\d+)\s*,\s*(\d+)\)", txt)]
    init = [(r, int(x), int(y)) for r, x, y in re.findall(r"initial_pos\((\w+)\s*,\s*(\d+)\s*,\s*(\d+)\)", txt)]
    barriers = [tuple(int(v) for v in b) for b in re.findall(r"barrier\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\)", txt)]
    return targets, init, barriers

def trajectory(board, enc, horizon, rounds, seed):
    """A fixed sequence of (start positions, target) rounds, every one solvable within the horizon."""
    targets, init, _ = read_board(board)
    rnd = random.Random(seed)
    ctl = make_control(board, enc, horizon)
    cur, seq, last = list(init), [], None
    while len(seq) < rounds:
        cand = [t for t in targets if t != last and (t[0], t[1], t[2]) not in cur]
        rnd.shuffle(cand)
        for tg in cand:
            for p in cur: ctl.assign_external(pos_atom(*p), True)
            ctl.assign_external(target_atom(*tg), True)
            end = []
            def on_model(m):
                end.clear()
                for a in m.symbols(atoms=True):
                    if a.name == "pos" and a.arguments[3].number == horizon:
                        end.append((a.arguments[0].name, a.arguments[1].number, a.arguments[2].number))
            sat = ctl.solve(on_model=on_model).satisfiable
            for p in cur: ctl.assign_external(pos_atom(*p), False)
            ctl.assign_external(target_atom(*tg), False)
            if sat:
                seq.append((list(cur), tg)); cur, last = sorted(end), tg
                break
        else:
            raise SystemExit("no reachable target")
    return seq
