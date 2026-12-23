/**
 * Copyright (c) 2016-2019, the Alpha Team.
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
package at.ac.tuwien.kr.alpha.core.solver;

import at.ac.tuwien.kr.alpha.api.programs.atoms.BasicAtom;
import at.ac.tuwien.kr.alpha.core.common.Assignment;
import at.ac.tuwien.kr.alpha.core.common.AtomStore;
import at.ac.tuwien.kr.alpha.core.common.IntIterator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static at.ac.tuwien.kr.alpha.commons.util.Util.arrayGrowthSize;
import static at.ac.tuwien.kr.alpha.commons.util.Util.oops;
import static at.ac.tuwien.kr.alpha.core.programs.atoms.Literals.atomOf;
import static at.ac.tuwien.kr.alpha.core.programs.atoms.Literals.atomToLiteral;
import static at.ac.tuwien.kr.alpha.core.programs.atoms.Literals.isPositive;
import static at.ac.tuwien.kr.alpha.core.solver.Atoms.isAtom;
import static at.ac.tuwien.kr.alpha.core.solver.ThriceTruth.FALSE;
import static at.ac.tuwien.kr.alpha.core.solver.ThriceTruth.MBT;
import static at.ac.tuwien.kr.alpha.core.solver.ThriceTruth.TRUE;

/**
 * An implementation of Assignment using a trail (of literals) and arrays as underlying structures for storing
 * assignments.
 *
 * Copyright (c) 2018-2020, the Alpha Team.
 */
public class TrailAssignment implements WritableAssignment, Checkable {
	private static final Logger LOGGER = LoggerFactory.getLogger(TrailAssignment.class);
	static final Antecedent CLOSING_INDICATOR_ANTECEDENT = new Antecedent() {
		int[] literals = new int[0];

		@Override
		public int[] getReasonLiterals() {
			return literals;
		}

		@Override
		public void bumpActivity() {
		}

		@Override
		public void decreaseActivity() {
		}

		@Override
		public String toString() {
			return "ClosingIndicatorAntecedent";
		}
	};

	private final AtomStore atomStore;
	private ChoiceManager choiceManagerCallback;

	/**
	 * Contains for each known atom a value whose two least
	 * significant bits encode the atom's truth value
	 * (cf. {@link TrailAssignment#translateTruth(int)}
	 * and whose remaining bits encode the atom's weak decision level. 
	 */
	private int[] values;

	private int[] strongDecisionLevels;
	private Antecedent[] impliedBy;
	private boolean[] callbackUponChange;
	/**
	 * Per atom: its decision-level-0 assignment rests, directly or through a chain of level-0 propagations, on a
	 * transient nogood (or on closing). Such a truth value holds for the current shot only, so a learned nogood
	 * that drops the atom's literal as "true at level 0 anyway" must itself be transient.
	 */
	private boolean[] taintedAtLevelZero;
	/**
	 * Previous-answer-set guidance (AlphaInc session behaviour). The answer set of the last shot is stored and,
	 * from the next shot on, (1) its true choices are re-taken first, until the shot's first conflict, and (2) the
	 * branching heuristic prefers TRUE for every atom that was true in it, also after restarts. Purely a branching
	 * order: nothing is pruned.
	 *
	 * True from the first shot boundary at which an answer set of an earlier shot is stored. Only then does the
	 * previous answer set steer the search and only then does the solver restart, so a solver that never crosses a
	 * shot boundary (plain Alpha, a rebuilt session) behaves exactly as before.
	 */
	private boolean previousShotModelAvailable;
	private boolean modelCaptured;
	/** Per atom: its truth value in the last answer set found (0 = unknown, 1 = true, 2 = false). */
	private byte[] modelPhase = new byte[0];
	private int[] modelTrueAtoms = new int[0];
	private int modelCursor;
	private boolean replayActive = true;

	public boolean hasPreviousShotModel() {
		return previousShotModelAvailable;
	}

	public void captureModelPhases() {
		modelCaptured = true;
		if (modelPhase.length < values.length) {
			modelPhase = Arrays.copyOf(modelPhase, values.length);
		}
		int[] trueAtoms = new int[values.length];
		int n = 0;
		for (int atom = 1; atom < values.length; atom++) {
			ThriceTruth truth = getTruth(atom);
			modelPhase[atom] = truth == null ? 0 : (byte) (truth.toBoolean() ? 1 : 2);
			if (truth == TRUE) {
				trueAtoms[n++] = atom;
			}
		}
		modelTrueAtoms = Arrays.copyOf(trueAtoms, n);
	}

	/**
	 * The next atom that was true in the previous answer set, in a fixed order, or -1 when there is none or the
	 * replay has stopped. The caller checks whether it is an open choice; each atom is offered once per shot.
	 */
	/**
	 * TEMP experiment: -Dalpha.test.guidance = full (default) | replay | restart | none. full = replay until the first
	 * conflict + TRUE preference for the whole shot; replay = replay only, no preference; restart = replay + preference
	 * until the shot's first restart; none = no guidance. Restarts are unaffected.
	 */
	private static final String GUIDANCE = System.getProperty("alpha.test.guidance",
			Boolean.getBoolean("alpha.test.noGuidance") ? "none" : "full");
	private static final boolean NO_GUIDANCE = "none".equals(GUIDANCE);
	private boolean preferenceActive = true;

	public int nextModelTrueAtom() {
		if (NO_GUIDANCE || !previousShotModelAvailable || !replayActive || modelCursor >= modelTrueAtoms.length) {
			return -1;
		}
		return modelTrueAtoms[modelCursor++];
	}

	/** @return 1 if the atom was true in the previous answer set (prefer TRUE), else 0 (no preference). */
	public int getPreferredPhase(int atom) {
		if (NO_GUIDANCE || !preferenceActive || "replay".equals(GUIDANCE) || !previousShotModelAvailable || atom >= modelPhase.length) {
			return 0;
		}
		return modelPhase[atom] == 1 ? 1 : 0;
	}

	/** The replay of the previous answer set stops at the shot's first conflict. */
	public void conflictOccurred() {
		replayActive = false;
	}

	/** A restart happened in this shot (TEMP guidance experiment). */
	public void restartOccurred() {
		if ("restart".equals(GUIDANCE)) {
			preferenceActive = false;
		}
	}

	/** TEMP experiment -Dalpha.test.phaseSaving=true: last value of each atom when it was backtracked. */
	public static final boolean PHASE_SAVING = Boolean.getBoolean("alpha.test.phaseSaving");
	private byte[] savedPhase = new byte[0];

	/** @return 1 (TRUE), 2 (FALSE) or 0 (none) for the atom's saved phase. */
	public int getSavedPhase(int atom) {
		return atom < savedPhase.length ? savedPhase[atom] : 0;
	}

	private static final boolean RESET_PHASES = Boolean.getBoolean("alpha.test.resetPhasesPerShot"); // TEMP

	public void newShot() {
		if (RESET_PHASES) {
			Arrays.fill(savedPhase, (byte) 0);
		}
		preferenceActive = true;
		previousShotModelAvailable = modelCaptured;
		modelCursor = 0;
		replayActive = true;
	}

	/*
	 * Selective retention: the units a level-0 assignment relied on, computed LAZILY. An atom has up to two level-0
	 * trail entries (its first assignment, and the TRUE that may upgrade an MBT). The set of an entry is its own
	 * contribution (see ownDeps) plus, for every other reason literal, the sets of that atom's entries made BEFORE
	 * this one: exactly what an eager computation at assignment time saw. Entries are ordered by a monotone stamp,
	 * so the "before" edges form a DAG. Computing eagerly cost a BitSet per level-0 assignment, most never read
	 * (Gardener W=500: 18 GB of garbage over five shots, propagation only, no conflict ever asked for one).
	 */
	private static final java.util.BitSet EMPTY_DEPS = new java.util.BitSet();

	/*
	 * Level-0 trail reuse (see keepLevelZeroPrefix). Per trail position of a level-0 entry: how far propagation had
	 * come and how many nogoods had been added to the store when the entry was made, and whether the entry is the
	 * TRUE upgrade of an earlier MBT entry.
	 */
	private int[] propagatedWhenAssigned = new int[0];
	private long[] addsWhenAssigned = new long[0];
	private boolean[] entryIsUpgrade = new boolean[0];
	private long noGoodAdds;
	private static final String UNSOUND_TRAIL_REUSE = System.getProperty("alpha.test.unsoundTrailReuse", "");

	/** The store calls this after every nogood it added (level-0 trail reuse). */
	void noGoodAdded() {
		noGoodAdds++;
	}

	private void recordLevelZeroEntry(boolean upgrade) {
		final int position = trailSize - 1;
		propagatedWhenAssigned[position] = nextPositionInTrail;
		addsWhenAssigned[position] = noGoodAdds;
		entryIsUpgrade[position] = upgrade;
	}

	/**
	 * Level-0 trail reuse: instead of clearing the whole trail at a shot boundary, keep its longest prefix that is
	 * still derivable from the program of the next shot. A level-0 entry is derived from earlier entries and one
	 * antecedent, so the prefix ends at the first entry that (1) rests on a transient nogood or on closing, (2) is
	 * the atom of a retracted fact, or (3) has an antecedent whose own conditions are broken. By induction every
	 * entry before it follows from nogoods that are kept.
	 *
	 * <p>Cutting back to position k is an ordinary backtrack to the moment entry k was made: propagation resumes
	 * where it stood then. Nogoods added later chose their watches knowing the removed entries, so if there are any,
	 * propagation restarts at the beginning of the prefix, which revisits every watch of a true literal.
	 *
	 * <p>Pre: decision level 0, a tracking retention mode.
	 *
	 * @param broken the condition bits broken in this shot boundary
	 * @return the length of the kept prefix
	 */
	int keepLevelZeroPrefix(java.util.BitSet broken) {
		// alpha.test.unsoundTrailReuse: UNSOUND fuzz controls. ignoreBroken = retractions and additions cut nothing;
		// ignoreTaint = shot-local entries are kept; noRestart = propagation never restarts for nogoods added later.
		if ("ignoreBroken".equals(UNSOUND_TRAIL_REUSE)) {
			broken = new java.util.BitSet();
		}
		if (getDecisionLevel() != 0 || !RetractionDeps.TRACK) {
			throw oops("Level-0 trail reuse outside decision level 0 or without dependency tracking");
		}
		int keep = 0;
		while (keep < trailSize && isLevelZeroEntryKept(keep, broken)) {
			keep++;
		}
		if (keep < trailSize) {
			final int resumeAt = addsWhenAssigned[keep] == noGoodAdds || "noRestart".equals(UNSOUND_TRAIL_REUSE) ? propagatedWhenAssigned[keep] : 0;
			for (int position = trailSize - 1; position >= keep; position--) {
				final int atom = atomOf(trail[position]);
				if (entryIsUpgrade[position]) {
					values[atom] = translateTruth(MBT);
					mbtCount++;
					strongDecisionLevels[atom] = -1;
					stampTrue[atom] = 0;
					trueAntecedentAtZero[atom] = null;
					depsTrue[atom] = null;
				} else {
					if (getTruth(atom) == MBT) {
						mbtCount--;
					}
					values[atom] = 0;
					strongDecisionLevels[atom] = -1;
					impliedBy[atom] = null;
					taintedAtLevelZero[atom] = false;
					forgetLevelZeroDeps(atom);
				}
				trail[position] = 0;
				informCallback(atom);
			}
			trailSize = keep;
			nextPositionInTrail = Math.min(nextPositionInTrail, resumeAt);
			newAssignmentsIterator = Math.min(newAssignmentsIterator, keep);
		}
		didChange = true;
		return keep;
	}

	private boolean isLevelZeroEntryKept(int position, java.util.BitSet broken) {
		final int atom = atomOf(trail[position]);
		if (taintedAtLevelZero[atom] && !"ignoreTaint".equals(UNSOUND_TRAIL_REUSE) || RetractionDeps.isFactBroken(atom, broken)) {
			return false;
		}
		final Antecedent antecedent = entryIsUpgrade[position] ? trueAntecedentAtZero[atom] : impliedBy[atom];
		if (antecedent == null) {
			return false;
		}
		if (broken.isEmpty()) {
			return true;
		}
		if (antecedent instanceof ShallowAntecedent) {
			final boolean truth = entryIsUpgrade[position] || getTruth(atom).toBoolean();
			return !((ShallowAntecedent) antecedent).dependsOnBroken(atomToLiteral(atom, !truth), broken);
		}
		return !RetractionDeps.intersects(antecedent.retractionDeps(), broken);
	}
	private long nextStamp = 1;
	private long[] stampFirst = new long[0];
	private long[] stampTrue = new long[0];
	private Antecedent[] trueAntecedentAtZero = new Antecedent[0];
	private java.util.BitSet[] depsFirst = new java.util.BitSet[0];	// memo; null = not computed yet
	private java.util.BitSet[] depsTrue = new java.util.BitSet[0];
	private ArrayList<OutOfOrderLiteral> outOfOrderLiterals = new ArrayList<>();
	private int highestDecisionLevelContainingOutOfOrderLiterals;
	private int[] trail = new int[0];
	private int trailSize;
	private ArrayList<Integer> trailIndicesOfDecisionLevels = new ArrayList<>();

	private int nextPositionInTrail;
	private int newAssignmentsIterator;
	private int mbtCount;
	private boolean didChange;
	private boolean checksEnabled;
	long replayCounter;

	public TrailAssignment(AtomStore atomStore, boolean checksEnabled) {
		this.checksEnabled = checksEnabled;
		this.atomStore = atomStore;
		this.values = new int[0];
		this.strongDecisionLevels = new int[0];
		this.impliedBy = new Antecedent[0];
		this.callbackUponChange = new boolean[0];
		this.taintedAtLevelZero = new boolean[0];
		this.trailIndicesOfDecisionLevels.add(0);
		nextPositionInTrail = 0;
		newAssignmentsIterator = 0;
	}

	public TrailAssignment(AtomStore atomStore) {
		this(atomStore, false);
	}

	@Override
	public void clear() {
		mbtCount = 0;
		Arrays.fill(values, 0);
		Arrays.fill(strongDecisionLevels, -1);
		Arrays.fill(impliedBy, null);
		Arrays.fill(callbackUponChange, false);
		Arrays.fill(taintedAtLevelZero, false);
		if (RetractionDeps.TRACK) {
			Arrays.fill(stampFirst, 0);
			Arrays.fill(stampTrue, 0);
			Arrays.fill(trueAntecedentAtZero, null);
			Arrays.fill(depsFirst, null);
			Arrays.fill(depsTrue, null);
		}
		outOfOrderLiterals = new ArrayList<>();
		highestDecisionLevelContainingOutOfOrderLiterals = 0;
		Arrays.fill(trail, 0);
		trailSize = 0;
		trailIndicesOfDecisionLevels = new ArrayList<>();
		trailIndicesOfDecisionLevels.add(0);
		nextPositionInTrail = 0;
		newAssignmentsIterator = 0;
	}

	@Override
	public void registerCallbackOnChange(int atom) {
		callbackUponChange[atom] = true;
	}

	@Override
	public void setCallback(ChoiceManager choiceManager) {
		choiceManagerCallback = choiceManager;
	}

	@Override
	public boolean isAssigned(int atom) {
		return values[atom] != 0;
	}

	@Override
	public int getBasicAtomAssignedMBT() {
		for (int atom = 1; atom <= atomStore.getMaxAtomId(); atom++) {
			if (getTruth(atom) == MBT && atomStore.get(atom) instanceof BasicAtom) {
				return atom;
			}
		}
		throw oops("No BasicAtom is assigned MBT.");
	}

	@Override
	public Pollable getAssignmentsToProcess() {
		return new TrailPollable();
	}

	@Override
	public int getRealWeakDecisionLevel(int atom) {
		if (getTruth(atom) == null) {
			return -1;
		}
		int lowestDecisionLevelForAtom = getWeakDecisionLevel(atom);
		for (OutOfOrderLiteral outOfOrderLiteral : outOfOrderLiterals) {
			if (outOfOrderLiteral.atom == atom && outOfOrderLiteral.decisionLevel < lowestDecisionLevelForAtom) {
				lowestDecisionLevelForAtom = outOfOrderLiteral.decisionLevel;
			}
		}
		return lowestDecisionLevelForAtom;
	}

	/**
	 * Searches out-of-order literals for the lowest decision level the atom is assigned in.
	 * @param atom the atom to check.
	 * @return Integer.MAX_VALUE if the atom is not assigned out-of-order, otherwise the lowest decision level it is assigned.
	 */
	public int getOutOfOrderDecisionLevel(int atom) {
		int lowestDecisionLevel = Integer.MAX_VALUE;
		for (OutOfOrderLiteral outOfOrderLiteral : outOfOrderLiterals) {
			if (outOfOrderLiteral.atom == atom && outOfOrderLiteral.decisionLevel < lowestDecisionLevel) {
				lowestDecisionLevel = outOfOrderLiteral.decisionLevel;
			}
		}
		return lowestDecisionLevel;
	}

	int getOutOfOrderStrongDecisionLevel(int atom) {
		int lowestDecisionLevel = Integer.MAX_VALUE;
		for (OutOfOrderLiteral outOfOrderLiteral : outOfOrderLiterals) {
			if (outOfOrderLiteral.atom == atom && outOfOrderLiteral.value == TRUE && outOfOrderLiteral.decisionLevel < lowestDecisionLevel) {
				lowestDecisionLevel = outOfOrderLiteral.decisionLevel;
			}
		}
		return lowestDecisionLevel;
	}

	private void informCallback(int atom) {
		if (callbackUponChange[atom]) {
			choiceManagerCallback.callbackOnChanged(atom);
		}
	}

	private void removeLastDecisionLevel() {
		// Remove all atoms recorded in the highest decision level.
		int start = trailIndicesOfDecisionLevels.get(getDecisionLevel());
		for (int i = start; i < trailSize; i++) {
			int backtrackAtom = atomOf(trail[i]);
			// Skip already backtracked atoms.
			if (getTruth(backtrackAtom) == null) {
				continue;
			}
			if (getWeakDecisionLevel(backtrackAtom) < getDecisionLevel()) {
				// Restore TRUE to MBT if this was assigned at a lower level.
				if (getTruth(backtrackAtom) != TRUE) {
					throw oops("Backtracking assignment with lower decision level whose value is not TRUE.");
				}
				values[backtrackAtom] = (getWeakDecisionLevel(backtrackAtom) << 2) | translateTruth(MBT);
				mbtCount++;
			} else {
				if (getTruth(backtrackAtom) == MBT) {
					mbtCount--;
				}
				if (PHASE_SAVING) { // TEMP experiment: progress saving (Pipatsrisawat & Darwiche 2007)
					if (savedPhase.length <= backtrackAtom) {
						savedPhase = Arrays.copyOf(savedPhase, Math.max(values.length, backtrackAtom + 1));
					}
					savedPhase[backtrackAtom] = (byte) (getTruth(backtrackAtom).toBoolean() ? 1 : 2);
				}
				values[backtrackAtom] = 0;
			}
			strongDecisionLevels[backtrackAtom] = -1;
			informCallback(backtrackAtom);
			didChange = true;
		}
		// Remove atoms from trail.
		trailSize = start;
		trailIndicesOfDecisionLevels.remove(trailIndicesOfDecisionLevels.size() - 1);
	}

	private void replayOutOfOrderLiterals() {
		// Replay out-of-order assigned literals.
		if (highestDecisionLevelContainingOutOfOrderLiterals >= getDecisionLevel()) {
			// Replay all still-valid literals and remove invalid ones.
			LOGGER.trace("Replaying out-of-order literals.");
			int k = 0; // counter for out-of-order literals to keep further.
			for (OutOfOrderLiteral outOfOrderLiteral : outOfOrderLiterals) {
				if (outOfOrderLiteral.decisionLevel <= getDecisionLevel()) {
					// Replay assignment at current decision level.
					assign(outOfOrderLiteral.atom, outOfOrderLiteral.value, outOfOrderLiteral.impliedBy);
					// If literal is actually below current decision level, keep it.
					if (outOfOrderLiteral.decisionLevel < getDecisionLevel()) {
						outOfOrderLiterals.set(k++, outOfOrderLiteral);
					}
				}
			}
			replayCounter += outOfOrderLiterals.size();
			if (LOGGER.isTraceEnabled()) {
				LOGGER.trace("Replay list contained {} literals, {} were again assigned. Overall replays: {}.", outOfOrderLiterals.size(), k, replayCounter);
			}
			// Remove remaining entries from k onwards.
			while (outOfOrderLiterals.size() > k) {
				outOfOrderLiterals.remove(outOfOrderLiterals.size() - 1);
			}
			highestDecisionLevelContainingOutOfOrderLiterals = outOfOrderLiterals.isEmpty() ? 0 : getDecisionLevel();
		}
	}

	private void resetTrailPointersAndReplayOutOfOrderLiterals() {
		nextPositionInTrail = Math.min(nextPositionInTrail, trailSize);
		newAssignmentsIterator = Math.min(newAssignmentsIterator, trailSize);
		replayOutOfOrderLiterals();
		if (checksEnabled) {
			runInternalChecks();
		}
	}

	@Override
	public void backjump(int decisionLevel) {
		// Remove everything above the target level, but keep the target level unchanged.
		while (getDecisionLevel() > decisionLevel) {
			removeLastDecisionLevel();
		}
		resetTrailPointersAndReplayOutOfOrderLiterals();
	}

	@Override
	public void backtrack() {
		removeLastDecisionLevel();
		resetTrailPointersAndReplayOutOfOrderLiterals();
	}

	@Override
	public void unassignManyAtDecisionLevelZero(Collection<Integer> atomsToUnassign) {
		if (atomsToUnassign == null || atomsToUnassign.isEmpty()) {
			return;
		}
		// Phase 1: validate and clear per-atom state (values, decision levels, antecedents). Dedupe via
		// the `removed` set so duplicate atoms in the input don't double-decrement mbtCount.
		Set<Integer> removed = new HashSet<>(Math.max(16, atomsToUnassign.size() * 2));
		for (Integer atomObj : atomsToUnassign) {
			if (atomObj == null) {
				continue;
			}
			int atom = atomObj;
			if (values[atom] == 0 || getWeakDecisionLevel(atom) != 0) {
				continue;
			}
			if (!removed.add(atom)) {
				continue;
			}
			if (getTruth(atom) == MBT) {
				mbtCount--;
			}
			values[atom] = 0;
			strongDecisionLevels[atom] = -1;
			impliedBy[atom] = null;
			if (RetractionDeps.TRACK) {
				forgetLevelZeroDeps(atom);
			}
			informCallback(atom);
		}
		if (removed.isEmpty()) {
			return;
		}

		// Phase 2: single sweep over the trail. Compact in place, counting how many removed entries
		// fall strictly before each pointer/boundary so we can adjust them once at the end. This
		// matches the per-atom method's `> i` strict comparison: a pointer that sits exactly on a
		// removed entry stays put (it logically references what was at the next slot, which has now
		// shifted left into the pointer's position).
		int decreasesBeforeNextPos = 0;
		int decreasesBeforeNewAsg = 0;
		final int dlCount = trailIndicesOfDecisionLevels.size();
		int[] decreasesBeforeDl = dlCount > 1 ? new int[dlCount] : null;

		int write = 0;
		for (int read = 0; read < trailSize; read++) {
			int lit = trail[read];
			if (removed.contains(atomOf(lit))) {
				if (nextPositionInTrail > read) {
					decreasesBeforeNextPos++;
				}
				if (newAssignmentsIterator > read) {
					decreasesBeforeNewAsg++;
				}
				if (decreasesBeforeDl != null) {
					for (int dl = 1; dl < dlCount; dl++) {
						if (trailIndicesOfDecisionLevels.get(dl) > read) {
							decreasesBeforeDl[dl]++;
						}
					}
				}
			} else {
				if (write != read) {
					trail[write] = lit;
				}
				write++;
			}
		}
		// Zero the now-unused tail slots so stale literals don't linger past trailSize.
		for (int k = write; k < trailSize; k++) {
			trail[k] = 0;
		}
		trailSize = write;
		nextPositionInTrail -= decreasesBeforeNextPos;
		newAssignmentsIterator -= decreasesBeforeNewAsg;
		if (decreasesBeforeDl != null) {
			for (int dl = 1; dl < dlCount; dl++) {
				if (decreasesBeforeDl[dl] > 0) {
					trailIndicesOfDecisionLevels.set(dl, trailIndicesOfDecisionLevels.get(dl) - decreasesBeforeDl[dl]);
				}
			}
		}
		didChange = true;
	}

	@Override
	public int getMBTCount() {
		return mbtCount;
	}

	@Override
	public ConflictCause choose(int atom, ThriceTruth value) {
		if (checksEnabled) {
			runInternalChecks();
		}
		trailIndicesOfDecisionLevels.add(trailSize);
		return assign(atom, value, null);
	}

	@Override
	public ConflictCause assign(int atom, ThriceTruth value, Antecedent impliedBy) {
		ConflictCause conflictCause = assignWithTrail(atom, value, impliedBy);
		if (conflictCause != null && LOGGER.isDebugEnabled()) {
			LOGGER.debug("Assign is conflicting: atom: {}, value: {}, impliedBy: {}.", atom, value, impliedBy);
		}
		return conflictCause;
	}

	@Override
	public ConflictCause assign(int atom, ThriceTruth value, Antecedent impliedBy, int decisionLevel) {
		ConflictCause conflictCause = assign(atom, value, impliedBy);
		if (conflictCause == null && decisionLevel < getDecisionLevel()) {
			outOfOrderLiterals.add(new OutOfOrderLiteral(atom, value, decisionLevel, impliedBy));
			if (highestDecisionLevelContainingOutOfOrderLiterals < getDecisionLevel()) {
				highestDecisionLevelContainingOutOfOrderLiterals = getDecisionLevel();
			}
		}
		return conflictCause;
	}

	/** The full (non-shallow) antecedent of a level-0 assignment; null for none and for the closing step. */
	private Antecedent instantiateAtLevelZero(int atom, ThriceTruth value, Antecedent antecedent) {
		if (antecedent == null || antecedent == CLOSING_INDICATOR_ANTECEDENT) {
			return null;
		}
		if (antecedent instanceof ShallowAntecedent) {
			return ((ShallowAntecedent) antecedent).instantiateAntecedent(atomToLiteral(atom, !value.toBoolean()));
		}
		return antecedent;
	}

	/**
	 * @return whether the given antecedent makes a level-0 assignment of {@code atom} shot-local: it is a transient
	 *         nogood, the closing step, or one of its other literals is itself tainted at level 0. A shallow (binary)
	 *         antecedent is not instantiated: this runs for every level-0 assignment, including every replay of an
	 *         out-of-order one, and instantiation looks up dependency sets that are not needed here.
	 */
	private boolean restsOnTransient(int atom, ThriceTruth value, Antecedent antecedent) {
		if (antecedent == null) {
			return false;
		}
		if (antecedent == CLOSING_INDICATOR_ANTECEDENT) {
			return true;
		}
		if (antecedent instanceof ShallowAntecedent) {
			final ShallowAntecedent shallow = (ShallowAntecedent) antecedent;
			final int reasonAtom = atomOf(shallow.getReasonLiteral());
			return reasonAtom != atom && taintedAtLevelZero[reasonAtom]
					|| shallow.impliesFromTransient(atomToLiteral(atom, !value.toBoolean()));
		}
		if (antecedent.fromTransient()) {
			return true;
		}
		for (int literal : antecedent.getReasonLiterals()) {
			int reasonAtom = atomOf(literal);
			if (reasonAtom != atom && taintedAtLevelZero[reasonAtom]) {
				return true;
			}
		}
		return false;
	}

	private void forgetLevelZeroDeps(int atom) {
		stampFirst[atom] = 0;
		stampTrue[atom] = 0;
		trueAntecedentAtZero[atom] = null;
		depsFirst[atom] = null;
		depsTrue[atom] = null;
	}

	/** The full antecedent of one level-0 entry of {@code atom} (second = its TRUE upgrade); null if none. */
	private Antecedent entryAntecedent(int atom, boolean second) {
		if (second) {
			return stampTrue[atom] == 0 ? null : instantiateAtLevelZero(atom, TRUE, trueAntecedentAtZero[atom]);
		}
		if (stampFirst[atom] == 0 || getWeakDecisionLevel(atom) != 0) {
			return null;	// not assigned, or first assigned above level 0 (no level-0 derivation to rely on)
		}
		return instantiateAtLevelZero(atom, getTruth(atom), impliedBy[atom]);
	}

	/**
	 * Selective retention: the units the level-0 entry of {@code atom} (second = its TRUE upgrade) relies on: the
	 * entry's own contribution (ownDeps) and, for every other reason literal, the sets of that atom's entries made
	 * before this one. Memoized; computed with an explicit stack (level-0 derivation chains can be millions long).
	 */
	private java.util.BitSet entryDeps(int atom, boolean second) {
		java.util.BitSet memo = second ? depsTrue[atom] : depsFirst[atom];
		if (memo != null) {
			return memo;
		}
		final ArrayDeque<Long> stack = new ArrayDeque<>();
		stack.push(((long) atom << 1) | (second ? 1 : 0));
		while (!stack.isEmpty()) {
			final long node = stack.peek();
			final int a = (int) (node >>> 1);
			final boolean sec = (node & 1) != 0;
			if ((sec ? depsTrue[a] : depsFirst[a]) != null) {
				stack.pop();
				continue;
			}
			final Antecedent full = entryAntecedent(a, sec);
			if (full == null) {
				setEntryDeps(a, sec, EMPTY_DEPS);
				stack.pop();
				continue;
			}
			final long stamp = sec ? stampTrue[a] : stampFirst[a];
			// First pass: push every earlier entry of a reason atom that is not computed yet.
			boolean ready = true;
			for (int literal : full.getReasonLiterals()) {
				final int r = atomOf(literal);
				if (r == a) {
					continue;
				}
				if (stampFirst[r] == 0 || stampFirst[r] >= stamp) {
					// A level-0 antecedent's reasons are assigned before it and stay assigned (unassignment at level 0
					// removes closed prefix sets only); anything else would lose dependencies silently.
					throw oops("Level-0 reason atom " + r + " of atom " + a + " has no earlier entry");
				}
				if (depsFirst[r] == null) {
					stack.push((long) r << 1);
					ready = false;
				}
				if (stampTrue[r] != 0 && stampTrue[r] < stamp && depsTrue[r] == null) {
					stack.push(((long) r << 1) | 1);
					ready = false;
				}
			}
			if (!ready) {
				continue;
			}
			// Second pass: all inputs are memoized.
			java.util.BitSet deps = ownDeps(a, full);
			for (int literal : full.getReasonLiterals()) {
				final int r = atomOf(literal);
				if (r == a) {
					continue;
				}
				deps = RetractionDeps.union(deps, depsFirst[r]);
				if (stampTrue[r] != 0 && stampTrue[r] < stamp) {
					deps = RetractionDeps.union(deps, depsTrue[r]);
				}
			}
			setEntryDeps(a, sec, deps == null ? EMPTY_DEPS : deps);
			stack.pop();
		}
		return second ? depsTrue[atom] : depsFirst[atom];
	}

	private void setEntryDeps(int atom, boolean second, java.util.BitSet deps) {
		if (second) {
			depsTrue[atom] = deps;
		} else {
			depsFirst[atom] = deps;
		}
	}

	/**
	 * EXPERIMENT (selective retention): what resolving {@code atom} away through {@code fullAntecedent} relies on
	 * by itself: the antecedent's own set if it is learned, plus the atom if the antecedent is a unit nogood (then
	 * it may be a fact's unit, which is not part of the retraction-invariant nogoods).
	 */
	public java.util.BitSet ownDeps(int atom, Antecedent fullAntecedent) {
		java.util.BitSet deps = fullAntecedent.retractionDeps();
		boolean unit = true;
		for (int literal : fullAntecedent.getReasonLiterals()) {
			if (atomOf(literal) != atom) {
				unit = false;
				break;
			}
		}
		return unit ? RetractionDeps.with(deps, RetractionDeps.factBit(atom)) : deps;
	}

	/** EXPERIMENT (selective retention): units the level-0 assignment of the atom relies on (null = none). */
	public java.util.BitSet getDepsAtLevelZero(int atom) {
		if (!RetractionDeps.TRACK || values[atom] == 0) {
			return null;
		}
		java.util.BitSet deps = entryDeps(atom, false);
		if (stampTrue[atom] != 0) {
			deps = RetractionDeps.union(deps, entryDeps(atom, true));
		}
		return deps == null || deps.isEmpty() ? null : deps;
	}

	/**
	 * @return whether the atom's decision-level-0 truth value depends, transitively, on a transient nogood. Only
	 *         meaningful for atoms whose weak decision level is 0.
	 */
	public boolean isTaintedAtLevelZero(int atom) {
		return taintedAtLevelZero[atom];
	}

	private boolean assignmentsConsistent(ThriceTruth oldTruth, ThriceTruth value) {
		return oldTruth == null || oldTruth.toBoolean() == value.toBoolean();
	}

	private ConflictCause assignWithTrail(int atom, ThriceTruth value, Antecedent impliedBy) {
		if (!isAtom(atom)) {
			throw new IllegalArgumentException("not an atom");
		}
		if (value == null) {
			throw new IllegalArgumentException("value must not be null");
		}
		if (LOGGER.isTraceEnabled()) {
			LOGGER.trace("Recording assignment {}={}@{} impliedBy: {}", atom, value, getDecisionLevel(), impliedBy);
			if (impliedBy != null) {
				Antecedent fullAntecedent = impliedBy;
				if (impliedBy instanceof ShallowAntecedent) {
					fullAntecedent = ((ShallowAntecedent) impliedBy).instantiateAntecedent(atomToLiteral(atom, value.toBoolean()));
				}
				for (Integer literal : fullAntecedent.getReasonLiterals()) {
					LOGGER.trace("impliedBy literal assignment: {}={}.", atomOf(literal), get(atomOf(literal)));
				}
			}
		}

		// If the atom currently is not assigned, simply record the assignment.
		final ThriceTruth currentTruth = getTruth(atom);
		if (currentTruth == null) {
			trail[trailSize++] = atomToLiteral(atom, value.toBoolean());
			values[atom] = (getDecisionLevel() << 2) | translateTruth(value);
			this.impliedBy[atom] = impliedBy;
			if (getDecisionLevel() == 0) {
				taintedAtLevelZero[atom] = restsOnTransient(atom, value, impliedBy);
				recordLevelZeroEntry(false);
			} else {
				taintedAtLevelZero[atom] = false;
			}
			if (RetractionDeps.TRACK) {
				forgetLevelZeroDeps(atom);
				stampFirst[atom] = nextStamp++;
			}
			// Adjust MBT counter.
			if (value == MBT) {
				mbtCount++;
			}
			if (value == TRUE) {
				strongDecisionLevels[atom] = getDecisionLevel();
			}
			informCallback(atom);
			didChange = true;
			return null;
		}

		// Nothing to do if the new value is the same as the current one (or current is TRUE and new is MBT).
		if (value == currentTruth || value == MBT && currentTruth == TRUE) {
			return null;
		}

		// Check if the new assignments contradicts the current one.
		if (!assignmentsConsistent(currentTruth, value)) {
			// Assignments are inconsistent, prepare the reason.
			// Due to the conflict, the impliedBy NoGood is not the recorded one but the one this method is invoked with.stems from this assignment.
			if (impliedBy instanceof ShallowAntecedent) {
				// Instantiate Antecedent in case it is a shallow one for binary nogoods.
				return new ConflictCause(((ShallowAntecedent) impliedBy).instantiateAntecedent(atomToLiteral(atom, !value.toBoolean())));
			}
			return new ConflictCause(impliedBy);
		}
		if (value == TRUE && currentTruth != MBT) {
			throw oops("Assigning TRUE without assigning MBT before.");
		}

		// Previous assignment exists, and the new one is consistent with it.
		// There is nothing to do except if MBT becomes TRUE.
		if (currentTruth == MBT && value == TRUE) {
			// Record new truth value but keep weak decision level unchanged.
			trail[trailSize++] = atomToLiteral(atom, true);
			values[atom] = (getWeakDecisionLevel(atom) << 2) | translateTruth(TRUE);
			// Record strong decision level.
			strongDecisionLevels[atom] = getDecisionLevel();
			if (getDecisionLevel() == 0) {
				recordLevelZeroEntry(true);
				if (restsOnTransient(atom, value, impliedBy)) {
					taintedAtLevelZero[atom] = true;
				}
				if (RetractionDeps.TRACK) {
					// Both the MBT and the TRUE derivation may be relied on later; getDepsAtLevelZero unions them.
					trueAntecedentAtZero[atom] = impliedBy;
					stampTrue[atom] = nextStamp++;
					depsTrue[atom] = null;
				}
			}
			// Adjust MBT counter.
			mbtCount--;
			informCallback(atom);
			didChange = true;
			return null;
		}
		throw oops("Assignment conditions are not covered.");
	}

	private ThriceTruth translateTruth(int value) {
		switch (value & 0x3) {
			case 0:
				return null;
			case 1:
				return FALSE;
			case 2:
				return MBT;
			case 3:
				return TRUE;
			default:
				throw oops("Unknown truth value.");
		}
	}

	private int translateTruth(ThriceTruth value) {
		if (value == null) {
			return 0;
		}
		switch (value) {
			case FALSE:
				return 1;
			case MBT:
				return 2;
			case TRUE:
				return 3;
		}
		throw oops("Unknown truth value.");
	}

	@Override
	public ThriceTruth getTruth(int atom) {
		return translateTruth(values[atom]);
	}

	@Override
	public int getWeakDecisionLevel(int atom) {
		return values[atom] >> 2;
	}

	@Override
	public int getStrongDecisionLevel(int atom) {
		return getTruth(atom) == FALSE ? getWeakDecisionLevel(atom) : strongDecisionLevels[atom];
	}

	@Override
	public Antecedent getImpliedBy(int atom) {
		Antecedent antecedent = impliedBy[atom];
		// Check if the Antecedent is a shallow one from binary nogoods, in this case instantiate it to a full Antecedent.
		if (antecedent instanceof ShallowAntecedent) {
			return ((ShallowAntecedent) antecedent).instantiateAntecedent(atomToLiteral(atom, !getTruth(atom).toBoolean()));
		}
		return antecedent;
	}

	@Override
	public Set<Integer> getTrueAssignments() {
		Set<Integer> result = new HashSet<>();
		for (int i = 0; i < values.length; i++) {
			if (getTruth(i) == TRUE) {
				result.add(i);
			}
		}
		return result;
	}

	@Override
	public Entry get(int atom) {
		if (values[atom] == 0) {
			return null;
		}
		if (strongDecisionLevels[atom] == -1) {
			return new Entry(getTruth(atom), atom, getWeakDecisionLevel(atom), getImpliedBy(atom));
		} else {
			return new Entry(getTruth(atom), atom, strongDecisionLevels[atom], getImpliedBy(atom), getWeakDecisionLevel(atom));
		}
	}

	private void runInternalChecks() {
		// Ensure that incrementally updated values agree with actual values.
		LOGGER.trace("Checking assignment.");
		// Check that MBT counter is correct.
		if (getMBTCount() != getMBTAssignedAtoms().size()) {
			throw oops("MBT counter and amount of actually MBT-assigned atoms disagree");
		} else {
			LOGGER.trace("MBT count agrees with amount of MBT-assigned atoms.");
		}
		// Check that out of order literals are actually assigned.
		for (OutOfOrderLiteral outOfOrderLiteral : outOfOrderLiterals) {
			if (outOfOrderLiteral.decisionLevel <= getDecisionLevel()) {
				ThriceTruth atomTruth = getTruth(outOfOrderLiteral.atom);
				if (outOfOrderLiteral.value == atomTruth || outOfOrderLiteral.value == MBT && atomTruth == TRUE) {
					continue;
				}
				throw oops("Out-of-order assigned literal is not in current assignment.");
			}
		}
		LOGGER.trace("Checking assignment: all good.");
	}

	/**
	 * Debug helper collecting all atoms that are assigned MBT.
	 * @return a list of all atomIds that are assigned MBT (and not TRUE).
	 */
	private List<Integer> getMBTAssignedAtoms() {
		List<Integer> ret = new ArrayList<>();
		for (int i = 0; i < values.length; i++) {
			if (getTruth(i) == MBT) {
				ret.add(i);
			}
		}
		return ret;
	}

	@Override
	public boolean closeUnassignedAtoms() {
		boolean didAssign = false;
		for (int i = 1; i <= atomStore.getMaxAtomId(); i++) {
			if (!isAssigned(i)) {
				assign(i, FALSE, CLOSING_INDICATOR_ANTECEDENT);
				didAssign = true;
			}
		}
		return didAssign;
	}

	@Override
	public boolean didChange() {
		boolean oldDidChange = didChange;
		didChange = false;
		return oldDidChange;
	}

	@Override
	public void growForMaxAtomId() {
		int maxAtomId = atomStore.getMaxAtomId();
		// Grow arrays only if needed.
		if (values.length > maxAtomId) {
			return;
		}
		// Grow by 1.5 current size, except if bigger array is required due to maxAtomId.
		int newCapacity = arrayGrowthSize(values.length);
		if (newCapacity < maxAtomId + 1) {
			newCapacity = maxAtomId + 1;
		}
		values = Arrays.copyOf(values, newCapacity);
		int oldLength = strongDecisionLevels.length;
		strongDecisionLevels = Arrays.copyOf(strongDecisionLevels, newCapacity);
		Arrays.fill(strongDecisionLevels, oldLength, strongDecisionLevels.length, -1);
		impliedBy = Arrays.copyOf(impliedBy, newCapacity);
		callbackUponChange = Arrays.copyOf(callbackUponChange, newCapacity);
		taintedAtLevelZero = Arrays.copyOf(taintedAtLevelZero, newCapacity);
		if (RetractionDeps.TRACK) {
			stampFirst = Arrays.copyOf(stampFirst, newCapacity);
			stampTrue = Arrays.copyOf(stampTrue, newCapacity);
			trueAntecedentAtZero = Arrays.copyOf(trueAntecedentAtZero, newCapacity);
			depsFirst = Arrays.copyOf(depsFirst, newCapacity);
			depsTrue = Arrays.copyOf(depsTrue, newCapacity);
		}
		propagatedWhenAssigned = Arrays.copyOf(propagatedWhenAssigned, newCapacity * 2);
		addsWhenAssigned = Arrays.copyOf(addsWhenAssigned, newCapacity * 2);
		entryIsUpgrade = Arrays.copyOf(entryIsUpgrade, newCapacity * 2);
		trail = Arrays.copyOf(trail, newCapacity * 2);	// Trail has at most 2 assignments (MBT+TRUE) for each atom.
	}

	public int getNumberOfAssignedAtoms() {
		int n = 0;
		for (int value : values) {
			if (translateTruth(value) != null) {
				n++;
			}
		}
		return n;
	}

	@Override
	public int getNumberOfAtomsAssignedSinceLastDecision() {
		Set<Integer> newlyAssignedAtoms = new HashSet<>();
		int trailIndex = trailIndicesOfDecisionLevels.get(getDecisionLevel());
		for (; trailIndex < trailSize; trailIndex++) {
			newlyAssignedAtoms.add(atomOf(trail[trailIndex]));
		}
		return newlyAssignedAtoms.size();
	}

	@Override
	public int getDecisionLevel() {
		return trailIndicesOfDecisionLevels.size() - 1;
	}

	@Override
	public String toString() {
		StringBuilder sb = new StringBuilder("[");
		boolean isFirst = true;
		for (int i = 0; i < values.length; i++) {
			ThriceTruth atomTruth = getTruth(i);
			if (atomTruth == null) {
				continue;
			}
			if (!isFirst) {
				sb.append(", ");
			}
			isFirst = false;
			sb.append(atomTruth);
			sb.append("_");
			if (atomStore != null) {
				sb.append(atomStore.atomToString(i));
			} else {
				sb.append(i);
			}
			sb.append("@");
			sb.append(getWeakDecisionLevel(i));
		}
		sb.append("]");
		return sb.toString();
	}

	@Override
	public AssignmentIterator getNewPositiveAssignmentsIterator() {
		return new AssignmentIterator();
	}

	@Override
	public void rewindNewAssignmentsPointer() {
		// Experiment: make every currently-assigned atom count as "new" again, so the next
		// getNewPositiveAssignmentsIterator re-reports all positive atoms to the grounder.
		newAssignmentsIterator = 0;
	}

	@Override
	public void setChecksEnabled(boolean checksEnabled) {
		this.checksEnabled = checksEnabled;
	}

	private class AssignmentIterator implements IntIterator {

		private void advanceCursorToNextPositiveAssignment() {
			while (newAssignmentsIterator < trailSize) {
				ThriceTruth truth = getTruth(atomOf(trail[newAssignmentsIterator]));
				if (truth != null && truth.toBoolean()) {
					return;
				}
				newAssignmentsIterator++;
			}
		}

		@Override
		public boolean hasNext() {
			advanceCursorToNextPositiveAssignment();
			return newAssignmentsIterator < trailSize;
		}

		@Override
		public int next() {
			return atomOf(trail[newAssignmentsIterator++]);

		}
	}

	private static class OutOfOrderLiteral {
		final int atom;
		final ThriceTruth value;
		final int decisionLevel;
		final Antecedent impliedBy;

		private OutOfOrderLiteral(int atom, ThriceTruth value, int decisionLevel, Antecedent impliedBy) {
			this.atom = atom;
			this.decisionLevel = decisionLevel;
			this.impliedBy = impliedBy;
			this.value = value;
		}

		@Override
		public String toString() {
			return atom + "=" + value + "@" + decisionLevel + " implied by " + impliedBy;
		}
	}

	private class TrailPollable implements Pollable {

		@Override
		public int peek() {
			return atomOf(trail[nextPositionInTrail]);
		}

		@Override
		public int remove() {
			int current = peek();
			nextPositionInTrail++;
			return current;
		}

		@Override
		public boolean isEmpty() {
			return nextPositionInTrail >= trailSize;
		}
	}

	/** TEMP experiment (vivification): current trail length and trail literal access. */
	public int getTrailSize() {
		return trailSize;
	}

	public int getTrailLiteral(int position) {
		return trail[position];
	}

	public TrailBackwardsWalker getTrailBackwardsWalker() {
		return new TrailBackwardsWalker();
	}

	public class TrailBackwardsWalker {

		int trailPos;

		TrailBackwardsWalker() {
			trailPos = trailSize;
		}

		public int getNextLowerLiteral() {
			return trail[--trailPos];
		}

		@Override
		public String toString() {
			StringBuilder sb = new StringBuilder("[");
			for (int i = 0; i < trailSize; i++) {
				int literalOnTrail = trail[i];
				sb.append(isPositive(literalOnTrail) ? "+" + atomOf(literalOnTrail) : "-" + atomOf(literalOnTrail));
				sb.append("@");
				sb.append(TrailAssignment.this.getWeakDecisionLevel(atomOf(literalOnTrail)));
				sb.append(", ");
			}
			sb.append("]");
			return sb.toString();
		}
	}

	private static final class Entry implements Assignment.Entry {
		private final ThriceTruth value;
		private final int decisionLevel;
		private final int previousDecisionLevel;
		private final Antecedent impliedBy;
		private final int atom;

		Entry(ThriceTruth value, int atom, int decisionLevel, Antecedent noGood) {
			this(value, atom, decisionLevel, noGood, -1);
		}

		Entry(ThriceTruth value, int atom, int decisionLevel, Antecedent impliedBy, int previousDecisionLevel) {
			this.value = value;
			this.decisionLevel = decisionLevel;
			this.impliedBy = impliedBy;
			this.previousDecisionLevel = previousDecisionLevel;
			this.atom = atom;
			if (previousDecisionLevel != -1 && value != TRUE) {
				throw oops("Assignment.Entry instantiated with previous entry set and truth values other than TRUE now and MBT previous");
			}
		}

		@Override
		public ThriceTruth getTruth() {
			return value;
		}

		@Override
		public int getDecisionLevel() {
			return decisionLevel;
		}

		@Override
		public boolean hasPreviousMBT() {
			return previousDecisionLevel != -1;
		}

		@Override
		public int getMBTDecisionLevel() {
			return previousDecisionLevel;
		}

		@Override
		public Antecedent getImpliedBy() {
			return impliedBy;
		}

		@Override
		public int getAtom() {
			return atom;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (o == null || getClass() != o.getClass()) {
				return false;
			}

			Entry entry = (Entry) o;

			return atom == entry.atom;
		}

		@Override
		public int hashCode() {
			return atom;
		}

		@Override
		public String toString() {
			return atom + "=" + value.toString() + "(DL" + decisionLevel + ")"
				+ (hasPreviousMBT() ? "MBT(DL" + getMBTDecisionLevel() + ")" : "");
		}
	}
}
