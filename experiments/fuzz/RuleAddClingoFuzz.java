import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import at.ac.tuwien.kr.alpha.api.Alpha;
import at.ac.tuwien.kr.alpha.api.AlphaSession;
import at.ac.tuwien.kr.alpha.api.AnswerSet;
import at.ac.tuwien.kr.alpha.api.config.SystemConfig;
import at.ac.tuwien.kr.alpha.api.impl.AlphaImpl;
import at.ac.tuwien.kr.alpha.api.programs.Predicate;
import at.ac.tuwien.kr.alpha.api.programs.atoms.Atom;

/**
 * Differential fuzzer for head-bearing rule addition between shots, with clingo as an independent oracle.
 * Random programs over a small vocabulary (unary predicates over a domain d/1 plus propositional atoms): normal rules
 * with positive loops and negation, choice rules, constraints, and #count aggregates. Each session receives a random
 * interleaving of rule additions, fact additions and fact retractions; every shot is compared with clingo:
 * enumeration shots compare the full set of answer sets, first-model shots check membership and SAT/UNSAT.
 * On a mismatch the accumulated program is also solved by a fresh Alpha session to tell session bugs from
 * base-Alpha/normalization bugs.
 *
 * Needs -Dalpha.session.headRules=true. Usage: RuleAddClingoFuzz <seconds> <seed> [heuristic]
 */
public final class RuleAddClingoFuzz {

	static final int LIMIT = 2000;
	static final int SOLVE_TIMEOUT_S = Integer.getInteger("fuzz.timeout", 20);
	static final boolean AGG = !Boolean.getBoolean("fuzz.noAggregates");
	/** Known base-Alpha bugs (wrong in one-shot Alpha too): negated aggregates; aggregates in choice-rule bodies (crash). */
	static final boolean BASE_BUGS = Boolean.getBoolean("fuzz.baseBugs");
	/** Also retract rules and constraints (AlphaSessionImpl#removeRules) and re-add retracted ones. */
	static final boolean RULE_RETRACT = Boolean.getBoolean("fuzz.ruleRetract");
	/** No fact retractions (so a dropped learned nogood can only be due to a rule retraction). */
	static final boolean NO_FACT_RETRACT = Boolean.getBoolean("fuzz.noFactRetract");
	boolean noAggNow;

	static String canon(AnswerSet as) {
		TreeSet<String> out = new TreeSet<>();
		for (Predicate p : as.getPredicates()) {
			for (Atom a : as.getPredicateInstances(p)) {
				out.add(a.toString().replace(" ", ""));
			}
		}
		return String.join(" ", out);
	}

	static final String[] UN = {"p", "q", "r", "s", "t", "u"};
	static final String[] PROP = {"a", "b", "c", "e"};

	static final class Gen {
		final Random rnd;
		final int dom;
		Gen(Random rnd, int dom) {
			this.rnd = rnd;
			this.dom = dom;
		}

		String term() {
			return rnd.nextInt(3) == 0 ? String.valueOf(1 + rnd.nextInt(dom)) : "X";
		}

		/** A body literal; unary literals use variable X (bound by d(X)) or a constant. */
		boolean aggOk = true;

		String lit(boolean allowNeg) {
			boolean neg = allowNeg && rnd.nextInt(5) < 2;
			String atom;
			int k = rnd.nextInt(10);
			if (k < 6) {
				atom = UN[rnd.nextInt(UN.length)] + "(" + term() + ")";
			} else if (k < 9) {
				atom = PROP[rnd.nextInt(PROP.length)];
			} else if (AGG && aggOk) {
				if (!BASE_BUGS) {
					neg = false;
				}
				String op = rnd.nextBoolean() ? ">=" : "<=";
				return (neg ? "not " : "") + "#count{Y: " + UN[rnd.nextInt(UN.length)] + "(Y)} " + op + " " + rnd.nextInt(dom + 1);
			} else {
				atom = PROP[rnd.nextInt(PROP.length)];
			}
			return (neg ? "not " : "") + atom;
		}

		String body(int n) {
			List<String> lits = new ArrayList<>();
			lits.add("d(X)");
			for (int i = 0; i < n; i++) {
				lits.add(lit(true));
			}
			return String.join(", ", lits);
		}

		String head() {
			return rnd.nextInt(4) == 0 ? PROP[rnd.nextInt(PROP.length)] : UN[rnd.nextInt(UN.length)] + "(" + (rnd.nextInt(4) == 0 ? String.valueOf(1 + rnd.nextInt(dom)) : "X") + ")";
		}

		String rule() {
			int k = rnd.nextInt(20);
			if (k < 11) {
				return head() + " :- " + body(1 + rnd.nextInt(3)) + ".";
			} else if (k < 14) {
				aggOk = BASE_BUGS;
				String r = "{" + head() + "} :- " + body(rnd.nextInt(2)) + ".";
				aggOk = true;
				return r;
			} else if (k < 17) {
				return ":- " + body(1 + rnd.nextInt(3)) + ".";
			} else {
				// Positive loop between two predicates (unfounded-set material).
				String x = UN[rnd.nextInt(UN.length)], y = UN[rnd.nextInt(UN.length)];
				return rnd.nextBoolean() ? x + "(X) :- " + y + "(X), d(X)." : x + "(X) :- " + y + "(X), d(X), " + lit(true) + ".";
			}
		}

		String fact() {
			return rnd.nextInt(4) == 0 ? PROP[rnd.nextInt(PROP.length)] + "." : UN[rnd.nextInt(UN.length)] + "(" + (1 + rnd.nextInt(dom)) + ").";
		}
	}

	/** All answer sets by clingo (null if more than LIMIT). Atoms of d/1 included, like Alpha. */
	static Set<String> clingo(String program) throws Exception {
		Path f = Files.createTempFile(Paths.get(System.getProperty("fuzz.tmp", "/tmp")), "prog", ".lp");
		Files.write(f, program.getBytes(StandardCharsets.UTF_8));
		ProcessBuilder pb = new ProcessBuilder("clingo", "0", "--verbose=0", "--warn=none", f.toString());
		pb.redirectError(ProcessBuilder.Redirect.DISCARD);
		Process p = pb.start();
		Set<String> models = new TreeSet<>();
		boolean sat = false, unsat = false;
		try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
			String line;
			while ((line = r.readLine()) != null) {
				if (line.equals("SATISFIABLE")) {
					sat = true;
				} else if (line.equals("UNSATISFIABLE")) {
					unsat = true;
				} else if (line.startsWith("*** ") || line.contains("error")) {
					throw new IllegalStateException("clingo: " + line + "\n" + program);
				} else if (!line.startsWith("%") && !line.contains("Warn") && !line.startsWith("  ")) {
					TreeSet<String> atoms = new TreeSet<>();
					for (String a : line.trim().split(" ")) {
						if (!a.isEmpty()) {
							atoms.add(a);
						}
					}
					models.add(String.join(" ", atoms));
				}
			}
		}
		p.waitFor();
		Files.delete(f);
		if (!sat && !unsat) {
			throw new IllegalStateException("clingo gave no verdict for\n" + program);
		}
		if (unsat) {
			models.clear();
		}
		return models.size() > LIMIT ? null : models;
	}

	static Alpha alpha(String heuristic) {
		SystemConfig cfg = new SystemConfig();
		if (heuristic != null) {
			cfg.setBranchingHeuristicName(heuristic);
		}
		return new AlphaImpl(cfg);
	}

	public static void main(String[] args) throws Exception {
		long deadline = System.currentTimeMillis() + Long.parseLong(args[0]) * 1000L;
		long seed = Long.parseLong(args[1]);
		String heuristic = args.length > 2 ? args[2] : null;
		Alpha alpha = alpha(heuristic);
		ExecutorService ex = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r);
			t.setDaemon(true);
			return t;
		});
		long errors = 0, sessions = 0, comparisons = 0, enums = 0, ruleAdds = 0, retractions = 0, unsat = 0, skipped = 0, divergences = 0, baseBugs = 0, timeouts = 0;
		long ruleRetractions = 0, ruleRetractionsRefused = 0, ruleReAdds = 0;
		outer:
		while (System.currentTimeMillis() < deadline) {
			long sessionSeed = seed++;
			Random rnd = new Random(sessionSeed);
			Gen g = new Gen(rnd, 2 + rnd.nextInt(3));
			List<String> rules = new ArrayList<>();
			Set<String> facts = new LinkedHashSet<>();
			StringBuilder dom = new StringBuilder();
			for (int i = 1; i <= g.dom; i++) {
				dom.append("d(").append(i).append("). ");
			}
			int initialRules = rnd.nextInt(4);
			for (int i = 0; i < initialRules; i++) {
				rules.add(g.rule());
			}
			if (RULE_RETRACT && !rules.isEmpty() && rnd.nextBoolean() && !rules.get(rules.size() - 1).contains("#")) {
				// A twin in the initial program; an instance (X replaced) is ground, so it takes the grounder's bootstrap path.
				rules.add(twin(rules.get(rules.size() - 1), rnd, g.dom));
			}
			for (int i = rnd.nextInt(4); i > 0; i--) {
				facts.add(g.fact());
			}
			AlphaSession session = alpha.newSession();
			List<String> trace = new ArrayList<>();
			String init = dom + String.join(" ", rules) + " " + String.join(" ", facts);
			session.add(init);
			trace.add("ADD " + init);
			sessions++;
			List<String> retracted = new ArrayList<>();
			if (RULE_RETRACT && rnd.nextBoolean()) {
				// A solve whose stream is never consumed: the grounder exists but has not ground anything yet.
				try {
					session.solve();
				} catch (RuntimeException e) {
					errors++;
					System.out.println("EXCEPTION session-seed=" + sessionSeed + " lazy solve: " + e);
					continue outer;
				}
				trace.add("SOLVELAZY");
			}
			if (RULE_RETRACT && !rules.isEmpty() && rnd.nextInt(3) == 0) {
				// Retraction before the first solve.
				String r = rnd.nextBoolean() ? rules.get(rules.size() - 1) : rules.get(rnd.nextInt(rules.size()));
				try {
					((at.ac.tuwien.kr.alpha.api.impl.AlphaSessionImpl) session).removeRules(r);
					rules.removeIf(x -> sameRule(alpha, x, r));
					retracted.add(r);
					trace.add("RDEL " + r);
					ruleRetractions++;
				} catch (UnsupportedOperationException refused) {
					ruleRetractionsRefused++;
				}
			}
			int shots = 4 + rnd.nextInt(10);
			for (int shot = 0; shot < shots; shot++) {
				if (shot > 0) {
					if (RULE_RETRACT && rnd.nextInt(6) == 0) {
						// A solve whose stream is never consumed: the grounder exists but has not ground anything yet.
						try {
							session.solve();
						} catch (RuntimeException e) {
							errors++;
							System.out.println("EXCEPTION session-seed=" + sessionSeed + " lazy solve: " + e);
							continue outer;
						}
						trace.add("SOLVELAZY");
					}
					int edits = 1 + rnd.nextInt(3);
					for (int k = 0; k < edits; k++) {
						int c = rnd.nextInt(10);
						if (RULE_RETRACT && c == 2 && rules.stream().anyMatch(x -> !x.contains("#"))) {
							// A twin of a rule: another text with (some of) the same ground nogoods, so that nogoods get shared.
							List<String> plain = rules.stream().filter(x -> !x.contains("#")).collect(Collectors.toList());
							String r = twin(plain.get(rnd.nextInt(plain.size())), rnd, g.dom);
							rules.add(r);
							session.add(r);
							trace.add("ADD " + r);
							ruleAdds++;
						} else if (RULE_RETRACT && c >= 3 && c < 5) {
							// Retract a rule or constraint of the program (sometimes one that is not in it).
							String r = rules.isEmpty() || rnd.nextInt(8) == 0 ? g.rule() : rules.get(rnd.nextInt(rules.size()));
							try {
								((at.ac.tuwien.kr.alpha.api.impl.AlphaSessionImpl) session).removeRules(r);
								rules.removeIf(x -> sameRule(alpha, x, r));
								retracted.add(r);
								trace.add("RDEL " + r);
								ruleRetractions++;
							} catch (UnsupportedOperationException refused) {
								ruleRetractionsRefused++;
							}
						} else if (RULE_RETRACT && c == 9 && !retracted.isEmpty()) {
							// Re-add a retracted rule (possibly within the shot that retracted it).
							String r = retracted.get(rnd.nextInt(retracted.size()));
							rules.add(r);
							session.add(r);
							trace.add("ADD " + r);
							ruleReAdds++;
						} else if (c < 5) {
							String r = g.rule();
							rules.add(r);
							session.add(r);
							trace.add("ADD " + r);
							ruleAdds++;
						} else if (c < 8 || facts.isEmpty() || NO_FACT_RETRACT) {
							String f = g.fact();
							if (facts.add(f)) {
								session.add(f);
								trace.add("ADD " + f);
							}
						} else {
							List<String> fl = new ArrayList<>(facts);
							String f = fl.get(rnd.nextInt(fl.size()));
							facts.remove(f);
							session.removeFacts(f);
							trace.add("DEL " + f);
							retractions++;
						}
					}
				}
				String program = dom + "\n" + String.join("\n", rules) + "\n" + String.join(" ", facts) + "\n";
				Set<String> expected = clingo(program);
				boolean enumerate = rnd.nextInt(3) != 0;
				trace.add(enumerate ? "SOLVEALL" : "SOLVE");
				final AlphaSession s = session;
				Future<Object> fut = ex.submit(() -> enumerate
						? s.solve().limit(LIMIT + 1).map(RuleAddClingoFuzz::canon).collect(Collectors.toList())
						: s.solve().findFirst().map(RuleAddClingoFuzz::canon));
				Object got;
				try {
					got = fut.get(SOLVE_TIMEOUT_S, TimeUnit.SECONDS);
				} catch (java.util.concurrent.TimeoutException te) {
					timeouts++;
					System.out.println("TIMEOUT session-seed=" + sessionSeed + " shot=" + shot);
					dump(trace, sessionSeed, "timeout");
					// The worker thread cannot be stopped; replace the executor and abandon this session.
					ex = Executors.newSingleThreadExecutor(r -> {
						Thread t = new Thread(r);
						t.setDaemon(true);
						return t;
					});
					continue outer;
				} catch (java.util.concurrent.ExecutionException ee) {
					errors++;
					System.out.println("EXCEPTION session-seed=" + sessionSeed + " shot=" + shot + ": " + ee.getCause());
					System.out.println("  trace: " + trace);
					dump(trace, sessionSeed, "exception");
					continue outer;
				}
				if (expected == null) {
					skipped++;
					continue;
				}
				comparisons++;
				if (expected.isEmpty()) {
					unsat++;
				}
				String problem = null;
				if (enumerate) {
					enums++;
					@SuppressWarnings("unchecked")
					List<String> liveList = (List<String>) got;
					Set<String> live = new TreeSet<>(liveList);
					if (live.size() != liveList.size()) {
						problem = "duplicate answer sets: " + liveList.size() + " enumerated, " + live.size() + " distinct";
					} else if (!live.equals(expected)) {
						problem = "answer sets differ: clingo " + expected.size() + " vs session " + live.size() + diff(expected, live);
					}
				} else {
					@SuppressWarnings("unchecked")
					Optional<String> first = (Optional<String>) got;
					if (first.isPresent() != !expected.isEmpty()) {
						problem = "SAT/UNSAT differs: clingo " + !expected.isEmpty() + " vs session " + first.isPresent();
					} else if (first.isPresent() && !expected.contains(first.get())) {
						problem = "session model not an answer set: " + first.get();
					}
				}
				if (problem != null) {
					AlphaSession fresh = alpha.newSession();
					fresh.add(program);
					Set<String> freshSets = fresh.solve().limit(LIMIT + 1).map(RuleAddClingoFuzz::canon).collect(Collectors.toCollection(TreeSet::new));
					boolean base = !freshSets.equals(expected);
					if (base) {
						baseBugs++;
					} else {
						divergences++;
					}
					System.out.println((base ? "BASE-ALPHA-MISMATCH" : "DIVERGENCE") + " session-seed=" + sessionSeed + " shot=" + shot + ": " + problem);
					System.out.println("  program: " + program.replace("\n", " "));
					dump(trace, sessionSeed, base ? "base" : "div");
					continue outer;
				}
			}
		}
		System.out.printf("RuleAddClingoFuzz heuristic=%s mode=%s sessions=%d comparisons=%d (enumerations %d, unsat %d, skipped>limit %d) rule-adds=%d retractions=%d rule-retractions=%d (refused %d) rule-re-adds=%d divergences=%d base-alpha-mismatches=%d timeouts=%d exceptions=%d%n",
				heuristic, System.getProperty("alpha.session.retention", "closedworld"), sessions, comparisons, enums, unsat, skipped, ruleAdds, retractions, ruleRetractions, ruleRetractionsRefused, ruleReAdds, divergences, baseBugs, timeouts, errors);
		System.exit(0);
	}

	/** Rules are matched as Alpha matches them in removeRules: by parsed text (the body is a set, so its order does not count). */
	static boolean sameRule(Alpha alpha, String a, String b) {
		return alpha.readProgramString(a).getRules().get(0).toString().equals(alpha.readProgramString(b).getRules().get(0).toString());
	}

	/** The rule with its body literals in another order, or with X replaced by a constant (an instance of it). */
	static String twin(String rule, Random rnd, int dom) {
		int sep = rule.indexOf(":-");
		String head = rule.substring(0, sep);
		String body = rule.substring(sep + 2, rule.length() - 1).trim();
		if (rnd.nextBoolean() && rule.contains("X")) {
			return rule.replaceAll("\\bX\\b", String.valueOf(1 + rnd.nextInt(dom)));
		}
		List<String> lits = new ArrayList<>(java.util.Arrays.asList(body.split(", ")));
		java.util.Collections.shuffle(lits, rnd);
		return head + ":- " + String.join(", ", lits) + ".";
	}

	static String diff(Set<String> expected, Set<String> live) {
		StringBuilder sb = new StringBuilder();
		int n = 0;
		for (String m : expected) {
			if (!live.contains(m) && n++ < 2) {
				sb.append("\n    only clingo:  {").append(m).append("}");
			}
		}
		n = 0;
		for (String m : live) {
			if (!expected.contains(m) && n++ < 2) {
				sb.append("\n    only session: {").append(m).append("}");
			}
		}
		return sb.toString();
	}

	static void dump(List<String> trace, long seed, String kind) {
		String dir = System.getProperty("fuzz.traceDir");
		if (dir == null) {
			return;
		}
		try {
			Files.write(Paths.get(dir, kind + "-" + seed + ".txt"), trace);
		} catch (java.io.IOException e) {
			throw new RuntimeException(e);
		}
	}
}
