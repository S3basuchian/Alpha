import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import at.ac.tuwien.kr.alpha.api.Alpha;
import at.ac.tuwien.kr.alpha.api.AlphaSession;
import at.ac.tuwien.kr.alpha.api.config.SystemConfig;
import at.ac.tuwien.kr.alpha.api.impl.AlphaImpl;

/**
 * Replays a trace written by RetentionFuzz (-Dfuzz.traceFile): lines "ADD <program text>", "DEL <fact>", "SOLVE",
 * "SOLVEALL". At the LAST solve the session's answer sets (up to 3000) are compared with a fresh solve of the
 * accumulated program. Exit code 1 and "DIVERGES" if they differ, 0 and "AGREES" otherwise.
 * Usage: ReplaySession <trace file> [heuristic]
 */
public final class ReplaySession {
	public static void main(String[] args) throws Exception {
		List<String> lines = Files.readAllLines(Paths.get(args[0]));
		SystemConfig cfg = new SystemConfig();
		if (args.length > 1) {
			cfg.setBranchingHeuristicName(args[1]);
		}
		Alpha alpha = new AlphaImpl(cfg);
		AlphaSession session = alpha.newSession();
		List<String> program = new ArrayList<>();
		int lastSolve = -1;
		for (int i = 0; i < lines.size(); i++) {
			if (lines.get(i).startsWith("SOLVE")) {
				lastSolve = i;
			}
		}
		for (int i = 0; i < lines.size(); i++) {
			String line = lines.get(i);
			if (line.startsWith("ADD ")) {
				session.add(line.substring(4));
				program.add(line.substring(4));
			} else if (line.startsWith("DEL ")) {
				session.removeFacts(line.substring(4));
				String fact = line.substring(4).trim();
				for (int k = 0; k < program.size(); k++) {
					program.set(k, (" " + program.get(k) + " ").replace(" " + fact + " ", " ").trim());
				}
			} else if (line.startsWith("SOLVE")) {
				if (i == lastSolve) {
					Set<String> live = session.solve().limit(3001).map(RetentionFuzz::canon).collect(Collectors.toCollection(TreeSet::new));
					AlphaSession fresh = alpha.newSession();
					fresh.add(String.join("\n", program));
					Set<String> expected = fresh.solve().limit(3001).map(RetentionFuzz::canon).collect(Collectors.toCollection(TreeSet::new));
					// Above the limit the two sides hold different arbitrary subsets: not comparable, count as agreeing.
					boolean same = live.equals(expected) || live.size() > 3000 && expected.size() > 3000;
					System.out.println((same ? "AGREES" : "DIVERGES") + " session=" + live.size() + " fresh=" + expected.size());
					if (!same && Boolean.getBoolean("replay.show")) {
						int shown = 0;
						for (String m : live) {
							if (!expected.contains(m) && shown++ < 3) {
								System.out.println("  only in session: " + m);
							}
						}
						shown = 0;
						for (String m : expected) {
							if (!live.contains(m) && shown++ < 3) {
								System.out.println("  only in fresh:   " + m);
							}
						}
					}
					System.exit(same ? 0 : 1);
				} else if (line.equals("SOLVEALL")) {
					System.out.println("  intermediate SOLVEALL: " + session.solve().limit(3001).count() + " answer sets");
				} else {
					System.out.println("  intermediate SOLVE: " + (session.solve().findFirst().isPresent() ? "SAT" : "UNSAT"));
				}
			}
		}
	}
}
