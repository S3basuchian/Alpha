import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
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

/**
 * Proof of concept: the deterministic Gardener of Adam and Eiter (AAAI 2025) as a session benchmark.
 * Walls (25%), a target cell, and plants (static hazards the agent must never step on). The agent only knows the
 * plants within a window of radius r around the cells it has visited; each shot it plans a full route to the target
 * within a deadline, executes one step, and the newly visible plants are added as facts. All additions are
 * monotone and the encoding is negation-free apart from the two direction bits.
 *
 * args: mode(live|rebuilt) W plantPct radius slack seed [maxShots]
 */
public final class PlantGardener {

	static String rules() {
		String[][] dirs = {
				{"ma(T), mb(T)", "C2=C, R2=R+1"},
				{"ma(T), nb(T)", "C2=C, R2=R-1"},
				{"na(T), mb(T)", "C2=C+1, R2=R"},
				{"na(T), nb(T)", "C2=C-1, R2=R"}};
		StringBuilder sb = new StringBuilder();
		sb.append("ma(T) :- step(T), not na(T).\nna(T) :- step(T), not ma(T).\n");
		sb.append("mb(T) :- step(T), not nb(T).\nnb(T) :- step(T), not mb(T).\n");
		for (String[] d : dirs) {
			sb.append("playerAt(C2,R2,T) :- playerAt(C,R,T1), T1=T-1, step(T), nontarget(C,R), ").append(d[0]).append(", ").append(d[1]).append(", free(C2,R2).\n");
			sb.append("playerAt(C,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), nontarget(C,R), ").append(d[0]).append(", ").append(d[1]).append(", wall(C2,R2).\n");
		}
		sb.append("playerAt(C,R,T) :- playerAt(C,R,T1), T1=T-1, step(T), target(C,R).\n");
		sb.append(":- playerAt(C,R,T), plant(C,R).\n");
		sb.append(":- playerAt(C,R,T), final(T), nontarget(C,R).\n");
		return sb.toString();
	}

	static final int[][] DELTA = {{0, 1}, {0, -1}, {1, 0}, {-1, 0}};
	static final String[] PIN = {":- na(%d). :- nb(%d).", ":- na(%d). :- mb(%d).", ":- ma(%d). :- nb(%d).", ":- ma(%d). :- mb(%d)."};

	/** BFS over free, plant-free cells; returns the direction sequence of a shortest path or null. */
	static int[] shortest(boolean[][] blocked, int w, int sc, int sr, int tc, int tr) {
		int[][] from = new int[w + 2][w + 2];
		for (int[] row : from) {
			Arrays.fill(row, -1);
		}
		ArrayDeque<int[]> q = new ArrayDeque<>();
		q.add(new int[] {sc, sr});
		from[sc][sr] = 4;
		while (!q.isEmpty()) {
			int[] c = q.poll();
			if (c[0] == tc && c[1] == tr) {
				break;
			}
			for (int d = 0; d < 4; d++) {
				int nc = c[0] + DELTA[d][0];
				int nr = c[1] + DELTA[d][1];
				if (!blocked[nc][nr] && from[nc][nr] < 0) {
					from[nc][nr] = d;
					q.add(new int[] {nc, nr});
				}
			}
		}
		if (from[tc][tr] < 0) {
			return null;
		}
		List<Integer> rev = new ArrayList<>();
		int c = tc;
		int r = tr;
		while (c != sc || r != sr) {
			int d = from[c][r];
			rev.add(d);
			c -= DELTA[d][0];
			r -= DELTA[d][1];
		}
		int[] path = new int[rev.size()];
		for (int i = 0; i < path.length; i++) {
			path[i] = rev.get(path.length - 1 - i);
		}
		return path;
	}

	static Alpha alpha() {
		SystemConfig cfg = new SystemConfig();
		String heuristic = System.getProperty("plants.heuristic");
		if (heuristic != null) {
			cfg.setBranchingHeuristicName(heuristic);
		}
		return new AlphaImpl(cfg);
	}

	public static void main(String[] args) throws Exception {
		String mode = args[0];
		int w = Integer.parseInt(args[1]);
		int plantPct = Integer.parseInt(args[2]);
		int radius = Integer.parseInt(args[3]);
		int slack = Integer.parseInt(args[4]);
		long seed = Long.parseLong(args[5]);
		int maxShots = args.length > 6 ? Integer.parseInt(args[6]) : Integer.MAX_VALUE;
		long cap = Long.getLong("plants.shotCapSec", 300);

		Random rnd = new Random(seed);
		boolean[][] wall;
		boolean[][] plant;
		int sc;
		int sr;
		int tc;
		int tr;
		int[] path;
		while (true) {
			wall = new boolean[w + 2][w + 2];
			plant = new boolean[w + 2][w + 2];
			for (int c = 0; c <= w + 1; c++) {
				for (int r = 0; r <= w + 1; r++) {
					wall[c][r] = c == 0 || r == 0 || c == w + 1 || r == w + 1 || rnd.nextInt(100) < 25;
					plant[c][r] = !wall[c][r] && rnd.nextInt(100) < plantPct;
				}
			}
			sc = 1 + rnd.nextInt(Math.max(1, w / 5));
			sr = 1 + rnd.nextInt(Math.max(1, w / 5));
			tc = w - rnd.nextInt(Math.max(1, w / 5));
			tr = w - rnd.nextInt(Math.max(1, w / 5));
			wall[sc][sr] = false;
			wall[tc][tr] = false;
			plant[sc][sr] = false;
			plant[tc][tr] = false;
			boolean[][] blocked = new boolean[w + 2][w + 2];
			for (int c = 0; c <= w + 1; c++) {
				for (int r = 0; r <= w + 1; r++) {
					blocked[c][r] = wall[c][r] || plant[c][r];
				}
			}
			path = shortest(blocked, w, sc, sr, tc, tr);
			if (path != null) {
				break;
			}
		}
		int horizon = path.length + slack;

		StringBuilder base = new StringBuilder(rules());
		for (int c = 0; c <= w + 1; c++) {
			for (int r = 0; r <= w + 1; r++) {
				base.append(wall[c][r] ? "wall(" : "free(").append(c).append(',').append(r).append(").\n");
				if (!wall[c][r] && (c != tc || r != tr)) {
					base.append("nontarget(").append(c).append(',').append(r).append(").\n");
				}
			}
		}
		base.append(String.format("target(%d,%d). playerAt(%d,%d,0). step(1..%d). final(%d).%n", tc, tr, sc, sr, horizon, horizon));

		boolean[][] known = new boolean[w + 2][w + 2];
		StringBuilder history = new StringBuilder();
		int pc = sc;
		int pr = sr;
		int knownCount = reveal(plant, known, w, pc, pr, radius, history);
		System.out.printf("plants mode=%s W=%d plantPct=%d radius=%d slack=%d seed=%d shortest=%d horizon=%d nsonly=%s%n",
				mode, w, plantPct, radius, slack, seed, path.length, horizon, System.getProperty("alpha.session.dropLearnedEveryShot", "false"));

		ExecutorService exec = Executors.newSingleThreadExecutor();
		boolean live = mode.equals("live");
		AlphaSession session = null;
		if (live) {
			session = alpha().newSession();
			session.add(base.toString());
			session.add(history.toString());
		}
		double total = 0;
		int shots = Math.min(maxShots, path.length);
		int done = 0;
		for (int shot = 0; shot < shots; shot++) {
			if (!live) {
				session = alpha().newSession();
				session.add(base.toString());
				session.add(history.toString());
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
			System.out.printf("shot %3d: %s solve=%.3fs knownPlants=%d learnedHeld=%d%n", shot, model.isPresent() ? "SAT" : "UNSAT", sec, knownCount, learned);
			if (!model.isPresent()) {
				break;
			}
			done++;
			// Execute one step along the true shortest route; pin it; reveal the plants now in view.
			int d = path[shot];
			pc += DELTA[d][0];
			pr += DELTA[d][1];
			StringBuilder delta = new StringBuilder();
			delta.append(String.format(PIN[d], shot + 1, shot + 1)).append('\n');
			knownCount += reveal(plant, known, w, pc, pr, radius, delta);
			history.append(delta);
			if (live) {
				session.add(delta.toString());
			}
		}
		System.out.printf("RESULT mode=%s shots=%d/%d total=%.3f%n", mode, done, shots, total);
		System.exit(0);
	}

	static int reveal(boolean[][] plant, boolean[][] known, int w, int pc, int pr, int radius, StringBuilder out) {
		int n = 0;
		for (int c = Math.max(1, pc - radius); c <= Math.min(w, pc + radius); c++) {
			for (int r = Math.max(1, pr - radius); r <= Math.min(w, pr + radius); r++) {
				if (plant[c][r] && !known[c][r]) {
					known[c][r] = true;
					out.append("plant(").append(c).append(',').append(r).append(").\n");
					n++;
				}
			}
		}
		return n;
	}
}
