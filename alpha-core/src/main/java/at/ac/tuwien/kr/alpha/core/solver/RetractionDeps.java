package at.ac.tuwien.kr.alpha.core.solver;

import java.util.BitSet;

/**
 * Retention of nogoods across shot boundaries, with dependency sets and conditions.
 *
 * <p>A dependency set is a set of condition bits. A fact bit stands for "this fact is present" (broken by retracting
 * it); a predicate bit for "no fact of this predicate is added" (broken by adding one); a retract bit for "no fact of
 * this predicate is retracted". A learned nogood's set contains every condition its derivation relied on: the units
 * behind each decision-level-0 literal that conflict analysis removed, and the sets of the nogoods it resolved
 * through. At a shot boundary only the nogoods whose set contains a broken condition are dropped. Sets are never
 * mutated after creation and may be shared.
 *
 * <p>Retention ladder ({@code -Dalpha.session.retention}, default {@code closedworld}):
 * <ul>
 * <li>{@code none}: every learned nogood is dropped at every shot boundary (only structural nogoods carry over);</li>
 * <li>{@code dropall}: all learned nogoods are dropped at a retraction; nogoods derived through completion or
 * foundedness nogoods are purged at every shot;</li>
 * <li>{@code selective}: at a retraction only the learned nogoods depending on a retracted fact are dropped;</li>
 * <li>{@code completion}: selective, and completion nogoods (and what was learned through them) are kept until a fact
 * of their head predicate is added;</li>
 * <li>{@code closedworld}: completion, and foundedness nogoods are kept until a fact or rule over a predicate the
 * justified atom's support can depend on is added, or such a fact is retracted (see AlphaSessionImpl#foundednessCone).</li>
 * </ul>
 *
 * <p>Test only ({@code -Dalpha.test.unsound=<control>}, see {@link #UNSOUND_CONTROLS}): each control switches off one
 * safety condition and is deliberately UNSOUND; the differential fuzzers must detect it.
 */
public final class RetractionDeps {
	public static final String MODE = System.getProperty("alpha.session.retention", "closedworld");
	static {
		if (!java.util.Arrays.asList("none", "dropall", "selective", "completion", "closedworld").contains(MODE)) {
			throw new IllegalArgumentException("alpha.session.retention must be none|dropall|selective|completion|closedworld, got " + MODE);
		}
	}
	public static final boolean NONE = "none".equals(MODE);
	/** Modes completion and closedworld: completion nogoods are kept under their condition. */
	public static final boolean CLOSED_WORLD = "completion".equals(MODE) || "closedworld".equals(MODE);
	/** Mode closedworld: foundedness nogoods are kept under their condition. */
	public static final boolean CLOSED_WORLD_FOUNDEDNESS = "closedworld".equals(MODE);
	public static final boolean SELECTIVE = "selective".equals(MODE) || CLOSED_WORLD;
	public static final boolean TRACK = SELECTIVE;

	/** Every value of {@code -Dalpha.test.unsound}; what each one switches off is documented where it is checked. */
	private static final java.util.List<String> UNSOUND_CONTROLS = java.util.Arrays.asList(
			// retention
			"keepall", "ignoreAdds", "foundednessNoCondition", "positiveCone", "shallowCone",
			// dependency sets of learned nogoods
			"noMinimization", "noLevelZero", "noStaticBinaryDeps", "shrinkLearnedDeps",
			// level-0 trail reuse
			"ignoreBroken", "ignoreTaint", "noRestart",
			// fact retraction
			"drainRecent", "keepPendingUnit",
			// rule addition
			"frozenJustification", "headRulesNoBreak",
			// rule retraction
			"noRuleBits", "noRemovedDeps", "noOwnership", "noJustRemove", "keepLearned", "keepNoGoods");
	private static final String UNSOUND = System.getProperty("alpha.test.unsound", "");
	static {
		// A mistyped control would look like one the fuzzers fail to detect.
		if (!UNSOUND.isEmpty() && !UNSOUND_CONTROLS.contains(UNSOUND)) {
			throw new IllegalArgumentException("alpha.test.unsound must be one of " + UNSOUND_CONTROLS + ", got " + UNSOUND);
		}
	}

	/** Whether the given UNSOUND test control is switched on. */
	public static boolean unsound(String control) {
		return control.equals(UNSOUND);
	}

	/** UNSOUND test control: nothing is dropped at a retraction (needs a tracking mode). */
	public static final boolean UNSOUND_KEEP_ALL = unsound("keepall");
	/** UNSOUND test control: added facts never break a condition. */
	public static final boolean UNSOUND_IGNORE_ADDS = unsound("ignoreAdds");

	private static final java.util.Map<Object, Integer> PREDICATE_INDEX = new java.util.HashMap<>();

	/** Dense index per fact atom id (0 = not yet indexed, else index + 1), so dependency sets stay small. */
	private static int[] factIndex = new int[1024];
	private static int factCount;

	/**
	 * Condition "the fact with this atom id is present" (broken by retracting it). Fact atoms get dense indices in
	 * order of first use: indexing by the raw atom id made every set as long as the largest atom id it contains,
	 * and the unions over millions of level-0 assignments then dominated time and garbage collection.
	 */
	public static synchronized int factBit(int atom) {
		if (atom >= factIndex.length) {
			factIndex = java.util.Arrays.copyOf(factIndex, Math.max(atom + 1, factIndex.length * 2));
		}
		int index = factIndex[atom];
		if (index == 0) {
			index = ++factCount;
			factIndex[atom] = index;
		}
		return (index - 1) * 2;
	}

	/** Whether the condition "the fact with this atom id is present" is among the broken ones (allocates no index). */
	static synchronized boolean isFactBroken(int atom, BitSet broken) {
		return atom < factIndex.length && factIndex[atom] != 0 && broken.get((factIndex[atom] - 1) * 2);
	}

	private static final java.util.Map<Integer, Integer> RULE_INDEX = new java.util.HashMap<>();

	/**
	 * Condition "the (compiled) rule with this id is in the program" (broken by retracting it). Every structural nogood
	 * of the rule's ground instances carries it, so whatever is learned through them does too. Shares the dense index
	 * space of {@link #factBit}; rule ids are never reused (a re-added rule gets a fresh one), so a bit is broken at
	 * most once.
	 */
	public static synchronized int ruleBit(int ruleId) {
		Integer index = RULE_INDEX.get(ruleId);
		if (index == null) {
			index = ++factCount;
			RULE_INDEX.put(ruleId, index);
		}
		return (index - 1) * 2;
	}

	/** Condition "no fact of this predicate is retracted" (broken by retracting one). */
	public static int predicateRetractBit(Object predicate) {
		return predicateBit(java.util.Arrays.asList("retract", predicate));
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
		if (contains(a, b)) {
			return a;
		}
		if (contains(b, a)) {
			return b;
		}
		BitSet r = (BitSet) a.clone();
		r.or(b);
		return r;
	}

	private static boolean contains(BitSet a, BitSet b) {
		if (b.length() > a.length()) {
			return false;
		}
		for (int i = b.nextSetBit(0); i >= 0; i = b.nextSetBit(i + 1)) {
			if (!a.get(i)) {
				return false;
			}
		}
		return true;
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
