import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import at.ac.tuwien.kr.alpha.api.AlphaSession;
import at.ac.tuwien.kr.alpha.api.config.SystemConfig;
import at.ac.tuwien.kr.alpha.api.impl.AlphaImpl;

/**
 * Replays a RuleAddClingoFuzz / ReplaySession trace (one statement or several per ADD line; DEL removes one fact;
 * SOLVE / SOLVEALL) and compares the session's answer sets at the LAST solve with clingo's. Rules and facts are kept
 * apart (no text replacement), so DEL cannot touch rule bodies. Prints AGREES / DIVERGES; exit code 1 on divergence.
 */
public final class ClingoReplay {
	public static void main(String[] args) throws Exception {
		List<String> lines = Files.readAllLines(Paths.get(args[0]));
		int last = -1;
		for (int i = 0; i < lines.size(); i++) {
			if (lines.get(i).startsWith("SOLVE")) {
				last = i;
			}
		}
		SystemConfig config = new SystemConfig();
		if (args.length > 1) {
			config.setBranchingHeuristicName(args[1]);
		}
		AlphaSession session = new AlphaImpl(config).newSession();
		List<String> rules = new ArrayList<>();
		Set<String> facts = new LinkedHashSet<>();
		for (int i = 0; i <= last; i++) {
			String l = lines.get(i);
			if (l.startsWith("ADD ")) {
				String code = l.substring(4);
				session.add(code);
				for (String st : code.split("(?<=\\.)\\s+(?![0-9])")) {
					st = st.trim();
					if (st.isEmpty()) {
						continue;
					}
					if (st.contains(":-") || st.startsWith("{")) {
						rules.add(st);
					} else {
						facts.add(st);
					}
				}
			} else if (l.startsWith("RDEL ")) {
				String r = l.substring(5).trim();
				((at.ac.tuwien.kr.alpha.api.impl.AlphaSessionImpl) session).removeRules(r);
				rules.removeIf(x -> RuleAddClingoFuzz.sameRule(new at.ac.tuwien.kr.alpha.api.impl.AlphaImpl(), x, r));
			} else if (l.startsWith("DEL ")) {
				String f = l.substring(4).trim();
				session.removeFacts(f);
				facts.remove(f);
			} else if (l.equals("SOLVELAZY")) {
				session.solve();
			} else if (l.startsWith("SOLVE")) {
				if (i < last) {
					if (l.equals("SOLVEALL")) {
						session.solve().limit(3001).count();
					} else {
						session.solve().findFirst();
					}
				} else {
					Set<String> live = session.solve().limit(3001).map(RuleAddClingoFuzz::canon).collect(Collectors.toCollection(TreeSet::new));
					Set<String> expected = RuleAddClingoFuzz.clingo(String.join("\n", rules) + "\n" + String.join(" ", facts) + "\n");
					boolean same = live.equals(expected);
					System.out.println((same ? "AGREES" : "DIVERGES") + " session=" + live.size() + " clingo=" + expected.size() + (same ? "" : RuleAddClingoFuzz.diff(expected, live)));
					System.exit(same ? 0 : 1);
				}
			}
		}
	}
}
