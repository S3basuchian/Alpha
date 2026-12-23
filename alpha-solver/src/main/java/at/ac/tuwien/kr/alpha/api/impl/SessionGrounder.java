package at.ac.tuwien.kr.alpha.api.impl;

import static at.ac.tuwien.kr.alpha.core.programs.atoms.Literals.atomOf;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;

import at.ac.tuwien.kr.alpha.api.AnswerSet;
import at.ac.tuwien.kr.alpha.core.common.Assignment;
import at.ac.tuwien.kr.alpha.core.common.IntIterator;
import java.util.List;

import at.ac.tuwien.kr.alpha.core.common.NoGood;
import at.ac.tuwien.kr.alpha.core.grounder.NaiveGrounder;
import at.ac.tuwien.kr.alpha.core.grounder.ProgramAnalyzingGrounder;
import at.ac.tuwien.kr.alpha.api.programs.Predicate;
import at.ac.tuwien.kr.alpha.api.programs.atoms.Atom;
import at.ac.tuwien.kr.alpha.api.programs.literals.Literal;

/**
 * Recording/replaying decorator around {@link NaiveGrounder} that lets a session reuse one grounder across
 * many fresh {@code DefaultSolver} instances.
 *
 * The grounder/solver protocol is delta-based: {@code getNoGoods}, {@code getChoiceAtoms}, and
 * {@code getHeadsToBodies} each return only what is new since the last call.  But the call order is NOT
 * tight: the solver typically calls {@code getNoGoods} multiple times (within propagation cycles) before
 * the next {@code getChoiceAtoms} / {@code getHeadsToBodies} from {@code choose()}.  This wrapper:
 *
 * <ul>
 *   <li>Drains all three from the delegate on every {@code getNoGoods} call (because each is reset on
 *       read by the underlying recorder), accumulating into per-call <em>pending</em> queues that the
 *       solver consumes on its next {@code getChoiceAtoms} / {@code getHeadsToBodies}.</li>
 *   <li>Also accumulates into a <em>cumulative</em> view that persists across the lifetime of this
 *       wrapper.</li>
 *   <li>When {@link #armForReplay} is called (by the session, before constructing a fresh solver), the
 *       next {@code getNoGoods} returns the cumulative nogoods and seeds the pending queues with the
 *       cumulative choice / heads-to-bodies state, so the fresh solver sees everything it needs.</li>
 * </ul>
 */
final class SessionGrounder implements ProgramAnalyzingGrounder {

	private final NaiveGrounder delegate;

	// Expose the delegate's program-analysis capability so a session-mode DefaultSolver can perform
	// justification-based learning on after-closing / MBT conflicts (its `grounder instanceof
	// ProgramAnalyzingGrounder` checks otherwise fail because this wrapper only implemented Grounder).
	@Override
	public Set<Literal> justifyAtom(int atomToJustify, Assignment currentAssignment) {
		return delegate.justifyAtom(atomToJustify, currentAssignment);
	}

	@Override
	public boolean isFact(Atom atom) {
		return delegate.isFact(atom);
	}

	@Override
	public at.ac.tuwien.kr.alpha.core.programs.rules.CompiledRule getNonGroundRule(Integer ruleId) {
		return delegate.getNonGroundRule(ruleId);
	}

	private final Map<Integer, NoGood> cumulativeNoGoods = new LinkedHashMap<>();
	/**
	 * The unit nogoods among {@link #cumulativeNoGoods}, in the same order, except for those in {@link #volatileUnits}.
	 */
	private final Map<Integer, NoGood> cumulativeUnits = new LinkedHashMap<>();
	/**
	 * The unit nogoods over {@link #volatilePredicates}. They are asserted last: a retraction cuts the level-0 trail at the
	 * retracted fact, so everything asserted before the facts that change from shot to shot is kept.
	 */
	private final Map<Integer, NoGood> volatileUnits = new LinkedHashMap<>();
	/** The predicates of which a fact has been retracted so far. */
	private final Set<Predicate> volatilePredicates = new HashSet<>();
	private final Map<Integer, Integer> cumulativeChoiceOn = new LinkedHashMap<>();
	private final Map<Integer, Integer> cumulativeChoiceOff = new LinkedHashMap<>();
	private final Map<Integer, Set<Integer>> cumulativeHeadsToBodies = new LinkedHashMap<>();

	// Pending state the solver hasn't yet consumed via getChoiceAtoms / getHeadsToBodies.
	private final Map<Integer, Integer> pendingChoiceOn = new LinkedHashMap<>();
	private final Map<Integer, Integer> pendingChoiceOff = new LinkedHashMap<>();
	private final Map<Integer, Set<Integer>> pendingHeadsToBodies = new LinkedHashMap<>();

	private boolean replayOnNextBatch;

	SessionGrounder(NaiveGrounder delegate) {
		this.delegate = delegate;
	}

	/**
	 * Arm the wrapper so that the next {@code getNoGoods} call returns the entire cumulative state to
	 * the next (presumably fresh) solver instead of the delegate's current delta.
	 */
	void armForReplay() {
		this.replayOnNextBatch = true;
	}

	/**
	 * Prune the cumulative replay state for a retraction: drop the retracted facts' unit nogoods
	 * {@code {F f}_1}, and keep everything else. The structural nogoods of the grounded rules stay in the
	 * cumulative recording (and in the AtomStore); a dead one — whose body atom can no longer become true
	 * — is simply inert once that atom is closed to false, so it does no harm, and re-adding the fact
	 * re-activates it with no re-grounding. Consequently there is <em>no</em> dead-atom derivability scan,
	 * no β-atom removal, and no working-memory purge.
	 *
	 * <p>The session rebuilds the solver from this (near-unchanged) cumulative state on the next solve, so
	 * the rebuilt solver installs correct two-watched-literal watches from scratch. That is what makes
	 * retraction sound: keeping the live solver instead would carry watches placed for the previous shot's
	 * (now-cleared) assignment, which mis-propagate multi-ary nogoods and yield spurious UNSAT.
	 *
	 * @param retractedUnitNoGoodIds ids of the retracted facts' OWN unit nogoods (from
	 *        {@link NaiveGrounder#retractFacts}) — NOT every unit nogood on the retracted atoms
	 */
	void gcRetractedState(Set<Integer> retractedUnitNoGoodIds) {
		if (retractedUnitNoGoodIds.isEmpty()) {
			return;
		}

		// Drop exactly the retracted facts' own unit nogoods {F f}_1 from the cumulative recording; keep every
		// other nogood, including any {F a}_1 a constraint ':- not a' emitted for the same atom (which is
		// structural and must keep forcing a even after the fact a is gone). Scanning by atom id would wrongly
		// also drop such constraint-derived units. A dead structural nogood (whose body atom can no longer be
		// true) is inert once that atom is closed to false, and re-adding the fact cheaply re-activates it — so
		// no dead-atom scan, no atom removal, and no working-memory purge are needed. The surviving units are
		// re-asserted in place by {@link DefaultSolver#retractInPlace}.
		for (Integer id : retractedUnitNoGoodIds) {
			NoGood unit = cumulativeNoGoods.get(id);
			if (unit != null && unit.size() == 1) {
				retractedUnitAtoms.set(at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.factBit(
						at.ac.tuwien.kr.alpha.core.programs.atoms.Literals.atomOf(unit.getLiteral(0))));
			} else {
				retractedUnitAtomsComplete = false;
			}
		}
		for (Integer id : retractedUnitNoGoodIds) {
			cumulativeNoGoods.remove(id);
			cumulativeUnits.remove(id);
			volatileUnits.remove(id);
		}
		delegate.forgetNoGoods(retractedUnitNoGoodIds);
	}

	// EXPERIMENT (selective retention): atoms of the fact units retracted since the last solve.
	private java.util.BitSet retractedUnitAtoms = new java.util.BitSet();
	private boolean retractedUnitAtomsComplete = true;

	/** EXPERIMENT (selective retention): retracted fact atoms since the last call; null if some could not be identified. */
	java.util.BitSet drainRetractedUnitAtoms() {
		java.util.BitSet result = retractedUnitAtomsComplete ? retractedUnitAtoms : null;
		retractedUnitAtoms = new java.util.BitSet();
		retractedUnitAtomsComplete = true;
		return result;
	}

	/** EXPERIMENT (constraint retraction): remove the given nogood ids from the cumulative record; return the nogoods. */
	List<NoGood> gcRetractedConstraintNoGoods(Set<Integer> ids) {
		List<NoGood> removed = new java.util.ArrayList<>();
		for (Integer id : ids) {
			NoGood ng = cumulativeNoGoods.remove(id);
			cumulativeUnits.remove(id);
			volatileUnits.remove(id);
			if (ng != null) {
				removed.add(ng);
			}
		}
		delegate.forgetNoGoods(ids);
		return removed;
	}

	/**
	 * The surviving unit (size-1) nogoods in the cumulative recording — the facts (and structural units)
	 * that must be re-forced at decision level 0 after an in-place retraction clears the trail. Reflects
	 * the state after {@link #gcRetractedState} has dropped the retracted facts' units.
	 */
	List<NoGood> survivingUnitNoGoods() {
		List<NoGood> units = new java.util.ArrayList<>(cumulativeUnits.size() + volatileUnits.size());
		units.addAll(cumulativeUnits.values());
		units.addAll(volatileUnits.values());
		return units;
	}

	/**
	 * Records that facts of the given predicates have been retracted.
	 *
	 * @return true if some of these predicates had no retraction before, i.e., the order of the units has changed.
	 */
	boolean markVolatile(Set<Predicate> predicates) {
		if (!volatilePredicates.addAll(predicates)) {
			return false;
		}
		for (Iterator<Map.Entry<Integer, NoGood>> it = cumulativeUnits.entrySet().iterator(); it.hasNext();) {
			Map.Entry<Integer, NoGood> unit = it.next();
			if (isVolatile(unit.getValue())) {
				volatileUnits.put(unit.getKey(), unit.getValue());
				it.remove();
			}
		}
		return true;
	}

	private boolean isVolatile(NoGood unit) {
		return volatilePredicates.contains(delegate.getAtomStore().get(atomOf(unit.getLiteral(0))).getPredicate());
	}

	@Override
	public Map<Integer, NoGood> getNoGoods(Assignment assignment) {
		// Drain all three from the delegate — each is reset-on-read, so we must capture them now.
		Map<Integer, NoGood> freshNoGoods = delegate.getNoGoods(assignment);
		Pair<Map<Integer, Integer>, Map<Integer, Integer>> freshChoices = delegate.getChoiceAtoms();
		Map<Integer, Set<Integer>> freshHeadsToBodies = delegate.getHeadsToBodies();

		// Always accumulate into cumulative.
		for (Map.Entry<Integer, NoGood> fresh : freshNoGoods.entrySet()) {
			cumulativeNoGoods.put(fresh.getKey(), fresh.getValue());
			if (fresh.getValue().size() == 1) {
				boolean isVolatile = !volatilePredicates.isEmpty() && isVolatile(fresh.getValue());
				(isVolatile ? volatileUnits : cumulativeUnits).put(fresh.getKey(), fresh.getValue());
			}
		}
		cumulativeChoiceOn.putAll(freshChoices.getLeft());
		cumulativeChoiceOff.putAll(freshChoices.getRight());
		mergeHeadsToBodies(cumulativeHeadsToBodies, freshHeadsToBodies);

		// Always queue into pending so the solver gets them on its next getChoiceAtoms/getHeadsToBodies.
		pendingChoiceOn.putAll(freshChoices.getLeft());
		pendingChoiceOff.putAll(freshChoices.getRight());
		mergeHeadsToBodies(pendingHeadsToBodies, freshHeadsToBodies);

		if (replayOnNextBatch) {
			replayOnNextBatch = false;
			pendingChoiceOn.putAll(cumulativeChoiceOn);
			pendingChoiceOff.putAll(cumulativeChoiceOff);
			mergeHeadsToBodies(pendingHeadsToBodies, cumulativeHeadsToBodies);
			// cumulativeNoGoods has been GC'd by gcRetractedState if applicable; hand off directly.
			return new LinkedHashMap<>(cumulativeNoGoods);
		}
		return freshNoGoods;
	}

	@Override
	public Pair<Map<Integer, Integer>, Map<Integer, Integer>> getChoiceAtoms() {
		Pair<Map<Integer, Integer>, Map<Integer, Integer>> result = new ImmutablePair<>(
				new LinkedHashMap<>(pendingChoiceOn),
				new LinkedHashMap<>(pendingChoiceOff));
		pendingChoiceOn.clear();
		pendingChoiceOff.clear();
		return result;
	}

	@Override
	public Map<Integer, Set<Integer>> getHeadsToBodies() {
		Map<Integer, Set<Integer>> result = deepCopyHeadsToBodies(pendingHeadsToBodies);
		pendingHeadsToBodies.clear();
		return result;
	}

	@Override
	public AnswerSet assignmentToAnswerSet(Iterable<Integer> trueAtoms) {
		return delegate.assignmentToAnswerSet(trueAtoms);
	}

	@Override
	public void updateAssignment(IntIterator it) {
		delegate.updateAssignment(it);
	}

	@Override
	public void forgetAssignment(int[] atomIds) {
		delegate.forgetAssignment(atomIds);
	}

	@Override
	public int register(NoGood noGood) {
		// Solver-registered nogoods (enumeration nogoods, learned nogoods) are NOT added to the
		// cumulative replay set. They encode the solver's per-call answer-set enumeration history
		// and choice-combination exclusions that would invalidly block valid answer sets after the
		// program is extended in a subsequent shot. A fresh solver re-discovers enumeration nogoods
		// as it iterates.
		//
		// They are also NOT entered into the grounder's dedup registry; they only get an id. The solver drops
		// them on its own schedule (enumeration and tainted nogoods at every shot boundary, all learned ones on
		// retraction, some by learned-nogood deletion). If a nogood ground from the program later were
		// structurally identical to a registered solver-internal one, it would be deduplicated away, never reach
		// the solver or the cumulative record, and the rule instance (typically a constraint) would be lost as
		// soon as the solver drops its twin. A duplicate in the store is merely redundant.
		return delegate.allocateUnregisteredNoGoodId();
	}

	private static void mergeHeadsToBodies(Map<Integer, Set<Integer>> target, Map<Integer, Set<Integer>> src) {
		for (Map.Entry<Integer, Set<Integer>> e : src.entrySet()) {
			target.computeIfAbsent(e.getKey(), k -> new LinkedHashSet<>()).addAll(e.getValue());
		}
	}

	private static Map<Integer, Set<Integer>> deepCopyHeadsToBodies(Map<Integer, Set<Integer>> src) {
		Map<Integer, Set<Integer>> copy = new LinkedHashMap<>();
		for (Map.Entry<Integer, Set<Integer>> e : src.entrySet()) {
			copy.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
		}
		return copy;
	}
}
