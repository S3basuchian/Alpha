import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.stream.Collectors;

import at.ac.tuwien.kr.alpha.api.Alpha;
import at.ac.tuwien.kr.alpha.api.AlphaSession;
import at.ac.tuwien.kr.alpha.api.AnswerSet;
import at.ac.tuwien.kr.alpha.api.config.SystemConfig;
import at.ac.tuwien.kr.alpha.api.impl.AlphaImpl;
import at.ac.tuwien.kr.alpha.api.programs.Predicate;
import at.ac.tuwien.kr.alpha.api.programs.atoms.Atom;

/**
 * Differential fuzzer: a long-lived session on a small Gardener-style replanning problem (observations supersede
 * older ones through default negation) against fresh solves of the same accumulated program.
 * Per shot: (1) SAT/UNSAT must agree; (2) every model the session returns must be an answer set of the program
 * (checked by pinning its moves in a fresh solve); (3) a fresh model must not be lost by the session, checked on a
 * throwaway second session that replays the same history and is then pinned to the fresh model's moves.
 */
public final class MiniGardenerFuzz {

	static String rules() {
		return "dir(1..4).\n"
				+ "{ move(T,D) : dir(D) } :- step(T).\n"
				+ "hasmove(T) :- move(T,D).\n"
				+ ":- step(T), not hasmove(T).\n"
				+ ":- move(T,D1), move(T,D2), D1<D2.\n"
				+ "playerAt(C,R2,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,1), R2=R+1, free(C,R2).\n"
				+ "playerAt(C,R2,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,2), R2=R-1, free(C,R2).\n"
				+ "playerAt(C2,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,3), C2=C+1, free(C2,R).\n"
				+ "playerAt(C2,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,4), C2=C-1, free(C2,R).\n"
				+ "playerAt(C,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,1), R2=R+1, wall(C,R2).\n"
				+ "playerAt(C,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,2), R2=R-1, wall(C,R2).\n"
				+ "playerAt(C,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,3), C2=C+1, wall(C2,R).\n"
				+ "playerAt(C,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,4), C2=C-1, wall(C2,R).\n"
				+ "haspos(T) :- playerAt(C,R,T).\n"
				+ ":- step(T), not haspos(T).\n"
				+ "danger(F,C,R,T) :- frogAt(F,C,R,T), not superseded(F,T).\n"
				+ "superseded(F,T) :- frogAt(F,C,R,T2), T=T2-1.\n"
				+ "danger(F,C,R,T) :- danger(F,C,R,T1), T1=T-1, step(T), playerAt(C,R,T).\n"
				+ "danger(F,C,R2,T) :- danger(F,C,R,T1), T1=T-1, step(T), playerAt(PC,PR,T), R<PR, R2=R+1.\n"
				+ "danger(F,C,R2,T) :- danger(F,C,R,T1), T1=T-1, step(T), playerAt(PC,PR,T), R>PR, R2=R-1.\n"
				+ "danger(F,C2,R,T) :- danger(F,C,R,T1), T1=T-1, step(T), playerAt(PC,PR,T), C<PC, C2=C+1.\n"
				+ "danger(F,C2,R,T) :- danger(F,C,R,T1), T1=T-1, step(T), playerAt(PC,PR,T), C>PC, C2=C-1.\n"
				+ ":- playerAt(C,R,T), danger(F,C,R,T).\n";
	}

	static Alpha alpha(String heuristic) {
		SystemConfig cfg = new SystemConfig();
		cfg.setBranchingHeuristicName(heuristic);
		return new AlphaImpl(cfg);
	}

	static TreeSet<String> moves(AnswerSet as) {
		TreeSet<String> out = new TreeSet<>();
		for (Predicate p : as.getPredicates()) {
			if (p.getName().equals("move")) {
				for (Atom a : as.getPredicateInstances(p)) {
					out.add(a.toString());
				}
			}
		}
		return out;
	}

	/** Constraints forcing exactly the given move atoms for steps 1..maxStep. */
	static String pin(TreeSet<String> moves) {
		StringBuilder sb = new StringBuilder();
		for (String m : moves) {
			sb.append(":- not ").append(m).append(".\n");
		}
		return sb.toString();
	}

	static boolean freshSat(String heuristic, List<String> parts, String extra) {
		AlphaSession s = alpha(heuristic).newSession();
		for (String p : parts) {
			s.add(p);
		}
		if (extra != null) {
			s.add(extra);
		}
		return s.solve().findFirst().isPresent();
	}

	public static void main(String[] args) {
		long from = Long.parseLong(args[0]);
		long to = Long.parseLong(args[1]);
		int maxDivergences = 10;
		long comparisons = 0;
		long shotsRun = 0;
		int divergences = 0;
		int errors = 0;
		for (long seed = from; seed < to && divergences < maxDivergences; seed++) {
			try {
			Random rnd = new Random(seed);
			String heuristic = rnd.nextBoolean() ? "NAIVE" : "VSIDS";
			int w = 5 + rnd.nextInt(5);
			int h = 3 + rnd.nextInt(4);
			int frogs = 1 + rnd.nextInt(3);
			int shots = 6 + rnd.nextInt(8);
			int limit = rnd.nextInt(3) == 0 ? 1 + rnd.nextInt(3) : 1;	// answer sets requested from the session per shot
			boolean[][] wall = new boolean[w + 2][w + 2];
			StringBuilder grid = new StringBuilder();
			for (int c = 0; c <= w + 1; c++) {
				for (int r = 0; r <= w + 1; r++) {
					wall[c][r] = c == 0 || r == 0 || c == w + 1 || r == w + 1 || rnd.nextInt(8) == 0;
				}
			}
			int gc = 1 + rnd.nextInt(w);
			int gr = 1 + rnd.nextInt(w);
			wall[gc][gr] = false;
			int[][] fp = new int[frogs][2];
			for (int i = 0; i < frogs; i++) {
				do {
					fp[i][0] = 1 + rnd.nextInt(w);
					fp[i][1] = 1 + rnd.nextInt(w);
				} while (fp[i][0] == gc && fp[i][1] == gr);
				wall[fp[i][0]][fp[i][1]] = false;
			}
			for (int c = 0; c <= w + 1; c++) {
				for (int r = 0; r <= w + 1; r++) {
					grid.append(wall[c][r] ? "wall(" : "free(").append(c).append(',').append(r).append(").\n");
				}
			}
			List<String> parts = new ArrayList<>();
			parts.add(rules());
			parts.add(grid.toString());
			StringBuilder init = new StringBuilder();
			init.append(String.format("playerAt(%d,%d,0).%n", gc, gr));
			for (int i = 0; i < frogs; i++) {
				init.append(String.format("frogAt(%d,%d,%d,0).%n", i + 1, fp[i][0], fp[i][1]));
			}
			init.append(String.format("step(1..%d).%n", h));
			parts.add(init.toString());

			AlphaSession live = alpha(heuristic).newSession();
			AlphaSession shadow = alpha(heuristic).newSession();	// same history; pinned to a fresh model at a random shot
			for (String p : parts) {
				live.add(p);
				shadow.add(p);
			}
			int shadowPinShot = rnd.nextInt(shots);
			for (int t = 0; t < shots; t++) {
				shotsRun++;
				List<AnswerSet> got = live.solve().limit(limit).collect(Collectors.toList());
				boolean ref = freshSat(heuristic, parts, null);
				comparisons++;
				String where = String.format("seed=%d heur=%s W=%d h=%d frogs=%d limit=%d shot=%d", seed, heuristic, w, h, frogs, limit, t);
				if (got.isEmpty() == ref) {
					divergences++;
					System.out.printf("DIVERGENCE sat: %s session=%s fresh=%s%n", where, got.isEmpty() ? "UNSAT" : "SAT", ref ? "SAT" : "UNSAT");
					break;
				}
				if (!ref) {
					break;
				}
				boolean bad = false;
				for (AnswerSet as : got) {
					comparisons++;
					if (!freshSat(heuristic, parts, pin(moves(as)))) {
						divergences++;
						bad = true;
						System.out.printf("DIVERGENCE spurious model: %s moves=%s%n", where, moves(as));
						break;
					}
				}
				if (bad) {
					break;
				}
				// Shadow session: keep it warm with the same shots; at one random shot pin it to a model found by a
				// fresh solve under a different heuristic and require that the warm session still admits it.
				if (t < shadowPinShot) {
					shadow.solve().limit(limit).collect(Collectors.toList());
				} else if (t == shadowPinShot) {
					AlphaSession f = alpha(heuristic.equals("NAIVE") ? "VSIDS" : "NAIVE").newSession();
					for (String p : parts) {
						f.add(p);
					}
					List<AnswerSet> some = f.solve().limit(1 + rnd.nextInt(4)).collect(Collectors.toList());
					TreeSet<String> target = moves(some.get(some.size() - 1));
					shadow.add(pin(target));
					comparisons++;
					if (!shadow.solve().findFirst().isPresent()) {
						divergences++;
						System.out.printf("DIVERGENCE lost model: %s moves=%s%n", where, target);
						break;
					}
				}
				// Execute the first step of the session's plan, let the frogs hop, observe.
				int step = t + 1;
				int dir = 0;
				for (String m : moves(got.get(0))) {
					if (m.startsWith("move(" + step + ",")) {
						dir = Integer.parseInt(m.substring(m.indexOf(',') + 1, m.indexOf(')')).trim());
					}
				}
				int nc = gc + (dir == 3 ? 1 : dir == 4 ? -1 : 0);
				int nr = gr + (dir == 1 ? 1 : dir == 2 ? -1 : 0);
				if (!wall[nc][nr]) {
					gc = nc;
					gr = nr;
				}
				StringBuilder delta = new StringBuilder();
				delta.append(String.format("playerAt(%d,%d,%d).%n", gc, gr, step));
				for (int i = 0; i < frogs; i++) {
					if (rnd.nextInt(5) != 0) {
						boolean vertical = fp[i][1] != gr && (fp[i][0] == gc || rnd.nextBoolean());
						if (vertical) {
							fp[i][1] += fp[i][1] < gr ? 1 : -1;
						} else if (fp[i][0] != gc) {
							fp[i][0] += fp[i][0] < gc ? 1 : -1;
						}
					}
					delta.append(String.format("frogAt(%d,%d,%d,%d).%n", i + 1, fp[i][0], fp[i][1], step));
				}
				delta.append(String.format("step(%d).%n", step + h));
				parts.add(delta.toString());
				live.add(delta.toString());
				shadow.add(delta.toString());
			}
			} catch (RuntimeException e) {
				errors++;
				System.out.printf("ERROR seed=%d: %s%n", seed, e.getMessage());
			}
			if ((seed - from + 1) % 100 == 0) {
				System.out.printf("... %d runs, %d shots, %d comparisons, %d divergences%n", seed - from + 1, shotsRun, comparisons, divergences);
			}
		}
		System.out.printf("DONE seeds %d..%d: %d shots, %d comparisons, %d divergences, %d errors%n", from, to, shotsRun, comparisons, divergences, errors);
		System.exit(0);
	}
}
