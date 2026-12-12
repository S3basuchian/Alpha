import at.ac.tuwien.kr.alpha.api.impl.AlphaImpl;
import at.ac.tuwien.kr.alpha.api.impl.AlphaSessionImpl;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Scenario fuzzer (against clingo) for learned-nogood retention across rule retraction, after the two holes an
 * independent review found in rule provenance (both needed a specific operation order that random fuzzing rarely hits):
 * <ul>
 * <li>{@code dup}: pairs of constraints with the same ground nogood (body order reversed) share it through registry
 * deduplication, and the store keeps the FIRST owner's dependency set. Retract all first owners, solve (learning through
 * the shared nogoods), retract some other constraints, solve, then retract all second owners, solve.</li>
 * <li>{@code clobber}: turn learned binary nogoods into equal constraints, retract those constraints again (removing a
 * structural binary on the same watch-list entry as a learned one), solve, then retract the original rules one by one,
 * solving after each.</li>
 * </ul>
 * Every shot enumerates all answer sets and compares with clingo (duplicates included).
 *
 * Usage: ProvenanceScenarioFuzz <dup|clobber> <seconds> <seed>
 */
public final class ProvenanceScenarioFuzz {
	static Random rnd;
	static int n;

	public static void main(String[] args) throws Exception {
		String scenario = args[0];
		long deadline = System.currentTimeMillis() + Long.parseLong(args[1]) * 1000L;
		long seed = Long.parseLong(args[2]);
		AlphaImpl alpha = new AlphaImpl();
		long sessions = 0, shots = 0, bad = 0;
		while (System.currentTimeMillis() < deadline) {
			long sessionSeed = seed++;
			rnd = new Random(sessionSeed);
			n = 6 + rnd.nextInt(8);
			List<String> prog = new ArrayList<>();
			Set<String> keys = new HashSet<>();
			for (int i = 0; i < n; i++) {
				if (rnd.nextInt(4) != 0) {
					prog.add("{x" + i + "}.");
				}
			}
			List<String> rules = new ArrayList<>();
			for (int i = 2 + rnd.nextInt(n); i > 0; i--) {
				String r = atom() + " :- " + lit() + (rnd.nextBoolean() ? ", " + lit() : "") + ".";
				if (keys.add(key(alpha, r))) {
					rules.add(r);
				}
			}
			List<String> first = new ArrayList<>(), second = new ArrayList<>(), plain = new ArrayList<>();
			for (int i = n / 2 + rnd.nextInt(2 * n); i > 0; i--) {
				List<String> ls = new ArrayList<>();
				Set<String> used = new HashSet<>();
				for (int k = 2 + rnd.nextInt(2); ls.size() < k; ) {
					String l = lit();
					if (used.add(l.replace("not ", ""))) {
						ls.add(l);
					}
				}
				String c = ":- " + String.join(", ", ls) + ".";
				if (!keys.add(key(alpha, c))) {
					continue;
				}
				List<String> rev = new ArrayList<>(ls);
				java.util.Collections.reverse(rev);
				String c2 = ":- " + String.join(", ", rev) + ".";
				if ("dup".equals(scenario) && rnd.nextInt(3) == 0 && keys.add(key(alpha, c2))) {
					first.add(c);
					second.add(c2);
				} else {
					plain.add(c);
				}
			}
			prog.addAll(rules);
			prog.addAll(plain);
			prog.addAll(first);
			prog.addAll(second);
			if ("dup".equals(scenario) && first.isEmpty()) {
				continue;
			}
			sessions++;
			AlphaSessionImpl s = (AlphaSessionImpl) alpha.newSession();
			// One fragment per rule, first owners before second owners, so the first owner's nogood object is kept.
			for (String r : prog) {
				s.add(r);
			}
			List<String> trace = new ArrayList<>();
			trace.add("ADD " + String.join(" ", prog));
			List<List<String>> steps = new ArrayList<>();
			if ("dup".equals(scenario)) {
				List<String> some = plain.stream().filter(c -> rnd.nextInt(4) == 0).collect(Collectors.toList());
				steps.add(new ArrayList<>());
				steps.add(first);
				steps.add(some);
				steps.add(second);
			} else {
				steps.add(new ArrayList<>());
			}
			boolean failed = false;
			for (int phase = 0; !failed; phase++) {
				List<String> remove;
				if ("dup".equals(scenario)) {
					if (phase >= steps.size()) {
						break;
					}
					remove = steps.get(phase);
				} else if (phase == 0) {
					remove = new ArrayList<>();
				} else if (phase == 1) {
					// Learned binary nogoods become constraints (added), to be removed again in phase 2.
					List<String> added = new ArrayList<>();
					for (String[] ng : s.diagnoseLearnedNoGoods()) {
						String c = toConstraint(ng);
						if (c != null && ng.length == 2 && keys.add(key(alpha, c))) {
							added.add(c);
						}
					}
					if (added.isEmpty()) {
						break;
					}
					for (String c : added) {
						s.add(c);
						prog.add(c);
						trace.add("ADD " + c);
					}
					steps.add(added);
					remove = new ArrayList<>();
				} else if (phase == 2) {
					remove = steps.get(1);
				} else if (phase == 3) {
					remove = new ArrayList<>();
				} else if (phase - 4 < rules.size() + plain.size()) {
					List<String> originals = new ArrayList<>(rules);
					originals.addAll(plain);
					remove = java.util.Collections.singletonList(originals.get(phase - 4));
				} else {
					break;
				}
				for (String c : remove) {
					s.removeRules(c);
					prog.remove(c);
					trace.add("RDEL " + c);
				}
				trace.add("SOLVEALL");
				List<String> got = s.solve().map(RuleAddClingoFuzz::canon).collect(Collectors.toList());
				Set<String> expected = RuleAddClingoFuzz.clingo(String.join("\n", prog) + "\n");
				shots++;
				if (expected == null) {
					break;
				}
				Set<String> live = new TreeSet<>(got);
				if (live.size() != got.size() || !live.equals(expected)) {
					bad++;
					failed = true;
					System.out.println("DIVERGENCE scenario=" + scenario + " session-seed=" + sessionSeed + " phase=" + phase + ": clingo "
							+ expected.size() + " vs session " + got.size() + (live.size() != got.size() ? " (duplicates)" : "") + RuleAddClingoFuzz.diff(expected, live));
					RuleAddClingoFuzz.dump(trace, sessionSeed, "div-" + scenario);
				}
			}
		}
		System.out.printf("ProvenanceScenarioFuzz scenario=%s mode=%s sessions=%d shots=%d divergences=%d%n", scenario,
				System.getProperty("alpha.session.retention", "closedworld"), sessions, shots, bad);
		System.exit(0);
	}

	static String atom() {
		return "x" + rnd.nextInt(n);
	}

	static String lit() {
		return (rnd.nextInt(3) == 0 ? "not " : "") + atom();
	}

	static String key(AlphaImpl alpha, String rule) {
		return alpha.readProgramString(rule).getRules().get(0).toString();
	}

	/** A learned nogood (signed atom strings such as "T x3", "F x5") as a constraint; null if it mentions an internal atom. */
	static String toConstraint(String[] ng) {
		List<String> ls = new ArrayList<>();
		for (String l : ng) {
			String a = l.substring(2);
			if (!a.matches("x[0-9]+")) {
				return null;
			}
			ls.add(l.startsWith("T") ? a : "not " + a);
		}
		return ":- " + String.join(", ", ls) + ".";
	}
}
