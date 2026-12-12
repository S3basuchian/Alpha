package at.ac.tuwien.kr.alpha.app.examples;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import at.ac.tuwien.kr.alpha.api.Alpha;
import at.ac.tuwien.kr.alpha.api.AlphaSession;
import at.ac.tuwien.kr.alpha.api.AnswerSet;
import at.ac.tuwien.kr.alpha.api.impl.AlphaImpl;

/**
 * Generic shot-file driver: base.lp (rules), then shot-K.del.lp / shot-K.add.lp (one fact or rule per line), K = 1, 2, ...
 * Rule lines (with ":-") are retracted with AlphaSessionImpl#removeRules; adding them needs -Dalpha.session.headRules=true.
 * Modes: live (one session, facts added and retracted in place) or batch (new session per shot).
 * One answer set per shot. Usage: ShotFileBenchmark <dir> <live|batch> [capSeconds] [showPredicate]
 */
public final class ShotFileBenchmark {
	public static void main(String[] args) throws Exception {
		Path dir = Paths.get(args[0]);
		String mode = args[1];
		int cap = args.length > 2 ? Integer.parseInt(args[2]) : 600;
		String show = args.length > 3 ? args[3] : null;
		Thread dog = new Thread(() -> {
			try {
				Thread.sleep(cap * 1000L);
			} catch (InterruptedException e) {
				return;
			}
			System.out.println("TIMEOUT after " + cap + "s");
			System.out.flush();
			Runtime.getRuntime().halt(3);
		});
		dog.setDaemon(true);
		dog.start();

		String base = Files.readString(dir.resolve("base.lp"));
		Alpha alpha = new AlphaImpl();
		alpha.solve(alpha.readProgramString("p(1). q(X) :- p(X).")).count();
		AlphaSession session = alpha.newSession();
		session.add(base);
		Set<String> facts = new LinkedHashSet<>();
		// Base lines deleted by a shot (and not re-added since): batch must leave them out of its rebuilt program.
		Set<String> baseLines = new LinkedHashSet<>(java.util.Arrays.asList(base.split("\n")));
		Set<String> deletedBase = new java.util.HashSet<>();
		double total = 0;
		StringBuilder status = new StringBuilder();
		for (int shot = 1; Files.exists(dir.resolve("shot-" + shot + ".add.lp")); shot++) {
			List<String> add = lines(dir.resolve("shot-" + shot + ".add.lp"));
			Path delPath = dir.resolve("shot-" + shot + ".del.lp");
			List<String> del = Files.exists(delPath) ? lines(delPath) : new ArrayList<>();
			facts.removeAll(del);
			facts.addAll(add);
			for (String d : del) {
				if (baseLines.contains(d)) {
					deletedBase.add(d);
				}
			}
			deletedBase.removeAll(add);
			long t0 = System.nanoTime();
			if ("batch".equals(mode)) {
				session = alpha.newSession();
				StringBuilder b = new StringBuilder();
				for (String l : baseLines) {
					if (!deletedBase.contains(l)) {
						b.append(l).append('\n');
					}
				}
				session.add(b.toString());
				session.add(String.join("\n", facts));
			} else {
				// Lines with ":-" are rules (retracted with removeRules), the others facts.
				List<String> delRules = new ArrayList<>();
				List<String> delFacts = new ArrayList<>();
				for (String d : del) {
					(d.contains(":-") ? delRules : delFacts).add(d);
				}
				if (!delRules.isEmpty()) {
					((at.ac.tuwien.kr.alpha.api.impl.AlphaSessionImpl) session).removeRules(String.join("\n", delRules));
				}
				if (!delFacts.isEmpty()) {
					session.removeFacts(String.join("\n", delFacts));
				}
				if (!add.isEmpty()) {
					session.add(String.join("\n", add));
				}
			}
			Iterator<AnswerSet> it = session.solve().iterator();
			boolean sat = it.hasNext();
			AnswerSet as = sat ? it.next() : null;
			double s = (System.nanoTime() - t0) / 1e9;
			total += s;
			status.append(sat ? 'S' : 'U');
			System.out.printf("shot %3d  %8.3fs  %s%n", shot, s, sat ? "SAT" : "UNSAT");
			if (sat && show != null) {
				for (at.ac.tuwien.kr.alpha.api.programs.Predicate p : as.getPredicates()) {
					if (p.getName().equals(show)) {
						System.out.println("  " + as.getPredicateInstances(p));
					}
				}
			}
		}
		System.out.printf("TOTAL %s %.3fs status=%s%n", mode, total, status);
		System.exit(0);
	}

	private static List<String> lines(Path p) throws Exception {
		List<String> out = new ArrayList<>();
		for (String l : Files.readAllLines(p)) {
			String t = l.trim();
			if (!t.isEmpty() && !t.startsWith("%")) {
				out.add(t);
			}
		}
		return out;
	}
}
