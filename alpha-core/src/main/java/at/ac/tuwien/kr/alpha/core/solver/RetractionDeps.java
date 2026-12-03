package at.ac.tuwien.kr.alpha.core.solver;

import java.util.BitSet;

/**
 * EXPERIMENT (selective retention of learned nogoods across fact retraction).
 *
 * <p>A dependency set is a set of atom ids, each the atom of a unit nogood (a fact). A learned nogood's set
 * contains every unit its derivation relied on: the units behind each decision-level-0 literal that conflict
 * analysis removed, and the sets of the learned nogoods it resolved through. When facts are retracted, only the
 * learned nogoods whose set contains a retracted atom have to be dropped. Sets are never mutated after creation
 * and may be shared.
 *
 * <p>Mode ({@code -Dalpha.session.retention}): {@code dropall} (default, no tracking), {@code count} (track and
 * report how many learned nogoods would survive, still drop all), {@code selective} (drop only the dependent ones).
 */
public final class RetractionDeps {
	public static final String MODE = System.getProperty("alpha.session.retention", "dropall");
	public static final boolean TRACK = !"dropall".equals(MODE);
	/** Mode {@code closedworld}: selective, and completion nogoods are kept until a fact of their head predicate is added. */
	public static final boolean CLOSED_WORLD = "closedworld".equals(MODE);
	public static final boolean SELECTIVE = "selective".equals(MODE) || CLOSED_WORLD;

	private static final java.util.Map<Object, Integer> PREDICATE_INDEX = new java.util.HashMap<>();

	/** Condition "the fact with this atom id is present" (broken by retracting it). */
	public static int factBit(int atom) {
		return atom * 2;
	}

	/** Condition "no fact of this predicate is added" (broken by adding one). */
	public static synchronized int predicateBit(Object predicate) {
		Integer index = PREDICATE_INDEX.get(predicate);
		if (index == null) {
			index = PREDICATE_INDEX.size();
			PREDICATE_INDEX.put(predicate, index);
		}
		return index * 2 + 1;
	}
	/** Also re-assert kept learned unit nogoods after a shot boundary ({@code -Dalpha.session.reassertLearnedUnits=true}). */
	public static final boolean REASSERT_LEARNED_UNITS = Boolean.getBoolean("alpha.session.reassertLearnedUnits");

	private RetractionDeps() {
	}

	/** Union of two (possibly null = empty) sets; never mutates its arguments. */
	public static BitSet union(BitSet a, BitSet b) {
		if (b == null || b.isEmpty()) {
			return a;
		}
		if (a == null || a.isEmpty()) {
			return b;
		}
		if (a == b) {
			return a;
		}
		BitSet r = (BitSet) a.clone();
		r.or(b);
		return r;
	}

	public static BitSet with(BitSet a, int bit) {
		if (a != null && a.get(bit)) {
			return a;
		}
		BitSet r = a == null ? new BitSet() : (BitSet) a.clone();
		r.set(bit);
		return r;
	}

	public static boolean intersects(BitSet a, BitSet b) {
		return a != null && b != null && a.intersects(b);
	}
}
