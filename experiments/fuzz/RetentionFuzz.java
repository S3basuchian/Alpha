import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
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
 * Differential fuzzer for selective retention of learned nogoods across fact retraction
 * (-Dalpha.session.retention=selective|completion|closedworld). One long-lived session receives random fact additions and retractions;
 * after every shot it is compared with a fresh solve of the same program:
 * (1) SAT/UNSAT must agree, (2) the session's first model must be an answer set of the fresh program, and
 * (3) on enumeration shots the full sets of answer sets must be equal.
 *
 * Usage: RetentionFuzz <family: col|reach|mix> <seconds> <seed> [heuristic]
 */
public final class RetentionFuzz {

	static final int ENUM_LIMIT = 3000;

	static String canon(AnswerSet as) {
		TreeSet<String> out = new TreeSet<>();
		for (Predicate p : as.getPredicates()) {
			for (Atom a : as.getPredicateInstances(p)) {
				out.add(a.toString().replace(" ", ""));
			}
		}
		return String.join(" ", out);
	}

	static String colRules(int colors) {
		StringBuilder sb = new StringBuilder();
		for (int i = 1; i <= colors; i++) {
			sb.append("c").append(i).append("(V) :- v(V)");
			for (int j = 1; j <= colors; j++) {
				if (j != i) {
					sb.append(", not c").append(j).append("(V)");
				}
			}
			sb.append(".\n");
			sb.append(":- e(V,W), c").append(i).append("(V), c").append(i).append("(W).\n");
		}
		return sb.toString();
	}

	/** Choice over vertices, constraints through a recursively derived (level-0) reachability relation. */
	static String reachRules(Random rnd) {
		StringBuilder sb = new StringBuilder();
		sb.append("r(X,Y) :- e(X,Y).\n");
		sb.append("r(X,Z) :- r(X,Y), e(Y,Z).\n");
		sb.append("in(X) :- v(X), not out(X).\n");
		sb.append("out(X) :- v(X), not in(X).\n");
		sb.append(":- in(X), in(Y), r(X,Y), r(Y,X), X != Y.\n");
		sb.append("cov(X) :- in(X).\n");
		sb.append("cov(X) :- in(Y), e(Y,X).\n");
		sb.append(":- need(X), not cov(X).\n");
		if (rnd.nextBoolean()) {
			sb.append("far(X) :- in(X), r(X,Y), mark(Y).\n");
			sb.append(":- far(X), far(Y), e(X,Y).\n");
		}
		if (rnd.nextBoolean()) {
			sb.append("blocked(X) :- v(X), not in(X), not mark(X).\n");
			sb.append(":- blocked(X), blocked(Y), e(X,Y), need(X).\n");
		}
		return sb.toString();
	}

	static final class Scenario {
		String rules;
		List<String> pool = new ArrayList<>();   // all facts that may be present
		Set<String> present = new LinkedHashSet<>();
		List<String> constraints = new ArrayList<>();
		int colors;
		int n;
	}

	/** -Dfuzz.partial=true: abandon the search after a random small number of answer sets. */
	private static final boolean PARTIAL = Boolean.getBoolean("fuzz.partial");
	static final boolean CONSTRAINTS = Boolean.getBoolean("fuzz.constraints");
	static final boolean HEAD_FACTS = Boolean.getBoolean("fuzz.headFacts");
	static final boolean HEAD_RULES = Boolean.getBoolean("fuzz.headRules");

	/** Head-bearing rules that may be added mid-session: new support for existing heads, fact-only predicates
	 *  gaining rules, new predicates, new even loops (new choices) and negation over existing atoms. */
	static List<String> headRulePool(Scenario s, Random rnd) {
		List<String> pool = new ArrayList<>();
		if (s.colors > 0) {
			for (int i = 1; i <= s.colors; i++) {
				int j = 1 + (i % s.colors);
				pool.add("c" + i + "(V) :- e(V,W), not c" + j + "(W), not c" + i + "(W), v(V), not c" + j + "(V).");
				pool.add("d(V) :- e(V,W), c" + i + "(W).");
				pool.add("c" + i + "(V) :- v(V), z(V), not c" + j + "(V).");
				pool.add("d(V) :- v(V), not c" + i + "(V), not c" + j + "(V).");
				pool.add(":- d(V), c" + i + "(V), e(V,W), c" + i + "(W).");
			}
			pool.add("z(V) :- v(V), not z2(V).");
			pool.add("z2(V) :- v(V), not z(V).");
			pool.add("e(V,W) :- z(V), z(W), V < W, d(W).");
			pool.add("v(V) :- e(V,W).");
			pool.add(":- z(V), d(V).");
		} else {
			pool.add("in(X) :- mark(X), need(X).");
			pool.add("cov(X) :- e(X,Y), mark(Y).");
			pool.add("r(X,Y) :- e(Y,X), mark(X).");
			pool.add("out(X) :- need(X), mark(X), not in(X).");
			pool.add("mark(X) :- in(X), e(X,Y), need(Y).");
			pool.add("need(X) :- far(X).");
			pool.add("blocked(X) :- out(X), mark(X).");
			pool.add("z(X) :- v(X), not in(X), not z2(X).");
			pool.add("z2(X) :- v(X), not z(X).");
			pool.add(":- z(X), need(X), not cov(X).");
			pool.add("in(X) :- z(X), mark(X).");
			pool.add("cov(X) :- z2(X).");
			pool.add("e(X,Y) :- z(X), mark(Y), X != Y.");
			pool.add("mark(X) :- out(X), not need(X).");
		}
		return pool;
	}

	static Scenario makeScenario(String family, Random rnd) {
		Scenario s = new Scenario();
		if (family.equals("mix")) {
			int pick = rnd.nextInt(3);
			family = pick == 0 ? "col" : pick == 1 ? "reach" : "rcol";
		}
		if (family.equals("rcol")) {
			// Colouring whose conflict relation is derived at level 0 through recursion over the edge facts.
			int n = 10 + rnd.nextInt(10);
			StringBuilder sb = new StringBuilder();
			sb.append("r(X,Y) :- e(X,Y).\n");
			sb.append("r(X,Z) :- r(X,Y), e(Y,Z).\n");
			sb.append("conf(X,Y) :- e(X,Y).\n");
			sb.append("conf(X,Y) :- e(Y,X).\n");
			sb.append("conf(X,Y) :- r(X,Y), r(Y,X), hub(X).\n");
			sb.append("conf(X,Y) :- e(X,Z), e(Z,Y), hub(Z).\n");
			for (int i = 1; i <= 3; i++) {
				sb.append("c").append(i).append("(V) :- v(V)");
				for (int j = 1; j <= 3; j++) {
					if (j != i) {
						sb.append(", not c").append(j).append("(V)");
					}
				}
				sb.append(".\n");
				sb.append(":- conf(X,Y), c").append(i).append("(X), c").append(i).append("(Y), X != Y.\n");
			}
			s.rules = sb.toString();
			s.colors = 3;
			s.n = n;
			for (int v = 1; v <= n; v++) {
				s.present.add("v(" + v + ").");
				s.pool.add("hub(" + v + ").");
				for (int w = 1; w <= n; w++) {
					if (v != w) {
						s.pool.add("e(" + v + "," + w + ").");
						s.pool.add("e(" + v + "," + w + ").");
					}
				}
			}
			int m = (int) (n * (1.0 + rnd.nextDouble() * 0.7));
			for (int i = 0; i < m; i++) {
				s.present.add(s.pool.get(rnd.nextInt(s.pool.size())));
			}
			return s;
		}
		if (family.equals("col")) {
			int colors = 3 + rnd.nextInt(2);
			int n = 12 + rnd.nextInt(14);
			s.rules = colRules(colors);
			s.colors = colors;
			s.n = n;
			for (int v = 1; v <= n; v++) {
				s.present.add("v(" + v + ").");
			}
			double density = colors == 3 ? 1.3 + rnd.nextDouble() * 0.8 : 2.6 + rnd.nextDouble() * 1.1;
			for (int a = 1; a <= n; a++) {
				for (int b = a + 1; b <= n; b++) {
					s.pool.add("e(" + a + "," + b + ").");
				}
			}
			if (HEAD_FACTS) {
				// Facts over the choice predicates: adding one breaks the completion of that predicate.
				for (int k = 0; k < n; k++) {
					s.pool.add("c" + (1 + rnd.nextInt(colors)) + "(" + (1 + rnd.nextInt(n)) + ").");
				}
			}
			int m = Math.min((int) (density * n), s.pool.size() * 3 / 4);
			while (s.present.size() < n + m) {
				s.present.add(s.pool.get(rnd.nextInt(s.pool.size())));
			}
		} else {
			int n = 6 + rnd.nextInt(7);
			s.rules = reachRules(rnd);
			for (int v = 1; v <= n; v++) {
				s.present.add("v(" + v + ").");
				s.pool.add("need(" + v + ").");
				s.pool.add("mark(" + v + ").");
				if (HEAD_FACTS) {
					s.pool.add("in(" + v + ").");
					s.pool.add("out(" + v + ").");
					s.pool.add("far(" + v + ").");
					s.pool.add("blocked(" + v + ").");
					s.pool.add("cov(" + v + ").");
				}
				for (int w = 1; w <= n; w++) {
					if (v != w) {
						s.pool.add("e(" + v + "," + w + ").");
					}
				}
			}
			int m = (int) (n * (1.0 + rnd.nextDouble() * 1.5)) + n / 2;
			for (int i = 0; i < m; i++) {
				s.present.add(s.pool.get(rnd.nextInt(s.pool.size())));
			}
		}
		return s;
	}

	/** All answer sets of a fresh solve, or null if there are more than ENUM_LIMIT. */
	static Set<String> enumerateFresh(Alpha alpha, String program) {
		AlphaSession f = alpha.newSession();
		f.add(program);
		Set<String> out = f.solve().limit(ENUM_LIMIT + 1).map(RetentionFuzz::canon).collect(Collectors.toCollection(TreeSet::new));
		return out.size() > ENUM_LIMIT ? null : out;
	}

	static Alpha alpha(String heuristic) {
		SystemConfig cfg = new SystemConfig();
		if (heuristic != null) {
			cfg.setBranchingHeuristicName(heuristic);
		}
		return new AlphaImpl(cfg);
	}

	static long headRuleAdds;

	public static void main(String[] args) {
		String family = args[0];
		long deadline = System.currentTimeMillis() + Long.parseLong(args[1]) * 1000L;
		long seed = Long.parseLong(args[2]);
		String heuristic = args.length > 3 ? args[3] : null;
		Alpha alpha = alpha(heuristic);
		long comparisons = 0;
		long enumComparisons = 0;
		long retractions = 0;
		long sessions = 0;
		long unsatShots = 0;
		long divergences = 0;
		headRuleAdds = 0;
		long[] stats = new long[4];
		while (System.currentTimeMillis() < deadline) {
			long sessionSeed = seed++;
			Random rnd = new Random(sessionSeed);
			Scenario sc = makeScenario(family, rnd);
			AlphaSession session = alpha.newSession();
			session.add(sc.rules);
			session.add(String.join("\n", sc.present));
			sessions++;
			System.out.println("SESSION " + sessionSeed);
			List<String> trace = new ArrayList<>();
			trace.add("ADD " + sc.rules.replace("\n", " "));
			trace.add("ADD " + String.join(" ", sc.present));
			int shots = 6 + rnd.nextInt(14);
			List<String> history = new ArrayList<>();
			for (int shot = 0; shot < shots; shot++) {
				if (shot > 0) {
					int edits = 1 + rnd.nextInt(3);
					for (int k = 0; k < edits; k++) {
						List<String> removable = sc.present.stream().filter(f -> !f.startsWith("v(")).collect(Collectors.toList());
						boolean retract = !removable.isEmpty() && rnd.nextInt(100) < 55;
						if (retract) {
							String f = removable.get(rnd.nextInt(removable.size()));
							sc.present.remove(f);
							session.removeFacts(f);
							trace.add("DEL " + f);
							history.add("-" + f);
							retractions++;
						} else {
							String f = sc.pool.get(rnd.nextInt(sc.pool.size()));
							if (sc.present.add(f)) {
								session.add(f);
								trace.add("ADD " + f);
								history.add("+" + f);
							}
						}
					}
				}
				if (CONSTRAINTS && shot > 0 && sc.colors > 0 && rnd.nextInt(3) == 0) {
					// Monotone constraint addition over the choice atoms (may coincide with a learned nogood).
					int len = 1 + rnd.nextInt(3);
					StringBuilder c = new StringBuilder(":- ");
					for (int i = 0; i < len; i++) {
						c.append(i > 0 ? ", " : "").append("c").append(1 + rnd.nextInt(sc.colors)).append("(").append(1 + rnd.nextInt(sc.n)).append(")");
					}
					c.append(".");
					session.add(c.toString());
					trace.add("ADD " + c);
					sc.constraints.add(c.toString());
					history.add(c.toString());
				}
				if (HEAD_RULES && shot > 0 && rnd.nextInt(3) == 0) {
					List<String> hpool = headRulePool(sc, rnd);
					String r = hpool.get(rnd.nextInt(hpool.size()));
					session.add(r);
					trace.add("ADD " + r);
					sc.rules = sc.rules + r + "\n";
					history.add(r);
					headRuleAdds++;
				}
				boolean enumerate = rnd.nextInt(4) == 0;
				trace.add(enumerate ? "SOLVEALL" : "SOLVE");
				if (System.getProperty("fuzz.traceFile") != null) {
					try {
						java.nio.file.Files.write(java.nio.file.Paths.get(System.getProperty("fuzz.traceFile") + ".last"), trace);
					} catch (java.io.IOException e) {
						throw new RuntimeException(e);
					}
				}
				String program = sc.rules + String.join("\n", sc.present) + "\n" + String.join("\n", sc.constraints);
				String problem = null;
				if (enumerate) {
					Set<String> fresh = enumerateFresh(alpha, program);
					if (fresh == null) {
						enumerate = false;
					} else {
						Set<String> live = session.solve().limit(ENUM_LIMIT + 1).map(RetentionFuzz::canon).collect(Collectors.toCollection(TreeSet::new));
						enumComparisons++;
						if (fresh.isEmpty()) {
							unsatShots++;
						}
						if (!fresh.equals(live)) {
							problem = "answer sets differ: fresh " + fresh.size() + " vs session " + live.size();
						}
					}
				}
				if (!enumerate) {
					// fuzz.partial: consume a few answer sets and abandon the search, so that values resting on enumeration
					// nogoods are on the level-0 trail at the next shot boundary. All of them must be distinct answer sets.
					int consume = PARTIAL ? 1 + rnd.nextInt(8) : 1;
					if (PARTIAL) {
						trace.set(trace.size() - 1, "SOLVE " + consume);
					}
					List<AnswerSet> several = session.solve().limit(consume).collect(Collectors.toList());
					Optional<AnswerSet> live = several.isEmpty() ? Optional.empty() : Optional.of(several.get(several.size() - 1));
					if (several.stream().map(RetentionFuzz::canon).distinct().count() != several.size()) {
						problem = "duplicate answer sets";
					}
					AlphaSession f = alpha.newSession();
					f.add(program);
					Optional<AnswerSet> fresh = f.solve().findFirst();
					if (live.isPresent() != fresh.isPresent()) {
						problem = "SAT/UNSAT differs: fresh " + fresh.isPresent() + " vs session " + live.isPresent();
					} else if (live.isPresent()) {
						// The session's model must be an answer set of the fresh program: pin it and re-solve.
						StringBuilder pin = new StringBuilder(program).append("\n");
						String model = canon(live.get());
						Set<String> atoms = new TreeSet<>(java.util.Arrays.asList(model.split(" ")));
						for (String a : atoms) {
							if (a.startsWith("c") || a.startsWith("in(") || a.startsWith("out(") || a.startsWith("z")) {
								pin.append(":- not ").append(a).append(".\n");
							}
						}
						AlphaSession g = alpha.newSession();
						g.add(pin.toString());
						Optional<AnswerSet> pinned = g.solve().findFirst();
						if (!pinned.isPresent() || !canon(pinned.get()).equals(model)) {
							problem = "session model is not an answer set of the program";
						}
					} else {
						unsatShots++;
					}
				}
				comparisons++;
				if (problem != null) {
					divergences++;
					System.out.println("DIVERGENCE session-seed=" + sessionSeed + " shot=" + shot + ": " + problem);
					System.out.println("  history: " + history);
					if (System.getProperty("fuzz.traceFile") != null) {
						try {
							java.nio.file.Files.write(java.nio.file.Paths.get(System.getProperty("fuzz.traceFile")), trace);
						} catch (java.io.IOException e) {
							throw new RuntimeException(e);
						}
					}
					break;
				}
			}
			if (session instanceof at.ac.tuwien.kr.alpha.api.impl.AlphaSessionImpl) {
				long[] st = ((at.ac.tuwien.kr.alpha.api.impl.AlphaSessionImpl) session).retentionStats();
				for (int i = 0; i < 4; i++) {
					stats[i] += st[i];
				}
			}
		}
		System.out.printf("family=%s heuristic=%s mode=%s sessions=%d comparisons=%d (enumerations %d, unsat shots %d) retractions=%d divergences=%d%n",
				family, heuristic, System.getProperty("alpha.session.retention", "closedworld"), sessions, comparisons, enumComparisons, unsatShots, retractions, divergences);
		System.out.printf("  head-rule adds=%d%n", headRuleAdds);
		System.out.printf("  retraction resets=%d learned-at-reset=%d dependent=%d kept=%d%n", stats[0], stats[1], stats[2], stats[3]);
	}
}
