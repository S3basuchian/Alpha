package at.ac.tuwien.kr.alpha.core.solver;

import static at.ac.tuwien.kr.alpha.commons.util.Util.oops;

/**
 * Represents a shallow {@link Antecedent} that must be instantiated before use.
 *
 * Copyright (c) 2020, the Alpha Team.
 */
public interface ShallowAntecedent extends Antecedent {

	/**
	 * Instantiates the shallow antecedent.
	 * @param impliedLiteral the literal that is implied by this {@link ShallowAntecedent}.
	 * @return a (full) {@link Antecedent}.
	 */
	Antecedent instantiateAntecedent(int impliedLiteral);

	/**
	 * Whether {@link #instantiateAntecedent(int)} would yield an antecedent with {@link Antecedent#fromTransient()},
	 * without building it (no dependency-set lookups; called for every decision-level-0 assignment).
	 */
	default boolean impliesFromTransient(int impliedLiteral) {
		return instantiateAntecedent(impliedLiteral).fromTransient();
	}

	/** Whether the instantiated antecedent's own dependency set contains a broken condition (level-0 trail reuse). */
	default boolean dependsOnBroken(int impliedLiteral, java.util.BitSet broken) {
		return RetractionDeps.intersects(instantiateAntecedent(impliedLiteral).retractionDeps(), broken);
	}

	/** The single literal other than the implied one, i.e. the reason of the implication. */
	int getReasonLiteral();

	@Override
	default int[] getReasonLiterals() {
		throw oops("ShallowAntecedent must be instantiated first.");
	}

	@Override
	default void bumpActivity() {
		throw oops("ShallowAntecedent must be instantiated first.");
	}

	@Override
	default void decreaseActivity() {
		throw oops("ShallowAntecedent must be instantiated first.");
	}
}
