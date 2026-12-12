import at.ac.tuwien.kr.alpha.api.Alpha;
import at.ac.tuwien.kr.alpha.api.impl.AlphaSessionImpl;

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

/**
 * Differential fuzzer (session vs clingo) aimed at closed-world retention of FOUNDEDNESS nogoods, in particular at the
 * per-predicate dependency cone (-Dalpha.session.foundednessCone=true). Programs have several unary derived predicates
 * q1..qk with positive recursion through binary edges (unfounded loops), even loops (choices), negation chains between
 * them, and input predicates f1..f3 / e. Every shot adds or retracts a few facts over inputs AND over derived
 * predicates, so a fact lands sometimes inside and sometimes outside the cone of a learned foundedness nogood.
 * With -Dfuzz.rules=true shots also add derived rules (that pull predicates into cones) and retract them.
 * Usage: ConeFuzz <seconds> <seed>   (needs -Dalpha.session.headRules=true; trace dir: -Dfuzz.traceDir)
 */
public final class ConeFuzz {
	static final boolean RULES = Boolean.getBoolean("fuzz.rules");

	public static void main(String[] args) throws Exception {
		long deadline = System.currentTimeMillis() + Long.parseLong(args[0]) * 1000L;
		long seed = Long.parseLong(args[1]);
		Alpha alpha = RuleAddClingoFuzz.alpha(args.length > 2 ? args[2] : null);
		ExecutorService ex = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r);
			t.setDaemon(true);
			return t;
		});
		long sessions = 0, comparisons = 0, enums = 0, unsat = 0, skipped = 0, divergences = 0, errors = 0, timeouts = 0, adds = 0, dels = 0, ruleOps = 0;
		outer:
		while (System.currentTimeMillis() < deadline) {
			long sessionSeed = seed++;
			Random rnd = new Random(sessionSeed);
			int dom = 3 + rnd.nextInt(3);
			int k = 3 + rnd.nextInt(4);
			List<String> rules = new ArrayList<>();
			int nrules = k + 2 + rnd.nextInt(2 * k);
			for (int i = 0; i < nrules; i++) {
				rules.add(rule(rnd, k));
			}
			// An even loop between two derived predicates (a choice), sometimes two.
			for (int c = rnd.nextInt(3); c > 0; c--) {
				int a = 1 + rnd.nextInt(k), b = 1 + rnd.nextInt(k);
				if (a != b) {
					rules.add("q" + a + "(X) :- d(X), not q" + b + "(X)" + (rnd.nextBoolean() ? ", f" + (1 + rnd.nextInt(3)) + "(X)" : "") + ".");
					rules.add("q" + b + "(X) :- d(X), not q" + a + "(X).");
				}
			}
			for (int c = rnd.nextInt(3); c > 0; c--) {
				rules.add(":- " + bodyLit(rnd, k, "X", true) + ", " + bodyLit(rnd, k, "X", rnd.nextBoolean()) + ", d(X).");
			}
			rules = new ArrayList<>(new LinkedHashSet<>(rules));
			Set<String> facts = new LinkedHashSet<>();
			for (int x = 1; x <= dom; x++) {
				facts.add("d(" + x + ").");
			}
			for (int i = rnd.nextInt(2 * dom); i > 0; i--) {
				facts.add(randomFact(rnd, k, dom));
			}
			AlphaSessionImpl session = (AlphaSessionImpl) alpha.newSession();
			List<String> trace = new ArrayList<>();
			String init = String.join(" ", rules) + " " + String.join(" ", facts);
			session.add(init);
			trace.add("ADD " + init);
			sessions++;
			List<String> addedRules = new ArrayList<>();
			int shots = 5 + rnd.nextInt(12);
			for (int shot = 0; shot < shots; shot++) {
				if (shot > 0) {
					for (int op = 1 + rnd.nextInt(3); op > 0; op--) {
						int c = rnd.nextInt(10);
						if (RULES && c == 0) {
							String r = rule(rnd, k);
							if (!rules.contains(r)) {
								r = RuleProvenanceFuzz.canon(alpha, r);
								if (!rules.contains(r)) {
									rules.add(r);
									addedRules.add(r);
									session.add(r);
									trace.add("ADD " + r);
									ruleOps++;
								}
							}
						} else if (RULES && c == 1 && !addedRules.isEmpty()) {
							String r = addedRules.remove(rnd.nextInt(addedRules.size()));
							session.removeRules(r);
							// removeRules removes every rule with the same text (body order aside), base copies included.
							final String gone = r;
							rules.removeIf(x -> RuleAddClingoFuzz.sameRule(alpha, x, gone));
							addedRules.removeIf(x -> RuleAddClingoFuzz.sameRule(alpha, x, gone));
							trace.add("RDEL " + r);
							ruleOps++;
						} else if (c < 6 || facts.size() <= dom) {
							String f = randomFact(rnd, k, dom);
							if (facts.add(f)) {
								session.add(f);
								trace.add("ADD " + f);
								adds++;
							}
						} else {
							List<String> removable = facts.stream().filter(f -> !f.startsWith("d(")).collect(Collectors.toList());
							if (!removable.isEmpty()) {
								String f = removable.get(rnd.nextInt(removable.size()));
								facts.remove(f);
								session.removeFacts(f);
								trace.add("DEL " + f);
								dels++;
							}
						}
					}
				}
				String program = String.join("\n", rules) + "\n" + String.join(" ", facts) + "\n";
				Set<String> expected = RuleAddClingoFuzz.clingo(program);
				boolean enumerate = rnd.nextInt(3) == 0;
				trace.add(enumerate ? "SOLVEALL" : "SOLVE");
				String problem = null;
				try {
					Future<Object> fut = ex.submit(() -> enumerate
							? session.solve().limit(RuleAddClingoFuzz.LIMIT + 1).map(RuleAddClingoFuzz::canon).collect(Collectors.toList())
							: session.solve().findFirst().map(RuleAddClingoFuzz::canon));
					Object result;
					try {
						result = fut.get(60, TimeUnit.SECONDS);
					} catch (java.util.concurrent.TimeoutException te) {
						timeouts++;
						System.out.println("TIMEOUT session-seed=" + sessionSeed + " shot=" + shot);
						RuleAddClingoFuzz.dump(trace, sessionSeed, "timeout");
						// The stuck thread keeps the session; start a fresh executor for the next session.
						fut.cancel(true);
						ex = Executors.newSingleThreadExecutor(r -> {
							Thread t = new Thread(r);
							t.setDaemon(true);
							return t;
						});
						continue outer;
					}
					if (enumerate) {
						@SuppressWarnings("unchecked")
						List<String> list = (List<String>) result;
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
						@SuppressWarnings("unchecked")
						Optional<String> first = (Optional<String>) result;
						if (expected == null) {
							if (!first.isPresent()) {
								problem = "session UNSAT, clingo has more than " + RuleAddClingoFuzz.LIMIT + " answer sets";
							}
						} else if (first.isPresent() != !expected.isEmpty()) {
							problem = "SAT/UNSAT differs: clingo " + !expected.isEmpty() + " vs session " + first.isPresent();
						} else if (first.isPresent() && !expected.contains(first.get())) {
							problem = "session model not an answer set: " + first.get();
						}
					}
				} catch (java.util.concurrent.ExecutionException e) {
					errors++;
					System.out.println("EXCEPTION session-seed=" + sessionSeed + " shot=" + shot + ": " + e.getCause());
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
		System.out.printf("ConeFuzz mode=%s cone=%s rules=%s sessions=%d comparisons=%d (enumerations %d, unsat %d, skipped %d) fact-adds=%d fact-dels=%d rule-ops=%d divergences=%d exceptions=%d timeouts=%d%n",
				System.getProperty("alpha.session.retention", "closedworld"), System.getProperty("alpha.session.foundednessCone", "false"), RULES,
				sessions, comparisons, enums, unsat, skipped, adds, dels, ruleOps, divergences, errors, timeouts);
		System.exit(0);
	}

	/** A derived-predicate rule; bodies are safe through d(X) and e(X,Y). Often positively recursive. */
	static String rule(Random rnd, int k) {
		String head = "q" + (1 + rnd.nextInt(k));
		int shape = rnd.nextInt(5);
		if (shape <= 1) {
			// Positive step along an edge: q(Y) :- q'(X), e(X,Y) [, extra]. Builds positive loops.
			return head + "(Y) :- q" + (1 + rnd.nextInt(k)) + "(X), e(X,Y)" + (rnd.nextBoolean() ? ", " + bodyLit(rnd, k, "Y", rnd.nextBoolean()) : "") + ".";
		}
		if (shape == 2) {
			// Seed: from an input predicate.
			return head + "(X) :- f" + (1 + rnd.nextInt(3)) + "(X)" + (rnd.nextBoolean() ? ", " + bodyLit(rnd, k, "X", false) : "") + ".";
		}
		// Mixed body over X, at least one positive literal for safety.
		return head + "(X) :- d(X), " + bodyLit(rnd, k, "X", rnd.nextBoolean()) + (rnd.nextBoolean() ? ", " + bodyLit(rnd, k, "X", rnd.nextBoolean()) : "") + ".";
	}

	static String bodyLit(Random rnd, int k, String v, boolean negated) {
		String atom = rnd.nextInt(3) == 0 ? "f" + (1 + rnd.nextInt(3)) + "(" + v + ")" : "q" + (1 + rnd.nextInt(k)) + "(" + v + ")";
		return (negated ? "not " : "") + atom;
	}

	static String randomFact(Random rnd, int k, int dom) {
		int c = rnd.nextInt(10);
		int x = 1 + rnd.nextInt(dom);
		if (c < 4) {
			return "e(" + x + "," + (1 + rnd.nextInt(dom)) + ").";
		}
		if (c < 8) {
			return "f" + (1 + rnd.nextInt(3)) + "(" + x + ").";
		}
		// A fact over a derived predicate: direct support inside some cones.
		return "q" + (1 + rnd.nextInt(k)) + "(" + x + ").";
	}
}
