import at.ac.tuwien.kr.alpha.api.Alpha;
import at.ac.tuwien.kr.alpha.api.impl.AlphaSessionImpl;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Differential fuzzer (against clingo) for learned-nogood retention across rule and constraint retraction
 * (AlphaSessionImpl#removeRules with rule provenance). Programs are propositional and search-hard (random 3-literal
 * constraints near the satisfiability threshold over choice atoms, plus derived atoms with negation and positive
 * loops), so every first-model shot learns many nogoods; then rules and constraints that took part in that search are
 * retracted (and re-added), and the next shots must still agree with clingo. First-model shots keep their learned
 * nogoods across the shot boundary (enumeration-derived ones are purged), so most shots are first-model shots.
 *
 * Usage: RuleProvenanceFuzz <seconds> <seed>   (needs -Dalpha.session.headRules=true; trace dir: -Dfuzz.traceDir)
 */
public final class RuleProvenanceFuzz {
	static final boolean LATE_RULES = Boolean.getBoolean("fuzz.lateRules");


	public static void main(String[] args) throws Exception {
		long deadline = System.currentTimeMillis() + Long.parseLong(args[0]) * 1000L;
		long seed = Long.parseLong(args[1]);
		Alpha alpha = RuleAddClingoFuzz.alpha(null);
		long sessions = 0, comparisons = 0, enums = 0, unsat = 0, removals = 0, readds = 0, divergences = 0, errors = 0, skipped = 0;
		outer:
		while (System.currentTimeMillis() < deadline) {
			long sessionSeed = seed++;
			Random rnd = new Random(sessionSeed);
			int n = 10 + rnd.nextInt(8);
			int derived = 3 + rnd.nextInt(4);
			List<String> rules = new ArrayList<>();
			for (int i = 1; i <= n; i++) {
				rules.add("{x" + i + "}.");
			}
			for (int j = 1; j <= derived; j++) {
				for (int k = 1 + rnd.nextInt(2); k > 0; k--) {
					rules.add(canon(alpha, "y" + j + " :- " + lits(rnd, n, derived, 1 + rnd.nextInt(3)) + "."));
				}
			}
			int constraints = (int) (n * (3.2 + rnd.nextDouble() * 1.4));
			for (int c = 0; c < constraints; c++) {
				rules.add(canon(alpha, ":- " + lits(rnd, n, derived, 3) + "."));
			}
			// Distinct texts only: removeRules removes every copy of a rule.
			rules = new ArrayList<>(new java.util.LinkedHashSet<>(rules));
			AlphaSessionImpl session = (AlphaSessionImpl) alpha.newSession();
			List<String> trace = new ArrayList<>();
			// fuzz.lateRules: only the choice rules form the base; the rest come after a first solve, so every
			// retracted rule carries a provenance bit (base rules have none and force a drop-all).
			if (LATE_RULES) {
				String choices = String.join(" ", rules.subList(0, n));
				String rest = String.join(" ", rules.subList(n, rules.size()));
				session.add(choices);
				trace.add("ADD " + choices);
				session.solve().count();
				trace.add("SOLVE");
				session.add(rest);
				trace.add("ADD " + rest);
			} else {
				String init = String.join(" ", rules);
				session.add(init);
				trace.add("ADD " + init);
			}
			sessions++;
			List<String> removed = new ArrayList<>();
			int shots = 6 + rnd.nextInt(10);
			for (int shot = 0; shot < shots; shot++) {
				if (shot > 0) {
					for (int k = 1 + rnd.nextInt(3); k > 0; k--) {
						int c = rnd.nextInt(10);
						if (c < 6 && rules.size() > n) {
							// Retract a derived rule or a constraint (never the choice rules, to keep the search space).
							String r = rules.get(n + rnd.nextInt(rules.size() - n));
							session.removeRules(r);
							rules.remove(r);
							removed.add(r);
							trace.add("RDEL " + r);
							removals++;
						} else if (c < 8 && !removed.isEmpty()) {
							String r = removed.remove(rnd.nextInt(removed.size()));
							if (!rules.contains(r)) {
								rules.add(r);
								session.add(r);
								trace.add("ADD " + r);
								readds++;
							}
						} else if (c == 8 && rules.size() > n) {
							// A twin: a constraint (or rule) with its body in another order. Same ground nogoods, other
							// text, so registry deduplication shares nogoods between two rules.
							String r = rules.get(n + rnd.nextInt(rules.size() - n));
							String twin = canon(alpha, shuffled(r, rnd));
							if (!rules.contains(twin)) {
								rules.add(twin);
								session.add(twin);
								trace.add("ADD " + twin);
							}
						} else {
							// Often a binary constraint: it can equal a learned binary nogood (same watch-list entry).
							String r = canon(alpha, rnd.nextBoolean() ? ":- " + lits(rnd, n, derived, 2 + rnd.nextInt(2)) + "."
									: "y" + (1 + rnd.nextInt(derived)) + " :- " + lits(rnd, n, derived, 1 + rnd.nextInt(3)) + ".");
							if (!rules.contains(r)) {
								rules.add(r);
								session.add(r);
								trace.add("ADD " + r);
							}
						}
					}
				}
				String program = String.join("\n", rules) + "\n";
				Set<String> expected = RuleAddClingoFuzz.clingo(program);
				boolean enumerate = rnd.nextInt(4) == 0;
				trace.add(enumerate ? "SOLVEALL" : "SOLVE");
				String problem = null;
				try {
					if (enumerate) {
						List<String> list = session.solve().limit(RuleAddClingoFuzz.LIMIT + 1).map(RuleAddClingoFuzz::canon).collect(Collectors.toList());
						if (expected == null) {
							skipped++;
							continue;
						}
						enums++;
						Set<String> live = new TreeSet<>(list);
						if (live.size() != list.size()) {
							problem = "duplicate answer sets";
						} else if (!live.equals(expected)) {
							problem = "answer sets differ: clingo " + expected.size() + " vs session " + live.size() + RuleAddClingoFuzz.diff(expected, live);
						}
					} else {
						Optional<String> first = session.solve().findFirst().map(RuleAddClingoFuzz::canon);
						if (expected == null) {
							// More than LIMIT answer sets: certainly satisfiable; only the model itself is not checked.
							if (!first.isPresent()) {
								problem = "session UNSAT, clingo has more than " + RuleAddClingoFuzz.LIMIT + " answer sets";
							}
						} else if (first.isPresent() != !expected.isEmpty()) {
							problem = "SAT/UNSAT differs: clingo " + !expected.isEmpty() + " vs session " + first.isPresent();
						} else if (first.isPresent() && !expected.contains(first.get())) {
							problem = "session model not an answer set: " + first.get();
						}
					}
				} catch (RuntimeException e) {
					errors++;
					System.out.println("EXCEPTION session-seed=" + sessionSeed + " shot=" + shot + ": " + e);
					RuleAddClingoFuzz.dump(trace, sessionSeed, "exception");
					continue outer;
				}
				comparisons++;
				if (expected != null && expected.isEmpty()) {
					unsat++;
				}
				if (problem != null) {
					divergences++;
					System.out.println("DIVERGENCE session-seed=" + sessionSeed + " shot=" + shot + ": " + problem);
					RuleAddClingoFuzz.dump(trace, sessionSeed, "div");
					continue outer;
				}
			}
		}
		System.out.printf("RuleProvenanceFuzz mode=%s sessions=%d comparisons=%d (enumerations %d, unsat %d, skipped %d) rule-removals=%d re-adds=%d divergences=%d exceptions=%d%n",
				System.getProperty("alpha.session.retention", "closedworld"), sessions, comparisons, enums, unsat, skipped, removals, readds, divergences, errors);
		System.exit(0);
	}

	/** The rule with its body literals shuffled. */
	static String shuffled(String rule, Random rnd) {
		int sep = rule.indexOf(":-");
		String body = rule.substring(sep + 2, rule.length() - 1).trim();
		List<String> lits = new ArrayList<>(java.util.Arrays.asList(body.split(", ")));
		java.util.Collections.shuffle(lits, rnd);
		return rule.substring(0, sep) + ":- " + String.join(", ", lits) + ".";
	}

	/** Alpha's text of the rule: removeRules matches rules by it (the body is a set, its order does not count). */
	static String canon(Alpha alpha, String rule) {
		return alpha.readProgramString(rule).getRules().get(0).toString();
	}

	/** k distinct-atom literals over x1..xn and y1..yd, each negated with probability 1/2. */
	static String lits(Random rnd, int n, int d, int k) {
		List<String> out = new ArrayList<>();
		Set<String> atoms = new java.util.HashSet<>();
		while (out.size() < k) {
			String a = rnd.nextInt(4) == 0 ? "y" + (1 + rnd.nextInt(d)) : "x" + (1 + rnd.nextInt(n));
			if (atoms.add(a)) {
				out.add((rnd.nextBoolean() ? "not " : "") + a);
			}
		}
		// Safety: a rule needs no positive literal here (propositional), but clingo/Alpha both accept it.
		return String.join(", ", out);
	}
}
