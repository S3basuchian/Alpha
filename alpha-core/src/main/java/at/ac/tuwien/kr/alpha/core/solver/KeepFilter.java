package at.ac.tuwien.kr.alpha.core.solver;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;

/**
 * TEMP experiment: per-nogood retention filter at shot boundaries, applied on top of the retention ladder.
 *
 * <p>{@code -Dalpha.debug.keepCensus=true} prints, per shot boundary, how many multi-ary learned nogoods of each kind
 * are in the store and how many of them were used (bumped in conflict analysis) during the shot that just ended,
 * split into those learned in that shot and those carried over from earlier shots.
 *
 * <p>{@code -Dalpha.test.keepFrac=p,c,f} keeps only the best fraction of each kind across the boundary
 * (p = plain learned, c = derived through completion nogoods, f = derived through foundedness nogoods);
 * {@code -Dalpha.test.keepRank=total|last|lbd|age|random} picks the score (default total uses since learned, ties by lower LBD).
 * Dropping learned nogoods is always sound.
 */
final class KeepFilter {
	static final boolean CENSUS = Boolean.getBoolean("alpha.debug.keepCensus");
	private static final String FRAC = System.getProperty("alpha.test.keepFrac", "");
	static final String RANK = System.getProperty("alpha.test.keepRank", "total");
	static final double[] FRACTIONS = parse(FRAC);
	static final boolean ON = CENSUS || FRACTIONS != null;
	static BitSet founded;
	private static int boundary;
	private static final java.util.Random RANDOM = new java.util.Random(1);
	static final String[] KINDS = {"plain", "compl", "found"};

	private KeepFilter() {
	}

	private static double[] parse(String s) {
		if (s.isEmpty()) {
			return null;
		}
		String[] p = s.split(",");
		return new double[] {Double.parseDouble(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2])};
	}

	static int kind(BitSet deps) {
		if (deps == null || deps.isEmpty()) {
			return 0;
		}
		if (founded != null && !founded.isEmpty()) {
			BitSet f = (BitSet) founded.clone();
			f.andNot(deps);
			if (f.isEmpty()) {
				return 2;
			}
		}
		for (int b = deps.nextSetBit(0); b >= 0; b = deps.nextSetBit(b + 1)) {
			if ((b & 1) == 1) {
				return 1;
			}
		}
		return 0;
	}

	/** Returns the learned nogoods to drop; prints the census; ages and resets the per-shot use counters of the rest. */
	static List<WatchedNoGood> apply(List<WatchedNoGood> learned) {
		boundary++;
		List<List<WatchedNoGood>> byKind = new ArrayList<>();
		for (int k = 0; k < 3; k++) {
			byKind.add(new ArrayList<>());
		}
		long[][] c = new long[3][6]; // new, newUsed, carried, carriedUsed, usesNew, usesCarried
		for (WatchedNoGood w : learned) {
			int k = kind(w.retractionDeps());
			byKind.get(k).add(w);
			boolean carried = w.dbgAge > 0;
			c[k][carried ? 2 : 0]++;
			if (w.dbgUses > 0) {
				c[k][carried ? 3 : 1]++;
			}
			c[k][carried ? 5 : 4] += w.dbgUses;
		}
		if (CENSUS) {
			StringBuilder sb = new StringBuilder("KEEPCENSUS b=" + boundary);
			for (int k = 0; k < 3; k++) {
				sb.append(String.format(" | %s new=%d used=%d uses=%d carried=%d used=%d uses=%d", KINDS[k], c[k][0], c[k][1], c[k][4],
						c[k][2], c[k][3], c[k][5]));
			}
			System.err.println(sb);
		}
		List<WatchedNoGood> drop = new ArrayList<>();
		if (FRACTIONS != null) {
			for (int k = 0; k < 3; k++) {
				List<WatchedNoGood> l = byKind.get(k);
				int keep = (int) Math.round(FRACTIONS[k] * l.size());
				if (keep >= l.size()) {
					continue;
				}
				sort(l);
				drop.addAll(l.subList(keep, l.size()));
			}
		}
		java.util.Set<WatchedNoGood> dropSet = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		dropSet.addAll(drop);
		for (WatchedNoGood w : learned) {
			if (!dropSet.contains(w)) {
				w.dbgAge++;
				w.dbgUses = 0;
			}
		}
		return drop;
	}

	private static void sort(List<WatchedNoGood> l) {
		switch (RANK) {
			case "random":
				java.util.Collections.shuffle(l, RANDOM);
				return;
			case "lbd":
				l.sort(Comparator.comparingInt((WatchedNoGood w) -> w.dbgLbd).thenComparing(w -> -w.dbgUses));
				return;
			case "age":
				l.sort(Comparator.comparingInt((WatchedNoGood w) -> w.dbgAge));
				return;
			case "last":
				l.sort(Comparator.comparingInt((WatchedNoGood w) -> -w.dbgUses).thenComparingInt(w -> w.dbgLbd));
				return;
			default: // total uses since learned, ties by lower LBD
				l.sort(Comparator.comparingInt((WatchedNoGood w) -> -w.dbgTotal).thenComparingInt(w -> w.dbgLbd));
		}
	}
}
