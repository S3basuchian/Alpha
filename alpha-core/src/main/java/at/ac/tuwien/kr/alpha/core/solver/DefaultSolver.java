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

import static at.ac.tuwien.kr.alpha.commons.util.Util.oops;
import static at.ac.tuwien.kr.alpha.core.programs.atoms.Literals.atomOf;
import static at.ac.tuwien.kr.alpha.core.programs.atoms.Literals.isPositive;
import static at.ac.tuwien.kr.alpha.core.programs.atoms.Literals.atomToLiteral;
import static at.ac.tuwien.kr.alpha.core.programs.atoms.Literals.atomToNegatedLiteral;
import static at.ac.tuwien.kr.alpha.core.solver.NoGoodStore.LBD_NO_VALUE;
import static at.ac.tuwien.kr.alpha.core.solver.heuristics.BranchingHeuristic.DEFAULT_CHOICE_LITERAL;
import static at.ac.tuwien.kr.alpha.core.solver.learning.GroundConflictNoGoodLearner.ConflictAnalysisResult.UNSAT;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.Map;
import java.util.Map.Entry;
// ThriceTruth is in this package (at.ac.tuwien.kr.alpha.core.solver); no import needed.
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import at.ac.tuwien.kr.alpha.api.AnswerSet;
import at.ac.tuwien.kr.alpha.api.StatisticsReportingSolver;
import at.ac.tuwien.kr.alpha.api.config.SystemConfig;
import at.ac.tuwien.kr.alpha.api.grounder.Substitution;
import at.ac.tuwien.kr.alpha.api.programs.atoms.Atom;
import at.ac.tuwien.kr.alpha.api.programs.atoms.BasicAtom;
import at.ac.tuwien.kr.alpha.api.programs.atoms.ComparisonAtom;
import at.ac.tuwien.kr.alpha.api.programs.literals.Literal;
import at.ac.tuwien.kr.alpha.api.programs.terms.ConstantTerm;
import at.ac.tuwien.kr.alpha.core.common.AtomStore;
import at.ac.tuwien.kr.alpha.core.common.NoGood;
import at.ac.tuwien.kr.alpha.core.grounder.Grounder;
import at.ac.tuwien.kr.alpha.core.grounder.ProgramAnalyzingGrounder;
import at.ac.tuwien.kr.alpha.core.programs.atoms.RuleAtom;
import at.ac.tuwien.kr.alpha.core.programs.rules.CompiledRule;
import at.ac.tuwien.kr.alpha.core.solver.heuristics.BranchingHeuristic;
import at.ac.tuwien.kr.alpha.core.solver.heuristics.BranchingHeuristicFactory;
import at.ac.tuwien.kr.alpha.core.solver.heuristics.ChainedBranchingHeuristics;
import at.ac.tuwien.kr.alpha.core.solver.heuristics.HeuristicsConfiguration;
import at.ac.tuwien.kr.alpha.core.solver.heuristics.NaiveHeuristic;
import at.ac.tuwien.kr.alpha.core.solver.learning.GroundConflictNoGoodLearner;

/**
 * The new default solver employed in Alpha.
 *
 * Copyright (c) 2016-2021, the Alpha Team.
 */
public class DefaultSolver extends AbstractSolver implements StatisticsReportingSolver {
	private static final Logger LOGGER = LoggerFactory.getLogger(DefaultSolver.class);

	private final NoGoodStore store;
	private final ChoiceManager choiceManager;
	private final WritableAssignment assignment;
	private final GroundConflictNoGoodLearner learner;
	private final BranchingHeuristic branchingHeuristic;

	private int mbtAtFixpoint;
	private int conflictsAfterClosing;
	private final boolean disableJustifications;
	// Justification after closing is disabled; the case is not fully worked out yet.
	private final boolean disableJustificationAfterClosing = true;
	private final boolean disableNoGoodDeletion;

	private static class SearchState {
		boolean hasBeenInitialized;
		boolean isSearchSpaceCompletelyExplored;
		/**
		 * True if search reached fixpoint and all remaining unassigned atoms have been set to false.
		 */
		boolean afterAllAtomsAssigned;
	}
	private final SearchState searchState = new SearchState();

	/**
	 * Set to {@code true} when {@link #prepareForSubsequentAnswerSet()} added an enumeration nogood to the
	 * store. The between-shot reset ({@link #resetInPlace}) purges all transient nogoods unconditionally and
	 * clears this flag; it is kept for its diagnostic value.
	 */
	private boolean enumerationUsed;

	/**
	 * Program nogoods that were handed over by the grounder (or re-added after a conflict) but are not in the store
	 * because the shot ended in a decision-level-0 conflict first: the violated nogood itself and the rest of its
	 * batch. The grounder never emits them again, so a session that keeps this solver after an UNSAT shot must add
	 * them at the start of the next search ({@link #initializeSearch()}). Learned and transient nogoods are not
	 * kept: dropping a learned nogood is always sound, and transient ones would be purged at the shot boundary.
	 */
	private final LinkedHashMap<Integer, NoGood> deferredNoGoods = new LinkedHashMap<>();

	private void deferNoGood(int id, NoGood noGood) {
		if (noGood.getType() != NoGood.Type.LEARNT && noGood.getType() != NoGood.Type.TRANSIENT) {
			deferredNoGoods.put(id, noGood);
		}
	}

	private final PerformanceLog performanceLog;
	
	public DefaultSolver(AtomStore atomStore, Grounder grounder, NoGoodStore store, WritableAssignment assignment, Random random, SystemConfig config, HeuristicsConfiguration heuristicsConfiguration) {
		super(atomStore, grounder);

		this.assignment = assignment;
		this.store = store;
		this.choiceManager = new ChoiceManager(assignment, store);
		this.choiceManager.setChecksEnabled(config.isDebugInternalChecks());
		this.learner = new GroundConflictNoGoodLearner(assignment, atomStore);
		this.branchingHeuristic = chainFallbackHeuristic(grounder, assignment, random, heuristicsConfiguration);
		this.disableJustifications = config.isDisableJustificationSearch();
		this.disableNoGoodDeletion = config.isDisableNoGoodDeletion();
		this.performanceLog = new PerformanceLog(choiceManager, (TrailAssignment) assignment, 1000);
	}

	private BranchingHeuristic chainFallbackHeuristic(Grounder grounder, WritableAssignment assignment, Random random, HeuristicsConfiguration heuristicsConfiguration) {
		BranchingHeuristic branchingHeuristic = BranchingHeuristicFactory.getInstance(heuristicsConfiguration, grounder, assignment, choiceManager, random);
		if (branchingHeuristic instanceof NaiveHeuristic) {
			return branchingHeuristic;
		}
		if (branchingHeuristic instanceof ChainedBranchingHeuristics && ((ChainedBranchingHeuristics)branchingHeuristic).getLastElement() instanceof NaiveHeuristic) {
			return branchingHeuristic;
		}
		return ChainedBranchingHeuristics.chainOf(branchingHeuristic, new NaiveHeuristic(choiceManager));
	}

	@Override
	protected boolean tryAdvance(Consumer<? super AnswerSet> action) {
		if (!searchState.hasBeenInitialized) {
			initializeSearch();
		} else {
			prepareForSubsequentAnswerSet();
		}
		// Try all assignments until grounder reports no more NoGoods and all of them are satisfied
		while (true) {
			// Cooperative cancellation: if the solving thread has been interrupted (e.g. a caller-imposed
			// per-solve timeout), abort the search promptly instead of running unbounded. Inert under
			// normal (non-interrupted) solving, so it does not affect results or existing callers.
			if (Thread.currentThread().isInterrupted()) {
				throw new SolverAbortedException("Solving aborted: thread interrupted.");
			}
			performanceLog.writeIfTimeForLogging(LOGGER);
			if (CONFLICT_STATS && System.currentTimeMillis() >= dbgNextTick) { // TEMP diagnosis
				dbgNextTick = System.currentTimeMillis() + 5000;
				System.out.println("  TICK conflicts=" + dbgConflicts + " afterClosing=" + dbgAfterClosing + " closings=" + dbgClosings + " restarts=" + dbgRestarts + " mbt=" + dbgMbtBacktracks
						+ " dl=" + assignment.getDecisionLevel()
						+ " atoms=" + atomStore.getMaxAtomId() + " choices=" + choiceManager.getChoices());
			}
			if (searchState.isSearchSpaceCompletelyExplored) {
				LOGGER.debug("Search space has been fully explored, there are no more answer-sets.");
				printConflictStats("exhausted");
				logStats();
				return false;
			}
			ConflictCause conflictCause = propagate();
			if (conflictCause != null) {
				LOGGER.debug("Conflict encountered, analyzing conflict.");
				learnFromConflict(conflictCause);
				// Luby restarts, only in shots that start with a stored answer set of an earlier shot (AlphaInc
				// sessions after their first shot); plain Alpha and rebuilt sessions never restart.
				if (!NO_RESTARTS && assignment instanceof TrailAssignment && (RESTART_ALWAYS || ((TrailAssignment) assignment).hasPreviousShotModel())
						&& ++conflictsSinceRestart >= luby(restartIndex) * (long) RESTART_UNIT
						&& !searchState.isSearchSpaceCompletelyExplored && assignment.getDecisionLevel() > 0) {
					dbgRestarts++;
					conflictsSinceRestart = 0;
					restartIndex++;
					choiceManager.backjump(0);
					((TrailAssignment) assignment).restartOccurred();
				}
			} else if (assignment.didChange()) {
				LOGGER.debug("Updating grounder with new assignments and (potentially) obtaining new NoGoods.");
				grounder.updateAssignment(assignment.getNewPositiveAssignmentsIterator());
				getNoGoodsFromGrounderAndIngest();
			} else if (choose()) {
				LOGGER.debug("Did choice.");
			} else if (close()) {
				LOGGER.debug("Closed unassigned known atoms (assigning FALSE).");
			} else if (assignment.getMBTCount() == 0) {
				provideAnswerSet(action);
				return true;
			} else {
				backtrackFromMBTsRemaining();
			}
		}
	}

	private void initializeSearch() {
		// Initially, get NoGoods from grounder.
		performanceLog.initialize();
		if (!deferredNoGoods.isEmpty()) {
			// Nogoods left out of the store by the previous shot's level-0 conflict (see deferredNoGoods). They are
			// ingested in ONE batch with this shot's first grounder output: if the batch conflicts at level 0 again,
			// ingest defers everything it did not store, so nothing the grounder hands over in this shot is lost.
			Map<Integer, NoGood> batch = new LinkedHashMap<>(deferredNoGoods);
			deferredNoGoods.clear();
			batch.putAll(grounder.getNoGoods(assignment));
			if (!ingest(batch)) {
				searchState.isSearchSpaceCompletelyExplored = true;
			}
			searchState.hasBeenInitialized = true;
			return;
		}
		getNoGoodsFromGrounderAndIngest();
		searchState.hasBeenInitialized = true;
		if (VIVIFY && !searchState.isSearchSpaceCompletelyExplored && assignment instanceof TrailAssignment
				&& ((TrailAssignment) assignment).hasPreviousShotModel() && store instanceof NoGoodStoreAlphaRoaming) {
			vivifyLearnedNoGoods();
		}
	}

	/** TEMP experiment -Dalpha.test.vivify=true: strengthen the kept learned nogoods at the start of a shot. */
	private static final boolean VIVIFY = Boolean.getBoolean("alpha.test.vivify");
	/** Budget of probe decisions per shot. */
	private static final int VIVIFY_BUDGET = Integer.getInteger("alpha.test.vivifyBudget", 50000);
	/** TEMP bisection: which strengthening rules are on (z = drop level-0 true, t = drop implied true, f = implied false, c = conflict). */
	private static final String VIVIFY_RULES = System.getProperty("alpha.test.vivifyRules", "ztfc");
	private static final boolean VIVIFY_TRACE = Boolean.getBoolean("alpha.debug.vivifyTrace");
	private final StringBuilder vivTrace = new StringBuilder();

	private String reasonString(Antecedent a) {
		StringBuilder b = new StringBuilder("{");
		for (int l : a.getReasonLiterals()) {
			b.append(atomStore.literalToString(l)).append(' ');
		}
		return b.append('}').toString();
	}
	private long statVivProbed;
	private long statVivShortened;
	private long statVivLitsRemoved;
	private long statVivSkippedTaint;

	/**
	 * Vivification (Piette et al. 2008; CaDiCaL/clasp inprocessing) of the multi-ary learned nogoods at decision
	 * level 0 of a new shot. For nogood {l1..ln}: assign l1, l2, ... true one decision level each and propagate.
	 * A conflict after li gives {l1..li}; a later literal already true is dropped; a later literal already false
	 * gives {l1..li, lj}. The strengthened nogood relies on every nogood that propagated during the probe, so its
	 * retraction deps are the union over all of them (a superset of the real derivation; sound, maybe less
	 * retained). A probe that touches a transient or level-0-tainted nogood is abandoned.
	 */
	private void vivifyLearnedNoGoods() {
		if (assignment.getDecisionLevel() != 0 || store.propagate() != null) {
			return;
		}
		final NoGoodStoreAlphaRoaming roaming = (NoGoodStoreAlphaRoaming) store;
		final TrailAssignment trail = (TrailAssignment) assignment;
		final boolean trackDeps = RetractionDeps.TRACK;
		int budget = VIVIFY_BUDGET;
		for (WatchedNoGood wng : roaming.learnedWatchedSnapshot()) {
			if (budget <= 0) {
				break;
			}
			final int n = wng.size();
			if (n < 3) {
				continue;
			}
			statVivProbed++;
			vivTrace.setLength(0);
			final int start = trail.getTrailSize();
			// Copy first: propagation moves the watches and thereby reorders the WatchedNoGood's literal array.
			final int[] lits = new int[n];
			for (int i = 0; i < n; i++) {
				lits[i] = wng.getLiteral(i);
			}
			final int[] kept = new int[n];
			int k = 0;
			boolean taint = false;
			boolean done = false;
			boolean changed = false;
			ConflictCause conflict = null;
			java.util.BitSet zeroDeps = null;
			for (int i = 0; i < n && !done; i++) {
				final int lit = lits[i];
				final int atom = atomOf(lit);
				final ThriceTruth truth = assignment.getTruth(atom);
				if (truth != null) {
					final boolean holds = truth.toBoolean() == isPositive(lit);
					if (assignment.getWeakDecisionLevel(atom) == 0) {
						if (!holds) {
							// Satisfied at level 0: the nogood is inactive in this shot, leave it alone.
							k = -1;
							done = true;
							break;
						}
						if (trail.isTaintedAtLevelZero(atom)) {
							taint = true;
							done = true;
							break;
						}
						if (trackDeps) {
							zeroDeps = RetractionDeps.union(zeroDeps, trail.getDepsAtLevelZero(atom));
						}
						if (VIVIFY_RULES.indexOf('z') < 0) {
							taint = true;
							done = true;
							break;
						}
						changed = true;	// a level-0 true literal is dropped
						continue;
					}
					if (holds) {
						if (VIVIFY_RULES.indexOf('t') < 0) {
							taint = true;
							done = true;
							break;
						}
						changed = true;	// implied true by the earlier literals: drop it
						if (VIVIFY_TRACE) {
							Antecedent why = assignment.getImpliedBy(atom);
							vivTrace.append("  drop ").append(atomStore.literalToString(lit)).append(" truth=").append(truth)
									.append("@").append(assignment.getWeakDecisionLevel(atom)).append(" by ")
									.append(why == null ? "DECISION?" : reasonString(why)).append('\n');
						}
						continue;
					}
					if (VIVIFY_RULES.indexOf('f') < 0) {
						taint = true;
						done = true;
						break;
					}
					// Implied false by the earlier literals: {kept.., lit} is implied.
					kept[k++] = lit;
					changed |= i < n - 1;
					done = true;
					break;
				}
				kept[k++] = lit;
				budget--;
				choiceManager.choose(new Choice(atom, isPositive(lit), false));
				conflict = store.propagate();
				if (conflict != null) {
					if (VIVIFY_RULES.indexOf('c') < 0) {
						taint = true;
					}
					changed |= i < n - 1;
					done = true;
				}
			}
			java.util.BitSet deps = trackDeps ? RetractionDeps.union(wng.retractionDeps(), zeroDeps) : null;
			if (!taint && changed && k > 0) {
				// Collect what the probe relied on: every implication on the trail since the probe started, and
				// the conflicting nogood.
				final int end = trail.getTrailSize();
				for (int pos = start; pos < end && !taint; pos++) {
					final int a = atomOf(trail.getTrailLiteral(pos));
					if (assignment.getWeakDecisionLevel(a) == 0) {
						taint |= trail.isTaintedAtLevelZero(a);
						if (trackDeps) {
							deps = RetractionDeps.union(deps, trail.getDepsAtLevelZero(a));
						}
						continue;
					}
					final Antecedent ante = assignment.getImpliedBy(a);
					if (ante == null) {
						continue;
					}
					taint |= ante.fromTransient();
					if (trackDeps) {
						deps = RetractionDeps.union(deps, trail.ownDeps(a, ante));
					}
					for (int r : ante.getReasonLiterals()) {
						final int b = atomOf(r);
						if (assignment.isAssigned(b) && assignment.getWeakDecisionLevel(b) == 0) {
							taint |= trail.isTaintedAtLevelZero(b);
							if (trackDeps) {
								deps = RetractionDeps.union(deps, trail.getDepsAtLevelZero(b));
							}
						}
					}
				}
				if (conflict != null && !taint) {
					final Antecedent ca = conflict.getAntecedent();
					if (ca == null) {
						taint = true;
					} else {
					taint |= ca.fromTransient();
					if (trackDeps) {
						deps = RetractionDeps.union(deps, ca.retractionDeps());
					}
					for (int r : ca.getReasonLiterals()) {
						final int b = atomOf(r);
						if (assignment.isAssigned(b) && assignment.getWeakDecisionLevel(b) == 0) {
							taint |= trail.isTaintedAtLevelZero(b);
							if (trackDeps) {
								deps = RetractionDeps.union(deps, trail.getDepsAtLevelZero(b));
							}
						}
					}
					}
				}
			}
			choiceManager.backjump(0);
			if (taint) {
				statVivSkippedTaint++;
				continue;
			}
			if (!changed || k <= 0 || k >= n) {
				continue;
			}
			final NoGood stronger = NoGood.learnt(java.util.Arrays.copyOf(kept, k));
			if (VIVIFY_TRACE && vivTrace.length() > 0) {
				System.err.println("VIVTRACE " + atomStore.noGoodToString(wng) + " ==> " + atomStore.noGoodToString(stronger) + "\n" + vivTrace);
			}
			stronger.setRetractionDeps(deps);
			statVivShortened++;
			statVivLitsRemoved += n - k;
			roaming.removeLearnedWatched(wng);
			if (!addAndBackjumpIfNecessary(grounder.register(stronger), stronger, k)) {
				searchState.isSearchSpaceCompletelyExplored = true;
				return;
			}
			if (assignment.getDecisionLevel() != 0) {
				choiceManager.backjump(0);
			}
			if (store.propagate() != null) {
				// A strengthened unit/binary nogood exposed a level-0 conflict: let the main loop handle it.
				return;
			}
		}
		if (Boolean.getBoolean("alpha.debug.vivifyLog")) {
			System.err.printf("VIVIFY probed=%d shortened=%d litsRemoved=%d skippedTaint=%d%n",
					statVivProbed, statVivShortened, statVivLitsRemoved, statVivSkippedTaint);
		}
	}

	/**
	 * Resets this solver for a fresh monotone (add-only) shot on the extended program state, keeping the live
	 * solver and its entire nogood store (structural nogoods and their watches are untouched — no re-ingest).
	 * The whole trail is cleared (T ← ∅), so every ordinary two-watched-literal watch is trivially valid; the
	 * previous shot's enumeration nogoods (and any foundedness-tainted resolvents, tagged TRANSIENT) are
	 * purged; the ordinary LEARNT nogoods are kept — they are classical resolvents, entailed by N_s ∪ N_l and
	 * monotone under add_F/add_C, so they stay sound across an add-only shot. The surviving fact/structural
	 * units are re-forced at dl 0 and VSIDS activity is reset. The caller passes every surviving unit nogood,
	 * since the full clear un-forced them all.
	 *
	 * <p>Retraction shots go through {@link #retractInPlace(Collection)}, which additionally drops <em>all</em>
	 * learned nogoods (any may be unsound in the reduced program).
	 */
	public void resetForNewShot(Collection<NoGood> survivingUnits) {
		resetInPlace(survivingUnits, false);
	}

	/**
	 * EXPERIMENT (closed-world retention): monotone reset that additionally drops the kept nogoods whose validity
	 * condition is broken by this shot's fact additions.
	 */
	public void resetForNewShot(Collection<NoGood> survivingUnits, java.util.BitSet brokenConditions) {
		this.retractedUnitAtoms = brokenConditions;
		try {
			resetInPlace(survivingUnits, brokenConditions != null && !brokenConditions.isEmpty());
		} finally {
			this.retractedUnitAtoms = null;
		}
	}

	/** DIAGNOSIS: learned nogoods as signed atom strings ("T atom" / "F atom"; internal atoms prefixed with '*'). */
	public java.util.List<String[]> diagnoseLearnedNoGoods() {
		java.util.List<String[]> out = new java.util.ArrayList<>();
		for (int[] lits : store.inspectLearnedLiterals()) {
			String[] s = new String[lits.length];
			for (int i = 0; i < lits.length; i++) {
				int atom = at.ac.tuwien.kr.alpha.core.programs.atoms.Literals.atomOf(lits[i]);
				at.ac.tuwien.kr.alpha.api.programs.atoms.Atom a = atomStore.get(atom);
				String name = (a.getPredicate().isSolverInternal() ? "*" : "") + a.toString();
				s[i] = (at.ac.tuwien.kr.alpha.core.programs.atoms.Literals.isPositive(lits[i]) ? "T " : "F ") + name;
			}
			out.add(s);
		}
		return out;
	}

	/** EXPERIMENT (constraint retraction): remove a retracted constraint's structural nogoods from the live store. */
	public void removeStructuralNoGoods(Collection<NoGood> noGoods) {
		structuralNoGoodsRemoved = true;
		deferredNoGoods.values().removeIf(noGoods::contains);
		store.removeStaticNoGoods(noGoods);
	}

	/**
	 * Resets this solver for a fresh shot after a fact retraction. As {@link #resetForNewShot(Collection)}, but
	 * additionally {@link NoGoodStore#dropAllLearnedNoGoods() drops all learned nogoods}: under retraction a
	 * previously-sound learned resolvent may no longer be entailed, so the conservative sound choice is to drop
	 * them all (no provenance needed). The caller has already pruned the grounder's cumulative unit nogoods; the
	 * surviving fact/structural units are passed in here.
	 */
	public void retractInPlace(Collection<NoGood> survivingUnits) {
		resetInPlace(survivingUnits, true);
	}

	/** EXPERIMENT (selective retention): atoms of the fact units retracted for the upcoming shot. */
	private java.util.BitSet retractedUnitAtoms;
	/** EXPERIMENT (selective retention): {shots with retraction, learned before, dependent, kept} totals. */
	public final long[] retentionStats = new long[4];

	/**
	 * EXPERIMENT (selective retention): as {@link #retractInPlace(Collection)}, but (in mode {@code selective})
	 * drops only the learned nogoods whose derivation relied on one of the retracted fact units.
	 */
	public void retractInPlace(Collection<NoGood> survivingUnits, java.util.BitSet retractedUnitAtoms) {
		this.retractedUnitAtoms = retractedUnitAtoms;
		try {
			resetInPlace(survivingUnits, true);
		} finally {
			this.retractedUnitAtoms = null;
		}
	}

	/**
	 * The single in-place reset shared by the monotone ({@link #resetForNewShot(Collection)}) and retraction
	 * ({@link #retractInPlace(Collection)}) shot boundaries. Backjump to dl 0; purge the previous shot's
	 * enumeration / foundedness-tainted (TRANSIENT-tagged) nogoods while the trail is still populated so their
	 * dl-0 propagations are undone; {@link WritableAssignment#clear() clear the whole trail} (T ← ∅), after
	 * which every kept watch is trivially valid; optionally drop all learned nogoods; re-register the choice
	 * callbacks that {@code clear()} wiped; {@link NoGoodStore#reassertUnits(Collection) re-force the surviving
	 * units} at dl 0; and reset VSIDS activity. No re-ingest of structural nogoods is needed.
	 *
	 * @param dropAllLearned drop every learned nogood (retraction); otherwise keep the sound LEARNT ones
	 */
	private void resetInPlace(Collection<NoGood> survivingUnits, boolean dropAllLearned) {
		// Deferred unit nogoods are not carried across the boundary: the caller passes every surviving unit,
		// which is re-forced below (and deferred again if it conflicts), while the unit of a fact retracted in
		// this boundary must disappear with it.
		deferredNoGoods.values().removeIf(noGood -> noGood.size() == 1);
		if (assignment.getDecisionLevel() > 0) {
			choiceManager.backjump(0);
		}
		// AlphaInc transient nogoods N_t (Algorithm 2 tagging & Lemma 3 of "Boosting ASP by Incremental Lazy
		// Grounding"): enumeration, completion and foundedness nogoods are NOT program-monotone, so they — and
		// every learned resolvent tainted through them (tagged TRANSIENT) — must not cross the shot boundary.
		// Detach the previous shot's enumeration nogoods (and any foundedness-tainted resolvents, tagged
		// TRANSIENT) while the trail is still populated so their dl-0 propagations are undone. Unconditional:
		// a purge with no enumeration nogoods present is a no-op.
		if (Boolean.getBoolean("alpha.session.retentionLog")) {
			int[] t = store.countTransientAndLearned();
			// Created-this-shot counts include nogoods that learned-nogood deletion already removed, so they do not
			// add up to the purged total.
			System.err.printf("TRANSIENT purged=%d | created this shot: justification=%d tainted-learned=%d enumeration=%d clean-learned=%d | learned in store=%d%n",
					t[0], statJustification, statTaintedLearned, statEnumeration, statCleanLearned, t[1]);
		}
		statJustification = 0;
		statTaintedLearned = 0;
		statEnumeration = 0;
		statCleanLearned = 0;
		store.purgeTransientNoGoods();
		enumerationUsed = false;
		// Level-0 trail reuse: keep the part of the level-0 trail that the next shot would re-derive anyway. Not after
		// an exhausted search (a level-0 conflict may have left propagation or ingestion incomplete), not when a rule is
		// retracted, and not when learned nogoods are dropped without looking at their dependencies.
		final boolean reuseTrail = TRAIL_REUSE && RetractionDeps.TRACK && !RetractionDeps.UNSOUND_KEEP_ALL && !structuralNoGoodsRemoved
				&& assignment instanceof TrailAssignment && searchState.hasBeenInitialized && !searchState.isSearchSpaceCompletelyExplored
				&& deferredNoGoods.isEmpty() && (!dropAllLearned || retractedUnitAtoms != null);
		structuralNoGoodsRemoved = false;
		if (reuseTrail) {
			final int before = ((TrailAssignment) assignment).getTrailSize();
			final int kept = ((TrailAssignment) assignment).keepLevelZeroPrefix(retractedUnitAtoms == null ? new java.util.BitSet() : retractedUnitAtoms);
			if (TRAIL_REUSE_LOG) {
				System.err.println("TRAIL kept " + kept + " of " + before);
			}
		} else {
		assignment.clear();   // T ← ∅ : every ordinary watch is trivially valid after a full clear
		}
		if (dropAllLearned) {
			if (RetractionDeps.TRACK && retractedUnitAtoms != null) {
				// alpha.test.unsound=keepall is deliberately UNSOUND (drops nothing); it checks that the fuzzer sees errors.
				final boolean keepAll = RetractionDeps.UNSOUND_KEEP_ALL;
				int[] counts = store.dropLearnedNoGoodsDependingOn(keepAll ? new java.util.BitSet() : retractedUnitAtoms,
						RetractionDeps.SELECTIVE || keepAll);
				retentionStats[0]++;
				retentionStats[1] += counts[0];
				retentionStats[2] += counts[1];
				retentionStats[3] += counts[0] - counts[1];
				if (RelearnCensus.ON) {
					System.err.println(RelearnCensus.summary());
				}
				if (Boolean.getBoolean("alpha.session.retentionLog")) {
					System.err.printf("RETENTION mode=%s retracted=%d learned=%d dependent=%d independent=%d%n",
							RetractionDeps.MODE, retractedUnitAtoms.cardinality(), counts[0], counts[1], counts[0] - counts[1]);
				}
			} else {
				store.dropAllLearnedNoGoods();
			}
		}
		if (KeepFilter.ON) {
			store.keepFilter(); // TEMP
		}
		if (reuseTrail) {
			choiceManager.resetKeepingAssignment();
		} else {
			choiceManager.reset();
		}
		for (NoGood conflictingUnit : store.reassertUnits(survivingUnits)) {
			deferNoGood(grounder.register(conflictingUnit), conflictingUnit);
		}
		// Kept learned units have no watches: without this they are inert after the clear (and get relearned).
		if (store instanceof NoGoodStoreAlphaRoaming) {
			((NoGoodStoreAlphaRoaming) store).reassertLearnedUnits();
		}
		branchingHeuristic.resetActivity();
		dbgTraceLeft = Integer.getInteger("alpha.debug.traceDecisions", 0); // TEMP
		if (assignment instanceof TrailAssignment) {
			((TrailAssignment) assignment).newShot();
		}
		searchState.hasBeenInitialized = false;
		searchState.isSearchSpaceCompletelyExplored = false;
		searchState.afterAllAtomsAssigned = false;
	}

	/** Level-0 trail reuse across shots; -Dalpha.session.trailReuse=false clears the whole trail instead. */
	private static final boolean TRAIL_REUSE = !"false".equals(System.getProperty("alpha.session.trailReuse"));
	private static final boolean TRAIL_REUSE_LOG = Boolean.getBoolean("alpha.debug.trailReuseLog");
	private boolean structuralNoGoodsRemoved;

	// DIAGNOSIS: per-shot counts of nogoods by origin.
	private int statJustification;
	private int statTaintedLearned;
	private int statEnumeration;
	private int statCleanLearned;

	private void prepareForSubsequentAnswerSet() {
		// We already found one Answer-Set and are requested to find another one. The dl-0 hot-start snapshot
		// was already captured when that first answer set was produced (see provideAnswerSet).
		enumerationUsed = true;
		searchState.afterAllAtomsAssigned = false;
		if (assignment.getDecisionLevel() == 0) {
			// Solver is at decision level 0 again after finding some answer-set
			searchState.isSearchSpaceCompletelyExplored = true;
			return;
		}
		// Create enumeration NoGood to avoid finding the same Answer-Set twice.
		final NoGood enumerationNoGood = choiceManager.computeEnumeration();
		final int backjumpLevel = assignment.minimumConflictLevel(enumerationNoGood);
		if (backjumpLevel == -1) {
			throw oops("Enumeration nogood is not violated");
		}
		if (backjumpLevel == 0) {
			// Search space exhausted (only happens if first choice is for TRUE at decision level 1 for an atom that was MBT at decision level 0 already).
			searchState.isSearchSpaceCompletelyExplored = true;
			return;
		}
		// Backjump instead of backtrackSlow, enumerationNoGood will invert last choice.
		choiceManager.backjump(backjumpLevel - 1);
		statEnumeration++;
		LOGGER.debug("Adding enumeration nogood: {}", enumerationNoGood);
		if (!addAndBackjumpIfNecessary(grounder.register(enumerationNoGood), enumerationNoGood, Integer.MAX_VALUE)) {
			searchState.isSearchSpaceCompletelyExplored = true;
		}
	}

	private void getNoGoodsFromGrounderAndIngest() {
		Map<Integer, NoGood> obtained = grounder.getNoGoods(assignment);
		if (!ingest(obtained)) {
			searchState.isSearchSpaceCompletelyExplored = true;
		}
	}

	private long dbgConflicts;
	private long dbgAfterClosing;
	private long dbgMbtBacktracks;
	/**
	 * Luby restart unit in conflicts. Restarts apply only in shots that start with a stored answer set of an
	 * earlier shot, whose truth values are then the preferred ones after every restart.
	 */
	private static final int RESTART_UNIT = 64;
	private long dbgRestarts;
	private long conflictsSinceRestart;
	private int restartIndex = 1;

	/** Luby sequence 1,1,2,1,1,2,4,... (1-based). */
	private static long luby(int i) {
		int k = 1;
		while ((1L << k) - 1 < i) {
			k++;
		}
		while (true) {
			if (i == (1L << k) - 1) {
				return 1L << (k - 1);
			}
			i -= (1 << (k - 1)) - 1;
			k = 1;
			while ((1L << k) - 1 < i) {
				k++;
			}
		}
	}

	private void learnFromConflict(ConflictCause conflictCause) {
		LOGGER.debug("Violating assignment is: {}", assignment);
		Antecedent conflictAntecedent = conflictCause.getAntecedent();
		NoGood violatedNoGood = new NoGood(conflictAntecedent.getReasonLiterals().clone());
		// TODO: The violatedNoGood should not be necessary here, but this requires major type changes in heuristics.
		branchingHeuristic.violatedNoGood(violatedNoGood);
		if (assignment instanceof TrailAssignment) {
			((TrailAssignment) assignment).conflictOccurred();
		}
		dbgConflicts++;
		if (searchState.afterAllAtomsAssigned) {
			dbgAfterClosing++;
			LOGGER.debug("Assignment is violated after all unassigned atoms have been assigned false.");
			conflictsAfterClosing++;
			if (!treatConflictAfterClosing(conflictAntecedent)) {
				searchState.isSearchSpaceCompletelyExplored = true;
			}
			searchState.afterAllAtomsAssigned = false;
		} else {
			if (!learnBackjumpAddFromConflict(conflictCause)) {
				searchState.isSearchSpaceCompletelyExplored = true;
			}
		}
	}

	private ConflictCause propagate() {
		LOGGER.trace("Doing propagation step.");
		ConflictCause conflictCause = store.propagate();
		LOGGER.trace("Assignment after propagation is: {}", assignment);
		if (!disableNoGoodDeletion && conflictCause == null) {
			// Run learned-NoGood deletion-strategy.
			store.cleanupLearnedNoGoods();
		}
		return conflictCause;
	}

	private void provideAnswerSet(Consumer<? super AnswerSet> action) {
		// NOTE: If we would do optimization, we would now have a guaranteed upper bound.
		AnswerSet as = translate(assignment.getTrueAssignments());
		printConflictStats("answer set");
		if (assignment instanceof TrailAssignment) {
			((TrailAssignment) assignment).captureModelPhases();
		}
		LOGGER.debug("Answer-Set found: {}", as);
		action.accept(as);
		logStats();
	}

	private static final boolean CONFLICT_STATS = Boolean.getBoolean("alpha.debug.conflictStats");
	private long dbgNextTick;

	/** {@code -Dalpha.debug.conflictStats=true}: search counters since the last answer set / exhausted search. */
	private void printConflictStats(String event) {
		if (!CONFLICT_STATS) {
			return;
		}
		System.out.println("  CONFLICTS (" + event + ") total=" + dbgConflicts + " afterClosing=" + dbgAfterClosing
				+ " mbtBacktracks=" + dbgMbtBacktracks + " restarts=" + dbgRestarts + " analyzedAdded=" + statAnalyzedAdded);
		dbgRestarts = 0;
		dbgConflicts = 0;
		dbgAfterClosing = 0;
		dbgMbtBacktracks = 0;
	}

	private void backtrackFromMBTsRemaining() {
		if (assignment instanceof TrailAssignment) {
			((TrailAssignment) assignment).conflictOccurred();
		}
		dbgMbtBacktracks++;
		if (CONFLICT_STATS && dbgMbtBacktracks <= 3) { // TEMP diagnosis
			System.out.println("  MBT-BACKTRACK #" + dbgMbtBacktracks + " dl=" + assignment.getDecisionLevel() + " mbtCount=" + assignment.getMBTCount()
					+ " example=" + atomStore.atomToString(assignment.getBasicAtomAssignedMBT()));
		}
		LOGGER.debug("Backtracking from wrong choices ({} MBTs).", assignment.getMBTCount());
		searchState.afterAllAtomsAssigned = false;
		if (!justifyMbtAndBacktrack()) {
			searchState.isSearchSpaceCompletelyExplored = true;
		}
	}

	/**
	 * Adds a noGood to the store and in case of out-of-order literals causing another conflict, triggers further backjumping.
	 * @param noGoodId the unique identifier of the NoGood to add.
	 * @param noGood the NoGood to add.
	 * @param lbd the LBD (literal blocks distance) value of the NoGood.
	 */
	private boolean addAndBackjumpIfNecessary(int noGoodId, NoGood noGood, int lbd) {
		while (store.add(noGoodId, noGood, lbd) != null) {
			LOGGER.debug("Adding noGood (again) caused conflict, computing real backjumping level now.");
			int backjumpLevel = learner.computeConflictFreeBackjumpingLevel(noGood);
			if (backjumpLevel < 0) {
				// The nogood is violated at decision level 0 and was NOT added to the store. If it is a structural
				// nogood (reached here from ingest/fixContradiction), a warm reset would continue without it and
				// later shots would return spurious answer sets; the remaining nogoods of the ingested batch are
				// not in the store either. The session keeps the solver; the nogood is deferred to the next search.
				deferNoGood(noGoodId, noGood);
				return false;
			}
			choiceManager.backjump(backjumpLevel);
			if (store.propagate() != null) {
				if (assignment.getDecisionLevel() == 0) {
					// Backjumping to level 0 replayed out-of-order level-0 literals (assigned while the search was
					// deeper, e.g. from lazily grounded rule instances) and they conflict among themselves: the
					// program is unsatisfiable resp. the search space is exhausted. The nogood is deferred to the
					// next search, as for any level-0 conflict.
					deferNoGood(noGoodId, noGood);
					return false;
				}
				throw  oops("Violated NoGood after backtracking.");
			}
		}
		return true;
	}

	/**
	 * Analyzes the conflict and learns a new NoGood (causing backjumping and addition to the NoGood store).
	 *
	 * @return false iff the analysis result shows that the set of NoGoods is unsatisfiable.
	 */
	private boolean learnBackjumpAddFromConflict(ConflictCause conflictCause) {
		if (assignment instanceof TrailAssignment) {
			((TrailAssignment) assignment).conflictOccurred();
		}
		GroundConflictNoGoodLearner.ConflictAnalysisResult analysisResult = learner.analyzeConflictingNoGood(conflictCause.getAntecedent());

		LOGGER.debug("Analysis result: {}", analysisResult);
		if (analysisResult == UNSAT) {
			// Halt if unsatisfiable. Terminal conflict is at decision level 0 (analyzeConflict returns UNSAT only then).
			return false;
		}

		branchingHeuristic.analyzedConflict(analysisResult);

		if (analysisResult.learnedNoGood == null) {
			throw oops("Did not learn new NoGood from conflict.");
		}

		choiceManager.backjump(analysisResult.backjumpLevel);
		NoGood learnedNoGood = analysisResult.learnedNoGood;
		lastLearnedSize = learnedNoGood.size();
		if (RelearnCensus.ON && assignment instanceof TrailAssignment && ((TrailAssignment) assignment).hasPreviousShotModel()) {
			final NoGood ln = learnedNoGood;
			RelearnCensus.learned(ln.size(), ln::getLiteral);
		}
		if (analysisResult.transientDerived) {
			// Conflict analysis resolved through a transient nogood, so this resolvent is sound only for the
			// shot's temporarily-restricted program. Register it as transient so it is purged with N_t at
			// the shot boundary instead of persisting unsoundly in the learned-nogood store across shots.
			learnedNoGood = learnedNoGood.asTransient();
			statTaintedLearned++;
		} else {
			statCleanLearned++;
			learnedNoGood.setRetractionDeps(analysisResult.retractionDeps);
		}
		int noGoodId = grounder.register(learnedNoGood);
		return addAndBackjumpIfNecessary(noGoodId, learnedNoGood, analysisResult.lbd);
	}

	private boolean justifyMbtAndBacktrack() {
		mbtAtFixpoint++;
		// Run justification only if enabled and possible.
		if (disableJustifications || !(grounder instanceof ProgramAnalyzingGrounder)) {
			if (!backtrack()) {
				logStats();
				return false;
			}
			return true;
		}
		ProgramAnalyzingGrounder analyzingGrounder = (ProgramAnalyzingGrounder) grounder;
		// Justify one MBT assigned atom.
		int atomToJustify = assignment.getBasicAtomAssignedMBT();
		if (LOGGER.isDebugEnabled()) {
			LOGGER.debug("Searching for justification of {} / {}", atomToJustify, atomStore.atomToString(atomToJustify));
			LOGGER.debug("Assignment is (TRUE part only): {}", translate(assignment.getTrueAssignments()));
		}
		Set<Literal> reasonsForUnjustified = analyzingGrounder.justifyAtom(atomToJustify, assignment);
		NoGood noGood = noGoodFromJustificationReasons(atomToJustify, reasonsForUnjustified);
		if (CONFLICT_STATS && dbgMbtBacktracks <= 3 && !reasonsForUnjustified.isEmpty()) { // TEMP diagnosis
			int falseSel = 0, other = 0;
			java.util.Map<String, Integer> byPred = new java.util.TreeMap<>();
			for (Literal l : reasonsForUnjustified) { byPred.merge((l.isNegated() ? "not " : "") + l.getAtom().getPredicate().getName(), 1, Integer::sum);
				if (l.getAtom().getPredicate().getName().equals("sel")) falseSel++; else other++; }
			System.out.println("  JUSTIFICATION by predicate " + byPred + " sample=" + reasonsForUnjustified.iterator().next());
			System.out.println("  JUSTIFICATION nogood size=" + noGood.size() + " selLits=" + falseSel + " otherLits=" + other
					+ " dl=" + assignment.getDecisionLevel());
		}

		int noGoodID = grounder.register(noGood);
		Map<Integer, NoGood> obtained = new LinkedHashMap<>();
		obtained.put(noGoodID, noGood);
		LOGGER.debug("Learned NoGood is: {}", atomStore.noGoodToString(noGood));
		// Add NoGood and trigger backjumping.
		if (!ingest(obtained)) {
			logStats();
			return false;
		}
		return true;
	}


	private NoGood noGoodFromJustificationReasons(int atomToJustify, Set<Literal> reasonsForUnjustified) {
		// Turn the justification into a NoGood.
		int[] reasons = new int[reasonsForUnjustified.size() + 1];
		reasons[0] = atomToLiteral(atomToJustify);
		int arrpos = 1;
		for (Literal literal : reasonsForUnjustified) {
			reasons[arrpos++] = atomToLiteral(atomStore.get(literal.getAtom()), !literal.isNegated());
		}
		// DESIGN (B) EXPERIMENT: tag foundedness (justification) nogoods as TRANSIENT so they — and, via the
		// existing transient taint (Antecedent.fromTransient -> ConflictAnalysisResult.transientDerived ->
		// asTransient), every learned nogood that resolves through one — are dropped by purgeTransientNoGoods
		// at the contaminated shot boundary, while ordinary LEARNT nogoods are KEPT. This tests whether we can
		// preserve the sound learned nogoods (drop only the foundedness-tainted subset) instead of dropping N_l
		// wholesale. In batch (single shot) nothing is ever purged, so the tag only affects lifecycle.
		statJustification++;
		if (foundednessCondition != null) {
			// Closed-world retention: a foundedness nogood stays valid until a fact over a predicate
			// that can give support (one occurring in a head-bearing rule) is added; retraction only removes
			// support. Keep it as a droppable nogood carrying that condition instead of purging it every shot.
			NoGood conditional = NoGood.learnt(reasons);
			// With a cone, the condition is only the predicates the justified atom's support can depend on.
			java.util.BitSet condition = foundednessCone != null
					? (java.util.BitSet) foundednessCone.apply(atomStore.get(atomToJustify).getPredicate()).clone()
					: (java.util.BitSet) foundednessCondition.clone();
			// The justified atom itself may be over a predicate that occurs in no head-bearing rule (only in
			// constraints, or only as facts): it is then missing from foundednessCondition, yet a fact (or, in a
			// session that accepts them, a rule) added for it gives it support and falsifies this nogood.
			condition.set(RetractionDeps.predicateBit(atomStore.get(atomToJustify).getPredicate()));
			conditional.setRetractionDeps(condition);
			conditional.markConditionalCompletion();
			return conditional;
		}
		return NoGood.transientNoGood(reasons);
	}

	private java.util.BitSet foundednessCondition;

	/**
	 * Closed-world retention, optional refinement of {@link #foundednessCondition}: predicate -> the add and retract
	 * bits of every predicate its support can depend on (see AlphaSessionImpl#foundednessCone). Null: global condition.
	 */
	private java.util.function.Function<at.ac.tuwien.kr.alpha.api.programs.Predicate, java.util.BitSet> foundednessCone;

	public void setFoundednessCone(java.util.function.Function<at.ac.tuwien.kr.alpha.api.programs.Predicate, java.util.BitSet> cone) {
		this.foundednessCone = cone;
	}

	/** Closed-world retention: see {@link #noGoodFromJustificationReasons}. */
	public void setFoundednessCondition(java.util.BitSet supportPredicates) {
		this.foundednessCondition = supportPredicates;
		KeepFilter.founded = supportPredicates;
	}

	private boolean treatConflictAfterClosing(Antecedent violatedNoGood) {
		if (disableJustificationAfterClosing || disableJustifications || !(grounder instanceof ProgramAnalyzingGrounder)) {
			// Will not learn from violated NoGood, do simple backtrack.
			LOGGER.debug("NoGood was violated after all unassigned atoms were assigned to false; will not learn from it; skipping.");
			if (!backtrack()) {
				logStats();
				return false;
			}
			return true;
		}
		ProgramAnalyzingGrounder analyzingGrounder = (ProgramAnalyzingGrounder) grounder;
		LOGGER.debug("Justifying atoms in violated nogood.");
		LinkedHashSet<Integer> toJustify = new LinkedHashSet<>();
		// Find those literals in violatedNoGood that were just assigned false.
		for (Integer literal : violatedNoGood.getReasonLiterals()) {
			if (assignment.getImpliedBy(atomOf(literal)) == TrailAssignment.CLOSING_INDICATOR_ANTECEDENT) {
				toJustify.add(literal);
			}
		}
		// Since the violatedNoGood may contain atoms other than BasicAtom, these have to be treated.
		Map<Integer, NoGood> obtained = new LinkedHashMap<>();
		Iterator<Integer> toJustifyIterator = toJustify.iterator();
		ArrayList<Integer> ruleAtomReplacements = new ArrayList<>();
		while (toJustifyIterator.hasNext()) {
			Integer literal = toJustifyIterator.next();
			Atom atom = atomStore.get(atomOf(literal));
			if (atom instanceof BasicAtom) {
				continue;
			}
			if (!(atom instanceof RuleAtom)) {
				// Ignore atoms other than RuleAtom.
				toJustifyIterator.remove();
				continue;
			}
			// For RuleAtoms in toJustify the corresponding ground body contains BasicAtoms that have been assigned FALSE in the closing.
			// First, get NonGroundRule + Substitution, stored in the RuleAtom's single term.
			RuleAtom.RuleAtomData ruleAtomData = (RuleAtom.RuleAtomData) ((ConstantTerm<?>)(atom.getTerms().get(0))).getObject();
			Substitution groundingSubstitution = ruleAtomData.getSubstitution();
			CompiledRule nonGroundRule = ruleAtomData.getNonGroundRule();
			// Find ground literals in the body that have been assigned false and justify those.
			for (Literal bodyLiteral : nonGroundRule.getBody()) {
				Atom groundAtom = bodyLiteral.getAtom().substitute(groundingSubstitution);
				if (groundAtom instanceof ComparisonAtom || analyzingGrounder.isFact(groundAtom)) {
					// Facts and ComparisonAtoms are always true, no justification needed.
					continue;
				}
				int groundAtomId = atomStore.get(groundAtom);
				Antecedent impliedBy = assignment.getImpliedBy(groundAtomId);
				// Check if atom was assigned to FALSE during the closing.
				if (impliedBy == TrailAssignment.CLOSING_INDICATOR_ANTECEDENT) {
					ruleAtomReplacements.add(atomToNegatedLiteral(groundAtomId));
				}
			}
			toJustifyIterator.remove();
		}
		toJustify.addAll(ruleAtomReplacements);
		for (Integer literalToJustify : toJustify) {
			LOGGER.debug("Searching for justification(s) of {} / {}", toJustify, atomStore.atomToString(atomOf(literalToJustify)));
			Set<Literal> reasonsForUnjustified = analyzingGrounder.justifyAtom(atomOf(literalToJustify), assignment);
			NoGood noGood = noGoodFromJustificationReasons(atomOf(literalToJustify), reasonsForUnjustified);
			int noGoodID = grounder.register(noGood);
			obtained.put(noGoodID, noGood);
			LOGGER.debug("Learned NoGood is: {}", atomStore.noGoodToString(noGood));
		}
		// Backtrack to remove the violation.
		if (!backtrack()) {
			logStats();
			return false;
		}
		// Add newly obtained noGoods.
		if (!ingest(obtained)) {
			logStats();
			return false;
		}
		return true;
	}

	private int dbgClosings; // TEMP
	private boolean close() {
		dbgClosings++;
		searchState.afterAllAtomsAssigned = true;
		return assignment.closeUnassignedAtoms();
	}

	/**
	 * Realizes chronological backtracking.
	 *
	 * @return {@code true} iff it is possible to backtrack even further, {@code false} otherwise
	 */
	private boolean backtrack() {
		while (assignment.getDecisionLevel() != 0) {
			// Backtrack highest decision level.
			final int previousDecisionLevel = assignment.getDecisionLevel();
			final Choice backtrackedChoice = choiceManager.backtrack();
			if (LOGGER.isTraceEnabled()) {
				LOGGER.trace("Backtracked choice atom is {}={}@{}.", backtrackedChoice.getAtom(),
					backtrackedChoice.getTruthValue() ? ThriceTruth.TRUE : ThriceTruth.FALSE, previousDecisionLevel);
			}

			// Construct inverse choice, if choice can be inverted.
			final Choice invertedChoice = Choice.getInverted(backtrackedChoice);
			if (invertedChoice == null) {
				LOGGER.debug("Backtracking further, because last choice was already backtracked/inverted.");
				continue;
			}
			// Choose inverse as long as the choice atom is not assigned.
			ThriceTruth currentTruthValue = assignment.getTruth(backtrackedChoice.getAtom());
			if (currentTruthValue == null) {
				LOGGER.debug("Choosing inverse, choice is: {}.", invertedChoice);
				choiceManager.choose(invertedChoice);
				break;
			}
			LOGGER.debug("Backtracking further, not inverting choice, because its value is implied now.");
		}
		return assignment.getDecisionLevel() != 0;
	}


	private boolean ingest(Map<Integer, NoGood> obtained) {
		assignment.growForMaxAtomId();
		int maxAtomId = atomStore.getMaxAtomId();
		store.growForMaxAtomId(maxAtomId);
		choiceManager.growForMaxAtomId(maxAtomId);
		branchingHeuristic.growForMaxAtomId(maxAtomId);
		branchingHeuristic.newNoGoods(obtained.values());

		LinkedList<Map.Entry<Integer, NoGood>> noGoodsToAdd = new LinkedList<>(obtained.entrySet());
		Map.Entry<Integer, NoGood> entry;
		while ((entry = noGoodsToAdd.poll()) != null) {
			if (NoGood.UNSAT.equals(entry.getValue())) {
				// Empty NoGood cannot be satisfied, program is unsatisfiable (unconditionally, i.e. at dl 0).
				deferNoGood(entry.getKey(), entry.getValue());
				deferRemaining(noGoodsToAdd);
				return false;
			}

			final ConflictCause conflictCause = store.add(entry.getKey(), entry.getValue(), Integer.MAX_VALUE);
			if (conflictCause != null && !fixContradiction(entry, conflictCause)) {
				deferNoGood(entry.getKey(), entry.getValue());
				deferRemaining(noGoodsToAdd);
				return false;
			}
		}
		return true;
	}

	private void deferRemaining(LinkedList<Map.Entry<Integer, NoGood>> remaining) {
		for (Map.Entry<Integer, NoGood> rest : remaining) {
			deferNoGood(rest.getKey(), rest.getValue());
		}
	}

	/**
	 * Attempts to fix a given conflict that arose from adding a nogood.
	 * @param noGoodEntry the description of the NoGood that caused the conflict.
	 * @param conflictCause a description of the cause of the conflict.
	 * @return true if the contradiction could be resolved (by backjumping) and the NoGood was added.
	 * 	   False otherwise, i.e., iff the program is UNSAT.
	 */
	private boolean fixContradiction(Map.Entry<Integer, NoGood> noGoodEntry, ConflictCause conflictCause) {
		LOGGER.debug("Attempting to fix violation of {} caused by {}", noGoodEntry.getValue(), conflictCause);
		if (ANALYZE_ADDED) {
			Boolean analyzed = analyzeAddedViolatedNoGood(noGoodEntry, conflictCause);
			if (analyzed != null) {
				return analyzed;
			}
		}

		GroundConflictNoGoodLearner.ConflictAnalysisResult conflictAnalysisResult = learner.analyzeConflictFromAddingNoGood(conflictCause.getAntecedent());
		if (conflictAnalysisResult == UNSAT) {
			// Adding a nogood contradicted the decision-level-0 assignment (e.g. a fact/constraint conflicting
			// at the root).
			return false;
		}
		branchingHeuristic.analyzedConflict(conflictAnalysisResult);
		if (conflictAnalysisResult.learnedNoGood != null) {
			throw oops("Unexpectedly learned NoGood after addition of new NoGood caused a conflict.");
		}

		choiceManager.backjump(conflictAnalysisResult.backjumpLevel);

		// If NoGood was learned, add it to the store.
		// Note that the learned NoGood may cause further conflicts, since propagation on lower decision levels is lazy,
		// hence backtracking once might not be enough to remove the real conflict cause.
		return addAndBackjumpIfNecessary(noGoodEntry.getKey(), noGoodEntry.getValue(), LBD_NO_VALUE);
	}

	/**
	 * TEMP experiment {@code -Dalpha.test.analyzeAdded=true}: a nogood that is already violated when it is added
	 * (a justification nogood for an unsupported must-be-true atom, or a lazily grounded constraint whose body is
	 * already true) normally only causes a backjump to one level below its highest literal, and nothing is learned.
	 * Here it is treated like any other conflict: backjump to its highest level, run 1UIP analysis on it, learn and
	 * add the resolvent, then add the nogood itself.
	 *
	 * @return null if the experiment does not apply (the caller falls back to the plain backjump), else the result.
	 */
	private Boolean analyzeAddedViolatedNoGood(Map.Entry<Integer, NoGood> noGoodEntry, ConflictCause conflictCause) {
		int highest = 0;
		for (int literal : conflictCause.getAntecedent().getReasonLiterals()) {
			highest = Math.max(highest, assignment.getWeakDecisionLevel(atomOf(literal)));
		}
		if (highest == 0) {
			return null;
		}
		if (assignment.getDecisionLevel() > highest) {
			choiceManager.backjump(highest);
		}
		statAnalyzedAdded++;
		int dlBefore = assignment.getDecisionLevel();
		int sizeBefore = conflictCause.getAntecedent().getReasonLiterals().length;
		Boolean learned = learnBackjumpAddFromConflict(new ConflictCause(conflictCause.getAntecedent())) ? Boolean.TRUE : Boolean.FALSE;
		if (CONFLICT_STATS && statAnalyzedAdded <= 8) {
			System.out.println("  ANALYZED-ADD #" + statAnalyzedAdded + " added nogood size=" + sizeBefore + " at dl=" + dlBefore
					+ " -> learned size=" + lastLearnedSize + " backjump to dl=" + assignment.getDecisionLevel()
					+ " sample=" + atomStore.noGoodToString(new NoGood(conflictCause.getAntecedent().getReasonLiterals().clone())).substring(0, Math.min(160,
					atomStore.noGoodToString(new NoGood(conflictCause.getAntecedent().getReasonLiterals().clone())).length())));
		}
		if (!learned) {
			return false;
		}
		return addAndBackjumpIfNecessary(noGoodEntry.getKey(), noGoodEntry.getValue(), LBD_NO_VALUE);
	}

	/** TEMP experiment {@code -Dalpha.test.restartAlways=true}: Luby restarts also without a previous answer set (first shot, batch). */
	private static final boolean RESTART_ALWAYS = Boolean.getBoolean("alpha.test.restartAlways");
	private static final boolean NO_RESTARTS = Boolean.getBoolean("alpha.test.noRestarts"); // TEMP diagnosis
	private static final boolean ANALYZE_ADDED = Boolean.getBoolean("alpha.test.analyzeAdded");
	private long statAnalyzedAdded;
	private int lastLearnedSize;

	private boolean choose() {
		choiceManager.addChoiceInformation(grounder.getChoiceAtoms(), grounder.getHeadsToBodies());
		choiceManager.updateAssignments();

		// Hint: for custom heuristics, evaluate them here and pick a value if the heuristics suggests one.
		// Previous-answer-set guidance: before asking the heuristic, re-take the choices that were true in
		// the previous answer set, as far as they are open choices now. Purely a branching order: nothing is pruned.
		if (assignment instanceof TrailAssignment) {
			TrailAssignment trail = (TrailAssignment) assignment;
			int candidate;
			while ((candidate = trail.nextModelTrueAtom()) != -1) {
				if (!assignment.isAssigned(candidate) && choiceManager.isActiveChoiceAtom(candidate)) {
					if (CONFLICT_STATS && dbgTraceLeft > 0) { dbgTraceLeft--; System.out.println("  DEC replay " + atomStore.literalToString(atomToLiteral(candidate, true)) + " dl=" + assignment.getDecisionLevel()); } // TEMP
					choiceManager.choose(new Choice(atomToLiteral(candidate, true), false));
					return true;
				}
			}
		}
		int literal;
		if ((literal = branchingHeuristic.chooseLiteral()) == DEFAULT_CHOICE_LITERAL) {
			LOGGER.debug("No choices!");
			return false;
		} else if (LOGGER.isDebugEnabled()) {
			LOGGER.debug("Branching heuristic chose literal {}", atomStore.literalToString(literal));
		}

		if (CONFLICT_STATS && dbgTraceLeft > 0) { dbgTraceLeft--; System.out.println("  DEC heur " + atomStore.literalToString(literal) + " head=" + dbgHeadOf(atomOf(literal)) + " dl=" + assignment.getDecisionLevel() + " conflicts=" + dbgConflicts); } // TEMP
		choiceManager.choose(new Choice(literal, false));
		return true;
	}
	private int dbgTraceLeft = Integer.getInteger("alpha.debug.traceDecisions", 0); // TEMP
	private String dbgHeadOf(int body) { // TEMP
		at.ac.tuwien.kr.alpha.api.programs.atoms.Atom atom = atomStore.get(body);
		if (atom instanceof at.ac.tuwien.kr.alpha.core.programs.atoms.RuleAtom) {
			RuleAtom.RuleAtomData d = (RuleAtom.RuleAtomData) ((ConstantTerm<?>) (atom.getTerms().get(0))).getObject();
			return d.getNonGroundRule().toString().replace(" ", "");
		}
		return "?";
	}

	
	@Override
	public int getNumberOfChoices() {
		return choiceManager.getChoices();
	}

	@Override
	public int getNumberOfBacktracks() {
		return choiceManager.getBacktracks();
	}

	@Override
	public int getNumberOfBacktracksWithinBackjumps() {
		return choiceManager.getBacktracksWithinBackjumps();
	}

	@Override
	public int getNumberOfBackjumps() {
		return choiceManager.getBackjumps();
	}

	@Override
	public int getNumberOfBacktracksDueToRemnantMBTs() {
		return mbtAtFixpoint;
	}

	@Override
	public int getNumberOfConflictsAfterClosing() {
		return conflictsAfterClosing;
	}

	@Override
	public int getNumberOfDeletedNoGoods() {
		if (!(store instanceof NoGoodStoreAlphaRoaming)) {
			return 0;
		}
		return ((NoGoodStoreAlphaRoaming)store).getLearnedNoGoodDeletion().getNumberOfDeletedNoGoods();
	}

	public NoGoodCounter getNoGoodCounter() {
		return store.getNoGoodCounter();
	}

	private void logStats() {
		if (LOGGER.isDebugEnabled()) {
			LOGGER.debug(getStatisticsString());
			if (branchingHeuristic instanceof ChainedBranchingHeuristics) {
				LOGGER.debug("Decisions made by each heuristic:");
				for (Entry<BranchingHeuristic, Integer> heuristicToDecisionCounter : ((ChainedBranchingHeuristics)branchingHeuristic).getNumberOfDecisions().entrySet()) {
					LOGGER.debug("{}: {}", heuristicToDecisionCounter.getKey(), heuristicToDecisionCounter.getValue());
				}
			}
			NoGoodCounter noGoodCounter = store.getNoGoodCounter();
			LOGGER.debug("Number of NoGoods by type: {}", noGoodCounter.getStatsByType());
			LOGGER.debug("Number of NoGoods by cardinality: {}", noGoodCounter.getStatsByCardinality());
			AtomCounter atomCounter = atomStore.getAtomCounter();
			LOGGER.debug("Number of atoms by type: {}", atomCounter.getStatsByType());
		}
	}
}
