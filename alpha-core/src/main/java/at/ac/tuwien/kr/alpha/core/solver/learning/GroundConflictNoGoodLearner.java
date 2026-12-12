/**
 * Copyright (c) 2016-2018, the Alpha Team.
 * All rights reserved.
 *
 * Additional changes made by Siemens.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1) Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2) Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package at.ac.tuwien.kr.alpha.core.solver.learning;

import at.ac.tuwien.kr.alpha.core.common.Assignment;
import at.ac.tuwien.kr.alpha.core.common.AtomStore;
import at.ac.tuwien.kr.alpha.core.common.NoGood;
import at.ac.tuwien.kr.alpha.core.solver.Antecedent;
import at.ac.tuwien.kr.alpha.core.solver.TrailAssignment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static at.ac.tuwien.kr.alpha.commons.util.Util.oops;
import static at.ac.tuwien.kr.alpha.core.programs.atoms.Literals.*;
import static at.ac.tuwien.kr.alpha.core.solver.NoGoodStore.LBD_NO_VALUE;

/**
 * Conflict-driven learning on ground clauses.
 *
 * Copyright (c) 2016-2020, the Alpha Team.
 */
public class GroundConflictNoGoodLearner {
	/** Test only: switches off one dependency propagation point; deliberately UNSOUND, the fuzzers must notice. */
	private static final String UNSOUND_DEPS = System.getProperty("alpha.test.unsoundDeps", "");

	private static final Logger LOGGER = LoggerFactory.getLogger(GroundConflictNoGoodLearner.class);

	private final Assignment assignment;
	private final AtomStore atomStore;

	/**
	 * Given a conflicting NoGood, computes a conflict-free backjumping level such that the given NoGood is not
	 * violated.
	 *
	 * @param violatedNoGood the conflicting NoGood.
	 * @return -1 if the violatedNoGood cannot be satisfied, otherwise
	 * 	   0 if violatedNoGood is unary, and else
	 * 	   the highest backjumping level such that the NoGood is no longer violated.
	 */
	public int computeConflictFreeBackjumpingLevel(NoGood violatedNoGood) {
		// If violatedNoGood is unary, backjump to decision level 0 if it can be satisfied.
		if (violatedNoGood.isUnary()) {
			int literal = violatedNoGood.getLiteral(0);
			int literalDecisionLevel = assignment.getRealWeakDecisionLevel(atomOf(literal));
			if (literalDecisionLevel > 0) {
				return 0;
			} else {
				return -1;
			}
		}
		int highestDecisionLevel = -1;
		int secondHighestDecisionLevel = -1;
		int numAtomsInHighestLevel = 0;
		int[] reasonLiterals = violatedNoGood.asAntecedent().getReasonLiterals();
		for (int literal : reasonLiterals) {
			int literalDecisionLevel = assignment.getRealWeakDecisionLevel(atomOf(literal));
			if (literalDecisionLevel == highestDecisionLevel) {
				numAtomsInHighestLevel++;
			} else if (literalDecisionLevel > highestDecisionLevel) {
				secondHighestDecisionLevel = highestDecisionLevel;
				highestDecisionLevel = literalDecisionLevel;
				numAtomsInHighestLevel = 1;
			} else if (literalDecisionLevel > secondHighestDecisionLevel) {
				secondHighestDecisionLevel = literalDecisionLevel;
			}
		}
		if (numAtomsInHighestLevel == 1) {
			return secondHighestDecisionLevel;
		}
		return highestDecisionLevel - 1;
	}

	public static class ConflictAnalysisResult {
		public static final ConflictAnalysisResult UNSAT = new ConflictAnalysisResult();

		public final NoGood learnedNoGood;
		public final int backjumpLevel;
		public final Collection<Integer> resolutionAtoms;
		public final int lbd;
		/**
		 * True if conflict analysis resolved through an enumeration nogood, so the learned nogood is sound only
		 * for the answer-set-blocked program and must not be retained across shots.
		 */
		public final boolean transientDerived;
		/** EXPERIMENT (selective retention): units the learned nogood's derivation relied on; null = none. */
		public java.util.BitSet retractionDeps;

		private ConflictAnalysisResult() {
			learnedNoGood = null;
			backjumpLevel = -1;
			resolutionAtoms = null;
			lbd = LBD_NO_VALUE;
			transientDerived = false;
		}

		public ConflictAnalysisResult(NoGood learnedNoGood, int backjumpLevel, Collection<Integer> resolutionAtoms) {
			this(learnedNoGood, backjumpLevel, resolutionAtoms, LBD_NO_VALUE);
		}

		public ConflictAnalysisResult(NoGood learnedNoGood, int backjumpLevel, Collection<Integer> resolutionAtoms, int lbd) {
			this(learnedNoGood, backjumpLevel, resolutionAtoms, lbd, false);
		}

		public ConflictAnalysisResult(NoGood learnedNoGood, int backjumpLevel, Collection<Integer> resolutionAtoms, int lbd, boolean transientDerived) {
			if (backjumpLevel < 0) {
				throw oops("Backjumping level is smaller than 0");
			}

			this.learnedNoGood = learnedNoGood;
			this.backjumpLevel = backjumpLevel;
			this.resolutionAtoms = resolutionAtoms;
			this.lbd = lbd;
			this.transientDerived = transientDerived;
		}

		@Override
		public String toString() {
			if (this == UNSAT) {
				return "UNSATISFIABLE";
			}
			return learnedNoGood + "@" + backjumpLevel;
		}
	}

	public GroundConflictNoGoodLearner(Assignment assignment, AtomStore atomStore) {
		this.assignment = assignment;
		this.atomStore = atomStore;
	}

	public ConflictAnalysisResult analyzeConflictingNoGood(Antecedent violatedNoGood) {
		LOGGER.trace("Analyzing violated nogood: {}", violatedNoGood);
		return analyzeTrailBased(violatedNoGood);
	}

	public ConflictAnalysisResult analyzeConflictFromAddingNoGood(Antecedent violatedNoGood) {
		LOGGER.trace("Analyzing conflict caused by adding the (violated) nogood: {}", violatedNoGood);
		// Simply compute appropriate backjumping level.
		int removingConflict = backjumpLevelRemovingConflict(violatedNoGood);
		if (removingConflict < 0) {
			return ConflictAnalysisResult.UNSAT;
		}
		return new ConflictAnalysisResult(null, removingConflict, Collections.emptyList(), LBD_NO_VALUE);
	}

	private int backjumpLevelRemovingConflict(Antecedent violatedNoGood) {
		int highestDL = 0;
		int[] reasonLiterals = violatedNoGood.getReasonLiterals();
		for (int literal : reasonLiterals) {
			int literalDL = assignment.getWeakDecisionLevel(atomOf(literal));
			if (literalDL > highestDL) {
				highestDL = literalDL;
			}
		}
		return highestDL - 1;
	}

	private String reasonsToString(Collection<Integer> reasons) {
		StringBuilder sb = new StringBuilder("{");
		for (int reasonLiteral : reasons) {
			sb.append(isPositive(reasonLiteral) ? "+" + atomOf(reasonLiteral) : "-" + atomOf(reasonLiteral));
			sb.append("@");
			sb.append(assignment.getWeakDecisionLevel(atomOf(reasonLiteral)));
			sb.append(", ");
		}
		sb.append("}");
		return sb.toString();
	}

	private String reasonsToString(int[] reasons) {
		return reasonsToString(IntStream.of(reasons != null ? reasons : new int[0]).boxed().collect(Collectors.toList()));
	}

	private ConflictAnalysisResult analyzeTrailBased(Antecedent conflictReason) {
		LOGGER.trace("Analyzing trail based.");
		if (assignment.getDecisionLevel() == 0) {
			LOGGER.trace("Conflict on decision level 0.");
			return ConflictAnalysisResult.UNSAT;
		}
		int numLiteralsInConflictLevel = 0;
		List<Integer> resolutionLiterals = new ArrayList<>();
		List<Integer> resolutionAtoms = new ArrayList<>();
		int currentDecisionLevel = assignment.getDecisionLevel();
		Set<Integer> seenAtoms = new HashSet<>();		// NOTE: other solvers use a global array for seen atoms, this might be slightly faster (initial tests with local arrays showed no significant improvement).
		Set<Integer> processedAtoms = new HashSet<>();	// Since trail contains 2 entries for MBT->TRUE assigned atoms, explicitly record which seen atoms have ben processed to avoid processing seen atoms twice.
		int[] currentConflictReason = conflictReason.getReasonLiterals();
		int backjumpLevel = -1;
		// Track whether any nogood resolved through (the conflicting one, or any antecedent expanded at the
		// current decision level below) is an enumeration nogood. If so, the learned resolvent is sound only
		// for the answer-set-blocked program and must be registered as enumeration-scoped by the caller.
		boolean transientDerived = conflictReason.fromTransient();
		final boolean trackDeps = at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.TRACK && assignment instanceof TrailAssignment;
		java.util.BitSet deps = trackDeps ? conflictReason.retractionDeps() : null;
		if (trackDeps && conflictReason.getReasonLiterals().length == 1) {
			deps = at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.with(deps,
					at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.factBit(atomOf(conflictReason.getReasonLiterals()[0])));
		}
		conflictReason.bumpActivity();
		TrailAssignment.TrailBackwardsWalker trailWalker = ((TrailAssignment)assignment).getTrailBackwardsWalker();
		if (LOGGER.isTraceEnabled()) {
			LOGGER.trace("Current trail is: {}", trailWalker);
			LOGGER.trace("Violated nogood is: {}", reasonsToString(conflictReason.getReasonLiterals()));
		}
		int nextAtom = -1;
		do {
			// Add current conflict reasons; only add those of lower decision levels, since from current one, only the 1UIP literal will be added.
			if (LOGGER.isTraceEnabled()) {
				LOGGER.trace("Atom {} implied by {}, resolving with that nogood", nextAtom, reasonsToString(currentConflictReason));
			}
			for (int literal : currentConflictReason) {
				// Seen atoms have already been dealt with.
				if (!seenAtoms.contains(atomOf(literal))) {
					seenAtoms.add(atomOf(literal));
					int literalDecisionLevel = assignment.getWeakDecisionLevel(atomOf(literal));
					if (literalDecisionLevel == currentDecisionLevel) {
						numLiteralsInConflictLevel++;
					} else {
						resolutionLiterals.add(literal);
						if (literalDecisionLevel > backjumpLevel) {
							backjumpLevel = literalDecisionLevel;
						}
					}
					resolutionAtoms.add(atomOf(literal));
				}
			}
			if (LOGGER.isTraceEnabled()) {
				LOGGER.trace("LiteralsInConflictLevel now: {}", numLiteralsInConflictLevel);
				LOGGER.trace("Seen atoms are {}.", seenAtoms);
				LOGGER.trace("Intermediate learned literals: {}", reasonsToString(resolutionLiterals));
			}
			// Find next literal, i.e. first from top of trail that has been seen but is not yet processed, also skip atoms whose TRUE assignment is on current level but their MBT/weak assignment is lower.
			do {
				int nextLiteral = trailWalker.getNextLowerLiteral();
				nextAtom = atomOf(nextLiteral);
				if (LOGGER.isTraceEnabled()) {
					LOGGER.trace("Next literal on trail is: {}", isPositive(nextLiteral) ? "+" + nextAtom : "-" + nextAtom);
				}
			} while (assignment.getWeakDecisionLevel(nextAtom) != currentDecisionLevel || !seenAtoms.contains(nextAtom) || processedAtoms.contains(nextAtom));
			Antecedent impliedBy = assignment.getImpliedBy(nextAtom);
			if (impliedBy != null) {
				currentConflictReason = impliedBy.getReasonLiterals();
				transientDerived |= impliedBy.fromTransient();
				if (trackDeps) {
					deps = at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.union(deps, ((TrailAssignment) assignment).ownDeps(nextAtom, impliedBy));
				}
				impliedBy.bumpActivity();
			}
			processedAtoms.add(nextAtom);
		} while (numLiteralsInConflictLevel-- > 1);
		// Add the 1UIP literal.
		resolutionLiterals.add(atomToLiteral(nextAtom, assignment.getTruth(nextAtom).toBoolean()));

		MinimizationResult minimization = minimizeLearnedLiterals(resolutionLiterals, seenAtoms);
		int[] learnedLiterals = minimization.literals;
		// Minimization may have resolved through an enumeration nogood the 1UIP walk never visited.
		transientDerived |= minimization.transientDerived;
		// alpha.test.unsoundDeps=noMinimization: UNSOUND fuzz control (minimization's dependencies are lost).
		if (trackDeps && !"noMinimization".equals(UNSOUND_DEPS)) {
			deps = at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.union(deps, minimization.retractionDeps);
		}

		NoGood learnedNoGood = NoGood.learnt(learnedLiterals);
		if (LOGGER.isTraceEnabled()) {
			LOGGER.trace("Learned NoGood is: {}", atomStore.noGoodToString(learnedNoGood));
		}

		int backjumpingDecisionLevel = computeBackjumpingDecisionLevel(learnedNoGood);
		if (backjumpingDecisionLevel < 0) {
			// Due to out-of-order assigned literals, the learned nogood may be not assigning.
			backjumpingDecisionLevel = computeConflictFreeBackjumpingLevel(learnedNoGood);
			if (backjumpingDecisionLevel < 0) {
				return ConflictAnalysisResult.UNSAT;
			}
		}
		if (LOGGER.isTraceEnabled()) {
			LOGGER.trace("Backjumping decision level: {}", backjumpingDecisionLevel);
		}
		ConflictAnalysisResult result = new ConflictAnalysisResult(learnedNoGood, backjumpingDecisionLevel, resolutionAtoms, computeLBD(learnedLiterals), transientDerived);
		result.retractionDeps = deps;
		return result;
	}

	/**
	 * Result of local clause minimization: the surviving literals, and whether any literal was resolved away
	 * through a transient nogood. The latter taints the whole learned nogood — it is then an implicate of
	 * {@code N_s ∪ N_ℓ ∪ N_t}, not of {@code N_s ∪ N_ℓ}, and must be marked transient so it is purged with the
	 * other transient nogoods at the shot boundary rather than persisting unsoundly.
	 */
	/** TEMP experiment -Dalpha.test.recursiveMin=true: MiniSat-style recursive minimization of learned nogoods. */
	private static final boolean RECURSIVE_MIN = Boolean.getBoolean("alpha.test.recursiveMin");
	private static final int RECURSIVE_MIN_DEPTH = 200;
	private final Set<Integer> provenRedundant = new HashSet<>();
	private final Set<Integer> provenFailed = new HashSet<>();

	/**
	 * One recursive redundancy check of a learned literal: the literal is redundant if every other literal of its
	 * antecedent is in the nogood (seen), at decision level 0, or itself redundant. Taint and retraction deps of
	 * every antecedent / level-0 literal used are collected and committed only if the whole check succeeds.
	 */
	private final class RedundancyCheck {
		final Set<Integer> seen;
		final boolean trackDeps;
		boolean taint;
		java.util.BitSet deps;
		final List<Integer> newlyProven = new ArrayList<>();

		RedundancyCheck(Set<Integer> seen, boolean trackDeps) {
			this.seen = seen;
			this.trackDeps = trackDeps;
		}

		boolean redundant(int atom, Antecedent antecedent, int depth) {
			if (depth > RECURSIVE_MIN_DEPTH) {
				return false;
			}
			taint |= antecedent.fromTransient();
			if (trackDeps) {
				deps = at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.union(deps, ((TrailAssignment) assignment).ownDeps(atom, antecedent));
			}
			for (int reason : antecedent.getReasonLiterals()) {
				int a = atomOf(reason);
				if (a == atom || seen.contains(a) || newlyProven.contains(a) || provenRedundant.contains(a)) {
					continue;
				}
				if (assignment.getWeakDecisionLevel(a) == 0) {
					Antecedent zero = assignment.getImpliedBy(a);
					if (zero != null && zero.fromTransient()
							|| assignment instanceof TrailAssignment && ((TrailAssignment) assignment).isTaintedAtLevelZero(a)) {
						taint = true;
					}
					if (trackDeps) {
						deps = at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.union(deps, ((TrailAssignment) assignment).getDepsAtLevelZero(a));
					}
					continue;
				}
				if (provenFailed.contains(a)) {
					return false;
				}
				Antecedent ante = assignment.getImpliedBy(a);
				if (ante == null || !redundant(a, ante, depth + 1)) {
					provenFailed.add(a);
					return false;
				}
				newlyProven.add(a);
			}
			return true;
		}

		void commit() {
			provenRedundant.addAll(newlyProven);
		}
	}

	private static final class MinimizationResult {
		final int[] literals;
		final boolean transientDerived;
		java.util.BitSet retractionDeps;

		MinimizationResult(int[] literals, boolean transientDerived) {
			this.literals = literals;
			this.transientDerived = transientDerived;
		}
	}

	private MinimizationResult minimizeLearnedLiterals(List<Integer> resolutionLiterals, Set<Integer> seenAtoms) {
		provenRedundant.clear();
		provenFailed.clear();
		int[] learnedLiterals = new int[resolutionLiterals.size()];
		int i = 0;
		// Removing a literal here is an extra resolution step through the nogood that implied it. If that
		// nogood is enumeration-scoped, the minimized resolvent inherits the enumeration taint just as the
		// 1UIP walk's resolutions do — otherwise a nogood that only became enumeration-derived via
		// minimization would survive the shot-boundary purge tagged LEARNT and unsoundly block a valid answer
		// set in a later shot. Tracked here (the 1UIP walk cannot see it: it never visits these lower-level
		// literals' antecedents).
		boolean transientDerived = false;
		final boolean trackDeps = at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.TRACK && assignment instanceof TrailAssignment;
		java.util.BitSet deps = null;
		// Do local clause minimization: if an implied literal has all its antecedents seen (i.e., in the clause already), it can be removed.
		learnedLiteralsLoop:
		for (Integer resolutionLiteral : resolutionLiterals) {
			Antecedent antecedent = assignment.getImpliedBy(atomOf(resolutionLiteral));
			if (assignment.getWeakDecisionLevel(atomOf(resolutionLiteral)) == 0) {
				// Skip literals from decision level 0. Dropping such a literal resolves it away through the whole
				// chain of level-0 propagations that forced it at the root; if any nogood in that chain is
				// transient (e.g. a completion nogood behind a structural one), the resolvent is tainted.
				if (antecedent != null && antecedent.fromTransient()
						|| assignment instanceof TrailAssignment && ((TrailAssignment) assignment).isTaintedAtLevelZero(atomOf(resolutionLiteral))) {
					transientDerived = true;
				}
				// alpha.test.unsoundDeps=noLevelZero: UNSOUND fuzz control (dropped level-0 literals add no dependencies).
				if (trackDeps && !"noLevelZero".equals(UNSOUND_DEPS)) {
					// Dropping a level-0 literal relies on every unit behind its level-0 derivation.
					deps = at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.union(deps, ((TrailAssignment) assignment).getDepsAtLevelZero(atomOf(resolutionLiteral)));
				}
				continue;
			}
			if (antecedent == null) {
				// The resolutionLiteral is a decision, keep it.
				learnedLiterals[i++] = resolutionLiteral;
			} else if (RECURSIVE_MIN) {
				RedundancyCheck check = new RedundancyCheck(seenAtoms, trackDeps);
				if (check.redundant(atomOf(resolutionLiteral), antecedent, 0)) {
					check.commit();
					transientDerived |= check.taint;
					if (trackDeps) {
						deps = at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.union(deps, check.deps);
					}
				} else {
					learnedLiterals[i++] = resolutionLiteral;
				}
			} else {
				for (int antecedentReasonLiteral : antecedent.getReasonLiterals()) {
					// Only add current resolutionLiteral if at least one of its antecedents has not been seen already.
					if (!seenAtoms.contains(atomOf(antecedentReasonLiteral))) {
						learnedLiterals[i++] = resolutionLiteral;
						continue learnedLiteralsLoop;
					}
				}
				// Self-subsumption: resolutionLiteral is removed by resolving through its antecedent. An
				// enumeration-scoped antecedent taints the resolvent.
				if (antecedent.fromTransient()) {
					transientDerived = true;
				}
				if (trackDeps) {
					deps = at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.union(deps, ((TrailAssignment) assignment).ownDeps(atomOf(resolutionLiteral), antecedent));
				}
			}
		}
		// Shrink array if we did not copy over all literals from resolutionLiterals.
		if (i < resolutionLiterals.size()) {
			learnedLiterals = Arrays.copyOf(learnedLiterals, i);
		}
		MinimizationResult result = new MinimizationResult(learnedLiterals, transientDerived);
		result.retractionDeps = deps;
		return result;
	}

	private int computeLBD(int[] literals) {
		HashSet<Integer> occurringDecisionLevels = new HashSet<>();
		for (int literal : literals) {
			if (!assignment.isAssigned(atomOf(literal))) {
				throw oops("Atom is not assigned: " + atomOf(literal));
			}
			occurringDecisionLevels.add(assignment.getWeakDecisionLevel(atomOf(literal)));
		}
		return occurringDecisionLevels.size();
	}

	/**
	 * Compute the backjumping decision level, i.e., the decision level on which the learned NoGood is assigning (NoGood is unit and propagates).
	 * This usually is the second highest decision level occurring in the learned NoGood, but due to assignments of MBT no such decision level may exist.
	 * @param learnedNoGood
	 * @return -1 if there is no decisionLevel such that backjumping to it makes the learnedNoGood unit.
	 */
	private int computeBackjumpingDecisionLevel(NoGood learnedNoGood) {
		LOGGER.trace("Computing backjumping decision level for {}.", learnedNoGood);
		int highestDecisionLevel = -1;
		int secondHighestDecisionLevel = -1;
		int numLiteralsOfHighestDecisionLevel = -1;
		if (learnedNoGood.isUnary()) {
			// Singleton NoGoods induce a backjump to the decision level before the NoGood got violated.
			int singleLiteralDecisionLevel = assignment.get(atomOf(learnedNoGood.getLiteral(0))).getDecisionLevel();
			if (assignment instanceof TrailAssignment) {
				singleLiteralDecisionLevel = Math.min(singleLiteralDecisionLevel, ((TrailAssignment) assignment).getOutOfOrderDecisionLevel(learnedNoGood.getPositiveLiteral(0)));
			}
			int singleLiteralBackjumpingLevel = singleLiteralDecisionLevel - 1 >= 0 ? singleLiteralDecisionLevel - 1 : 0;
			LOGGER.trace("NoGood has only one literal, backjumping to level: {}", singleLiteralBackjumpingLevel);
			return singleLiteralBackjumpingLevel;
		}
		int[] reasonLiterals = learnedNoGood.asAntecedent().getReasonLiterals();
		for (int integer : reasonLiterals) {
			int atomDecisionLevel = assignment.getWeakDecisionLevel(atomOf(integer));
			if (assignment instanceof TrailAssignment) {
				atomDecisionLevel = Math.min(atomDecisionLevel, ((TrailAssignment) assignment).getOutOfOrderDecisionLevel(atomOf(integer)));
			}
			if (atomDecisionLevel == highestDecisionLevel) {
				numLiteralsOfHighestDecisionLevel++;
			}
			if (atomDecisionLevel > highestDecisionLevel) {
				secondHighestDecisionLevel = highestDecisionLevel;
				highestDecisionLevel = atomDecisionLevel;
				numLiteralsOfHighestDecisionLevel = 1;
			} else {
				if (atomDecisionLevel < highestDecisionLevel && atomDecisionLevel > secondHighestDecisionLevel) {
					secondHighestDecisionLevel = atomDecisionLevel;
				}
			}
		}
		if (numLiteralsOfHighestDecisionLevel != 1) {
			LOGGER.trace("NoGood contains not just one literal in the second-highest decision level. Backjumping decision level is -1.");
			return -1;
		}
		LOGGER.trace("Backjumping decision level is: {}", secondHighestDecisionLevel);
		return secondHighestDecisionLevel;
	}
}
