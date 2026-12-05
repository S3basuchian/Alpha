package at.ac.tuwien.kr.alpha.app.examples;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

import at.ac.tuwien.kr.alpha.api.Alpha;
import at.ac.tuwien.kr.alpha.api.AlphaSession;
import at.ac.tuwien.kr.alpha.api.AnswerSet;
import at.ac.tuwien.kr.alpha.api.impl.AlphaImpl;
import at.ac.tuwien.kr.alpha.api.programs.Predicate;
import at.ac.tuwien.kr.alpha.api.programs.atoms.Atom;

/**
 * Hamiltonian-cycle enumeration by rejection (copperbench benchmark "hamilton"): on a FIXED graph, every shot
 * finds one Hamiltonian cycle and then adds a ground constraint forbidding exactly that cycle, until no cycle
 * is left (the last shot is UNSAT) or {@code maxShots} is reached.
 *
 * <p>Only constraints are added between shots, never facts or rules with heads, so no learned nogood is ever
 * invalidated, and the previous answer set is forbidden, so every shot has to search. The encoding is
 * non-tight (reachability), so the learned nogoods are derived through foundedness (justification) nogoods:
 * this is the benchmark where the {@code closedworld} retention level matters.
 *
 * <p>The forbidden cycle depends on the configuration's own answer sets, so configurations enumerate in different
 * orders; run to exhaustion they all solve the same task (find every cycle, then prove there is none left),
 * which is what makes their total times comparable.
 *
 * <p>Usage: {@code HamiltonEnumBenchmark <encoding.lp> <instance.lp> <live|batch> <capSeconds> <maxShots>}.
 * live = one session, constraints added in place; batch = a fresh session per shot with every constraint so far.
 * Only the solve calls (and, for batch, building the session) are timed. Output:
 * per-shot lines, {@code total <live|batch>: <s>s}, {@code RESULT_ANSWERS=<cycles found>} and
 * {@code RESULT_FINISHED=1} when the run ended with the UNSAT shot.
 */
public final class HamiltonEnumBenchmark {
	public static void main(String[] args) throws Exception {
		if (args.length != 5) {
			System.err.println("Usage: HamiltonEnumBenchmark <encoding.lp> <instance.lp> <live|batch> <capSeconds> <maxShots>");
			System.exit(2);
		}
		String base = Files.readString(Paths.get(args[0])) + "\n" + Files.readString(Paths.get(args[1]));
		String mode = args[2];
		int cap = Integer.parseInt(args[3]);
		int maxShots = Integer.parseInt(args[4]);
		final double[] total = {0};
		final int[] answers = {0};
		Thread dog = new Thread(() -> {
			try {
				Thread.sleep(cap * 1000L);
			} catch (InterruptedException e) {
				return;
			}
			System.out.printf("TIMEOUT after %ds (answers=%d, solve time %.3fs)%n", cap, answers[0], total[0]);
			System.out.flush();
			Runtime.getRuntime().halt(3);
		});
		dog.setDaemon(true);
		dog.start();

		Alpha alpha = new AlphaImpl();
		alpha.solve(alpha.readProgramString("p(1). q(X) :- p(X).")).count();  // JIT warm-up of the API path
		AlphaSession session = alpha.newSession();
		session.add(base);
		StringBuilder forbids = new StringBuilder();
		boolean finished = false;
		for (int shot = 1; shot <= maxShots; shot++) {
			long t0 = System.nanoTime();
			if ("batch".equals(mode)) {
				session = alpha.newSession();
				session.add(base);
				if (forbids.length() > 0) {
					session.add(forbids.toString());
				}
			}
			Iterator<AnswerSet> it = session.solve().iterator();
			boolean sat = it.hasNext();
			AnswerSet as = sat ? it.next() : null;
			double s = (System.nanoTime() - t0) / 1e9;
			total[0] += s;
			System.out.printf("  %s shot %4d  %8.3fs  %s%n", mode, shot, s, sat ? "SAT" : "UNSAT");
			if (!sat) {
				finished = true;
				break;
			}
			answers[0]++;
			List<String> lits = new ArrayList<>();
			for (Predicate p : as.getPredicates()) {
				if ("in".equals(p.getName())) {
					for (Atom a : as.getPredicateInstances(p)) {
						lits.add(a.toString());
					}
				}
			}
			Collections.sort(lits);
			String forbid = ":- " + String.join(", ", lits) + ".\n";
			forbids.append(forbid);
			if (!"batch".equals(mode)) {
				session.add(forbid);
			}
		}
		System.out.printf("total %s: %.3fs%n", mode, total[0]);
		System.out.println("RESULT_ANSWERS=" + answers[0]);
		System.out.println("RESULT_FINISHED=" + (finished ? 1 : 0));
		System.exit(0);
	}
}
