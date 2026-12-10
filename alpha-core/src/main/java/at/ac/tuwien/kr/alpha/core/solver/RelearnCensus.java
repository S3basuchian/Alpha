package at.ac.tuwien.kr.alpha.core.solver;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * DIAGNOSIS (-Dalpha.debug.relearnCensus=true): counts learned nogoods that are literally identical to a learned
 * nogood dropped at an earlier retraction. A high re-learn rate means retraction drops lemmas that were still valid.
 */
final class RelearnCensus {
	static final boolean ON = Boolean.getBoolean("alpha.debug.relearnCensus");
	private static final Set<String> DROPPED = new HashSet<>();
	static long dropped;
	static long learned;
	static long relearned;

	private RelearnCensus() {
	}

	private static String key(int size, java.util.function.IntUnaryOperator lit) {
		int[] l = new int[size];
		for (int i = 0; i < size; i++) {
			l[i] = lit.applyAsInt(i);
		}
		Arrays.sort(l);
		return Arrays.toString(l);
	}

	static void dropped(int size, java.util.function.IntUnaryOperator lit) {
		dropped++;
		DROPPED.add(key(size, lit));
	}

	static void learned(int size, java.util.function.IntUnaryOperator lit) {
		learned++;
		if (DROPPED.contains(key(size, lit))) {
			relearned++;
		}
	}

	static String summary() {
		return "RELEARN dropped=" + dropped + " distinctDropped=" + DROPPED.size() + " learned=" + learned + " relearned=" + relearned;
	}
}
