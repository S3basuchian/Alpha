import java.io.BufferedReader;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import at.ac.tuwien.kr.alpha.api.Alpha;
import at.ac.tuwien.kr.alpha.api.AlphaSession;
import at.ac.tuwien.kr.alpha.api.AnswerSet;
import at.ac.tuwien.kr.alpha.api.config.SystemConfig;
import at.ac.tuwien.kr.alpha.api.impl.AlphaImpl;
import at.ac.tuwien.kr.alpha.api.impl.AlphaSessionImpl;
import at.ac.tuwien.kr.alpha.api.programs.Predicate;
import at.ac.tuwien.kr.alpha.api.programs.atoms.Atom;

/**
 * Proof of concept: the Gardener with a player-relative frame. Every shot the frame is re-centred on the gardener
 * (always at (0,0) at relative time 0) and the clock is re-zeroed (plan steps 1..h). The current observation enters
 * as shot-indexed facts (frogObs, freeObs, wallObs) that the next shot supersedes through default negation, so the
 * planning atoms (move/2, playerAt/3, danger/4) carry no shot index and are shared by all shots.
 *
 * args: mode(live|rebuilt) W h frogs shots seed spec [traj]   (-Drel.record=true writes traj instead of reading it)
 */
public final class RelGardener {

	static final int[][] DIRS = {{0, 1}, {0, -1}, {1, 0}, {-1, 0}};

	static String rules(int h) {
		return "dir(1..4).\n"
				+ "playerAt(0,0,0).\n"
				+ "step(1.." + h + ").\n"
				+ "sup(S) :- shot(S2), S=S2-1.\n"
				+ "frogNow(F,X,Y) :- frogObs(S,F,X,Y), not sup(S).\n"
				+ "freeNow(X,Y) :- freeObs(S,X,Y), not sup(S).\n"
				+ "wallNow(X,Y) :- wallObs(S,X,Y), not sup(S).\n"
				+ "{ move(T,D) : dir(D) } :- step(T).\n"
				+ "hasmove(T) :- move(T,D).\n"
				+ ":- step(T), not hasmove(T).\n"
				+ ":- move(T,D1), move(T,D2), D1<D2.\n"
				+ "playerAt(C,R2,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,1), R2=R+1, freeNow(C,R2).\n"
				+ "playerAt(C,R2,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,2), R2=R-1, freeNow(C,R2).\n"
				+ "playerAt(C2,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,3), C2=C+1, freeNow(C2,R).\n"
				+ "playerAt(C2,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,4), C2=C-1, freeNow(C2,R).\n"
				+ "playerAt(C,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,1), R2=R+1, wallNow(C,R2).\n"
				+ "playerAt(C,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,2), R2=R-1, wallNow(C,R2).\n"
				+ "playerAt(C,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,3), C2=C+1, wallNow(C2,R).\n"
				+ "playerAt(C,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), move(T,4), C2=C-1, wallNow(C2,R).\n"
				+ "haspos(T) :- playerAt(C,R,T).\n"
				+ ":- step(T), not haspos(T).\n"
				+ "danger(F,C,R,0) :- frogNow(F,C,R).\n"
				+ "danger(F,C,R,T) :- danger(F,C,R,T1), T1=T-1, step(T), playerAt(C,R,T).\n"
				+ "danger(F,C,R2,T) :- danger(F,C,R,T1), T1=T-1, step(T), playerAt(PC,PR,T), R<PR, R2=R+1.\n"
				+ "danger(F,C,R2,T) :- danger(F,C,R,T1), T1=T-1, step(T), playerAt(PC,PR,T), R>PR, R2=R-1.\n"
				+ "danger(F,C2,R,T) :- danger(F,C,R,T1), T1=T-1, step(T), playerAt(PC,PR,T), C<PC, C2=C+1.\n"
				+ "danger(F,C2,R,T) :- danger(F,C,R,T1), T1=T-1, step(T), playerAt(PC,PR,T), C>PC, C2=C-1.\n"
				+ ":- playerAt(C,R,T), danger(F,C,R,T).\n";
	}

	static long key(int c, int r) {
		return ((long) c << 32) | (r & 0xffffffffL);
	}

	static boolean isWall(Set<Long> walls, int w, int c, int r) {
		return c < 1 || c > w || r < 1 || r > w || walls.contains(key(c, r));
	}

	static String observation(int shot, int[] gard, List<int[]> frogs, Set<Long> walls, int w, int h) {
		StringBuilder sb = new StringBuilder();
		sb.append("shot(").append(shot).append(").\n");
		for (int i = 0; i < frogs.size(); i++) {
			sb.append(String.format("frogObs(%d,%d,%d,%d).%n", shot, i + 1, frogs.get(i)[0] - gard[0], frogs.get(i)[1] - gard[1]));
		}
		for (int x = -h; x <= h; x++) {
			for (int y = -h; y <= h; y++) {
				if (Math.abs(x) + Math.abs(y) > h || x == 0 && y == 0) {
					continue;
				}
				sb.append(isWall(walls, w, gard[0] + x, gard[1] + y) ? "wallObs(" : "freeObs(").append(shot).append(',').append(x).append(',').append(y).append(").\n");
			}
		}
		return sb.toString();
	}

	static Alpha alpha() {
		SystemConfig cfg = new SystemConfig();
		cfg.setBranchingHeuristicName(System.getProperty("rel.heuristic", "NAIVE"));
		return new AlphaImpl(cfg);
	}

	static void verify(Map<Integer, Integer> plan, int[] gard, List<int[]> frogs, Set<Long> walls, int h, int w) {
		int[] pos = gard.clone();
		List<Set<Long>> cones = new ArrayList<>();
		for (int[] f : frogs) {
			Set<Long> cone = new HashSet<>();
			cone.add(key(f[0], f[1]));
			cones.add(cone);
		}
		for (int k = 1; k <= h; k++) {
			Integer d = plan.get(k);
			if (d == null) {
				throw new IllegalStateException("plan missing move for step " + k);
			}
			int[] tgt = {pos[0] + DIRS[d - 1][0], pos[1] + DIRS[d - 1][1]};
			if (!isWall(walls, w, tgt[0], tgt[1])) {
				pos = tgt;
			}
			for (int i = 0; i < cones.size(); i++) {
				Set<Long> next = new HashSet<>();
				for (long cell : cones.get(i)) {
					int c = (int) (cell >> 32);
					int r = (int) cell;
					int added = 0;
					if (r < pos[1]) {
						next.add(key(c, r + 1));
						added++;
					}
					if (r > pos[1]) {
						next.add(key(c, r - 1));
						added++;
					}
					if (c < pos[0]) {
						next.add(key(c + 1, r));
						added++;
					}
					if (c > pos[0]) {
						next.add(key(c - 1, r));
						added++;
					}
					if (added == 0) {
						next.add(cell);
					}
				}
				cones.set(i, next);
				if (next.contains(key(pos[0], pos[1]))) {
					throw new IllegalStateException("UNSOUND plan: frog " + (i + 1) + " could reach the gardener at step " + k);
				}
			}
		}
	}

	public static void main(String[] args) throws Exception {
		String mode = args[0];
		int w = Integer.parseInt(args[1]);
		int h = Integer.parseInt(args[2]);
		int numFrogs = Integer.parseInt(args[3]);
		int shots = Integer.parseInt(args[4]);
		long seed = Long.parseLong(args[5]);
		boolean record = Boolean.getBoolean("rel.record");
		long cap = Long.getLong("rel.shotCapSec", 600);

		int[] gard = null;
		List<int[]> frogs = new ArrayList<>();
		Set<Long> walls = new HashSet<>();
		try (BufferedReader in = new BufferedReader(new FileReader(args[6]))) {
			String line;
			while ((line = in.readLine()) != null) {
				if (line.isEmpty() || line.startsWith("#")) {
					continue;
				}
				String[] p = line.trim().split("\\s+");
				if (p[0].equals("gard")) {
					gard = new int[] {Integer.parseInt(p[1]), Integer.parseInt(p[2])};
				} else if (p[0].equals("frog")) {
					frogs.add(new int[] {Integer.parseInt(p[2]), Integer.parseInt(p[3])});
				} else if (p[0].equals("wall")) {
					walls.add(key(Integer.parseInt(p[1]), Integer.parseInt(p[2])));
				}
			}
		}
		List<int[]> traj = null;
		if (args.length > 7 && !record) {
			traj = new ArrayList<>();
			try (BufferedReader in = new BufferedReader(new FileReader(args[7]))) {
				String line;
				while ((line = in.readLine()) != null) {
					if (line.trim().isEmpty()) {
						continue;
					}
					String[] p = line.trim().split("\\s+");
					int[] rec = new int[1 + 2 * numFrogs];
					for (int i = 0; i < rec.length; i++) {
						rec[i] = Integer.parseInt(p[i]);
					}
					traj.add(rec);
				}
			}
			shots = Math.min(shots, traj.size());
		}
		System.out.printf("relgardener mode=%s W=%d h=%d frogs=%d shots=%d seed=%d replay=%b nsonly=%s%n", mode, w, h, numFrogs, shots, seed,
				traj != null, System.getProperty("alpha.session.dropLearnedEveryShot", "false"));

		ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
			Thread th = new Thread(r);
			th.setDaemon(true);
			return th;
		});
		Random rng = new Random(seed);
		boolean live = mode.equals("live");
		AlphaSession session = null;
		if (live) {
			session = alpha().newSession();
			session.add(rules(h));
		}
		StringBuilder rec = new StringBuilder();
		double total = 0;
		int done = 0;
		for (int shot = 0; shot < shots; shot++) {
			String obs = observation(shot, gard, frogs, walls, w, h);
			if (live) {
				session.add(obs);
			} else {
				session = alpha().newSession();
				session.add(rules(h));
				session.add(obs);
			}
			final AlphaSession s = session;
			long t0 = System.nanoTime();
			Future<Optional<AnswerSet>> fut = exec.submit(() -> s.solve().findFirst());
			Optional<AnswerSet> model;
			try {
				model = fut.get(cap, TimeUnit.SECONDS);
			} catch (TimeoutException te) {
				System.out.printf("shot %3d: TIMEOUT after %ds%n", shot, cap);
				break;
			}
			double sec = (System.nanoTime() - t0) / 1e9;
			total += sec;
			int learned = live ? ((AlphaSessionImpl) session).diagnoseLearnedNoGoods().size() : -1;
			if (!model.isPresent()) {
				System.out.printf("shot %3d: UNSAT after %.3fs%n", shot, sec);
				break;
			}
			Map<Integer, Integer> plan = new HashMap<>();
			for (Predicate p : model.get().getPredicates()) {
				if (p.getName().equals("move") && p.getArity() == 2) {
					for (Atom a : model.get().getPredicateInstances(p)) {
						plan.put(Integer.parseInt(a.getTerms().get(0).toString()), Integer.parseInt(a.getTerms().get(1).toString()));
					}
				}
			}
			verify(plan, gard, frogs, walls, h, w);
			done++;
			int d = traj != null ? traj.get(shot)[0] : plan.get(1);
			int[] tgt = {gard[0] + DIRS[d - 1][0], gard[1] + DIRS[d - 1][1]};
			if (!isWall(walls, w, tgt[0], tgt[1])) {
				gard = tgt;
			}
			rec.append(d);
			StringBuilder fs = new StringBuilder();
			for (int i = 0; i < numFrogs; i++) {
				int[] f = frogs.get(i);
				int[] nxt;
				if (traj != null) {
					nxt = new int[] {traj.get(shot)[1 + 2 * i], traj.get(shot)[2 + 2 * i]};
				} else {
					List<int[]> legal = new ArrayList<>();
					if (f[1] < gard[1]) {
						legal.add(new int[] {f[0], f[1] + 1});
					}
					if (f[1] > gard[1]) {
						legal.add(new int[] {f[0], f[1] - 1});
					}
					if (f[0] < gard[0]) {
						legal.add(new int[] {f[0] + 1, f[1]});
					}
					if (f[0] > gard[0]) {
						legal.add(new int[] {f[0] - 1, f[1]});
					}
					if (legal.isEmpty()) {
						legal.add(f.clone());
					}
					nxt = legal.get(rng.nextInt(legal.size()));
				}
				frogs.set(i, nxt);
				rec.append(' ').append(nxt[0]).append(' ').append(nxt[1]);
				fs.append('(').append(nxt[0] - gard[0]).append(',').append(nxt[1] - gard[1]).append(')');
			}
			rec.append('\n');
			System.out.printf("shot %3d: solve=%.3fs learnedHeld=%d gard=(%d,%d) frogsRel=%s%n", shot, sec, learned, gard[0], gard[1], fs);
		}
		if (record && args.length > 7) {
			try (FileWriter fw = new FileWriter(args[7])) {
				fw.write(rec.toString());
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		}
		System.out.printf("RESULT mode=%s survived=%d/%d totalSolve=%.3f%n", mode, done, shots, total);
		System.exit(0);
	}
}
