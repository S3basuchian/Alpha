package at.ac.tuwien.kr.alpha.api.impl;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import at.ac.tuwien.kr.alpha.api.Alpha;
import at.ac.tuwien.kr.alpha.api.AlphaSession;
import at.ac.tuwien.kr.alpha.api.AnswerSet;
import at.ac.tuwien.kr.alpha.api.Solver;
import at.ac.tuwien.kr.alpha.api.config.GrounderHeuristicsConfiguration;
import at.ac.tuwien.kr.alpha.api.config.InputConfig;
import at.ac.tuwien.kr.alpha.api.config.SystemConfig;
import at.ac.tuwien.kr.alpha.api.programs.ASPCore2Program;
import at.ac.tuwien.kr.alpha.api.programs.NormalProgram;
import at.ac.tuwien.kr.alpha.api.programs.atoms.Atom;
import at.ac.tuwien.kr.alpha.commons.programs.Programs;
import at.ac.tuwien.kr.alpha.commons.programs.Programs.ASPCore2ProgramBuilder;
import at.ac.tuwien.kr.alpha.core.common.AtomStore;
import at.ac.tuwien.kr.alpha.core.common.AtomStoreImpl;
import at.ac.tuwien.kr.alpha.core.grounder.NaiveGrounder;
import at.ac.tuwien.kr.alpha.core.programs.CompiledProgram;
import at.ac.tuwien.kr.alpha.core.programs.InternalProgram;
import at.ac.tuwien.kr.alpha.core.programs.rules.CompiledRule;
import at.ac.tuwien.kr.alpha.core.solver.DefaultSolver;
import at.ac.tuwien.kr.alpha.core.solver.SolverFactory;

/**
 * Default {@link AlphaSession} implementation backed by an {@link ASPCore2ProgramBuilder} and, after the first
 * {@link #solve} call, a long-lived {@link AtomStore} + {@link NaiveGrounder} pair wrapped in a
 * {@link SessionGrounder} that can replay cumulative grounder state to fresh solver instances when needed.
 *
 * <p>This class realizes <b>AlphaInc</b> (Algorithm 1 of "Boosting ASP by Incremental Lazy Grounding"): a
 * session state &sigma; = (P, N_s, N_l) — accumulated program, structural nogoods, learned nogoods — evolved
 * by the operation stream {@code add_F}/{@code add_C}/{@code add_R} ({@link #add}), {@code retract_F}
 * ({@link #removeFacts}) and {@code solve}. Each {@link #solve} runs one AlphaShot (Algorithm 2).
 *
 * Semantics:
 * <ul>
 *   <li>{@link #add} parses and accumulates ASP source.</li>
 *   <li>{@link #solve} returns answer sets of the currently-accumulated program.</li>
 *   <li><b>Live-solver path</b> (default after the first solve): the existing {@link DefaultSolver} is
 *       reused across shots. New rules and facts are pushed into the persistent grounder; the solver's
 *       trail is fully cleared (T &larr; &empty;), the previous shot's enumeration and foundedness-tainted
 *       nogoods are purged, VSIDS activity is reset, and the surviving units are re-forced. The sound
 *       LEARNT nogoods and all structural nogoods (with their watches) are kept — no re-ingest.</li>
 *   <li><b>Solver-only rebuild</b>: invoked by {@link #applyPendingRetractions} after a fact retraction,
 *       which nulls out {@code liveSolver}. The grounder and atom store survive; a fresh solver receives
 *       the cumulative nogoods via {@link SessionGrounder} replay.</li>
 *   <li><b>Full rebuild</b>: first solve, {@link #reset}, or a change of the answer-set filter.</li>
 * </ul>
 */
public final class AlphaSessionImpl implements AlphaSession {

	private final AlphaImpl alpha;
	private ASPCore2ProgramBuilder programBuilder;

	// Persistent state (initialized on first solve, kept across subsequent solves).
	private AtomStore atomStore;
	private NaiveGrounder grounder;
	private SessionGrounder sessionGrounder;
	private Solver liveSolver;          // null when no live solver available (first solve / after rebuild)
	private Predicate<at.ac.tuwien.kr.alpha.api.programs.Predicate> lastFilter;

	// Tracking since last full rebuild.
	private final List<Atom> pendingFacts = new ArrayList<>();
	private final List<ASPCore2Program> pendingRuleFragments = new ArrayList<>();

	// Fact retractions buffered since the last solve. Applied during {@link #applyPendingRetractions},
	// which drops the retracted facts' unit nogoods from the grounder and marks the shot so the live
	// solver retracts in place (clears the trail, drops learned nogoods, re-asserts surviving units).
	private final Set<Atom> pendingRetractions = new java.util.LinkedHashSet<>();

	// Set by applyPendingRetractions when a real retraction happened this shot, so the live-solver path
	// runs an in-place retraction (retractInPlace) instead of the monotone reset (resetForNewShot).
	private boolean retractionThisShot;

	/** DIAGNOSIS: the live solver's learned nogoods as signed atom strings; empty when there is no live solver. */
	/** EXPERIMENT (closed-world retention): the "no fact of predicate p is added" conditions this shot's additions break. */
	private static java.util.BitSet brokenByAddedFacts(Set<at.ac.tuwien.kr.alpha.api.programs.Predicate> changedFactPredicates) {
		java.util.BitSet broken = new java.util.BitSet();
		// alpha.test.unsound=ignoreAdds is deliberately UNSOUND: it exists to check that the fuzzer notices.
		if (at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.CLOSED_WORLD && !at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.UNSOUND_IGNORE_ADDS) {
			for (at.ac.tuwien.kr.alpha.api.programs.Predicate predicate : changedFactPredicates) {
				broken.set(at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.predicateBit(predicate));
			}
		}
		return broken;
	}

	/** EXPERIMENT (selective retention): {retraction shots, learned before, dependent, independent} totals. */
	public long[] retentionStats() {
		return liveSolver instanceof DefaultSolver ? ((DefaultSolver) liveSolver).retentionStats : new long[4];
	}

	public List<String[]> diagnoseLearnedNoGoods() {
		if (liveSolver instanceof DefaultSolver) {
			return ((DefaultSolver) liveSolver).diagnoseLearnedNoGoods();
		}
		return new ArrayList<>();
	}

	/** Rule retraction: nogoods only retracted rules produced, removed from the live store at the next solve. */
	private final List<at.ac.tuwien.kr.alpha.core.common.NoGood> pendingStructuralRemovals = new ArrayList<>();

	/**
	 * Rule retraction: the source rules (by text) whose compiled rules are in the grounder, i.e. every rule of the
	 * program at the last (re)build plus the rule fragments applied since. A fragment still pending is not in here.
	 */
	private final java.util.Map<String, at.ac.tuwien.kr.alpha.api.programs.rules.Rule<at.ac.tuwien.kr.alpha.api.programs.rules.heads.Head>> appliedSources = new java.util.LinkedHashMap<>();

	/** Rule retraction: source rules (by text) retracted since the last solve whose compiled rules are in the grounder. */
	private final Set<String> pendingRuleRetractions = new java.util.LinkedHashSet<>();

	/** Test only: switches off one safety condition of rule retraction; deliberately UNSOUND, the fuzzer must notice. */
	private static final String UNSOUND_RULE_RETRACT = System.getProperty("alpha.test.unsoundRuleRetract", "");

	/** Rule retraction: condition bits of the compiled rules retracted for the next shot (see NaiveGrounder#ruleDeps). */
	private final java.util.BitSet pendingRuleBits = new java.util.BitSet();
	/** A rule without a provenance bit (from the bootstrap program) is retracted this shot: drop every learned nogood. */
	private boolean untrackedRuleRetracted;

	/** Rule retraction happened this shot: the boundary drops the learned nogoods depending on a retracted rule. */
	private boolean ruleRetractionThisShot;

	/** Rule retraction: source rule text -> texts of the compiled rules normalizing it alone yields. */
	private final java.util.Map<String, Set<String>> compiledTextsOfSource = new java.util.HashMap<>();

	/**
	 * EXPERIMENT: retract rules and constraints (facts: {@link #removeFacts}). Each rule of {@code aspCode} is matched
	 * by its text against the rules added so far; all copies of a matching rule are removed, a rule that is not in the
	 * program is ignored. Takes effect at the next solve, in order with the adds and removals around it.
	 *
	 * <p>Soundness: a compiled rule is removed from the grounder only if no remaining source rule compiles to it, and a
	 * ground nogood is removed from the solver only if no remaining rule or fact produced an equal one. The structural
	 * nogoods left are those of the remaining program, and the next shot drops every learned nogood, so the solver
	 * state is that of the remaining program after some of its grounding. To know which compiled rules a source rule
	 * produced, each source rule is normalized on its own; this is refused (UnsupportedOperationException, nothing
	 * changed) unless the grounder's rules are exactly what the source rules normalize to one by one, which fails for
	 * aggregates (their rewriting names its predicates with a fresh id each time).
	 *
	 * @return the number of distinct rules removed
	 */
	public int removeRules(String aspCode) {
		if (aspCode == null) {
			throw new NullPointerException("aspCode must not be null");
		}
		ASPCore2Program parsed = alpha.readProgramString(aspCode);
		if (!parsed.getFacts().isEmpty()) {
			throw new IllegalArgumentException("removeRules does not take facts (use removeFacts): " + parsed.getFacts());
		}
		Set<String> texts = new java.util.LinkedHashSet<>();
		for (at.ac.tuwien.kr.alpha.api.programs.rules.Rule<at.ac.tuwien.kr.alpha.api.programs.rules.heads.Head> r : parsed.getRules()) {
			// The parser numbers anonymous variables globally, so the same source text never matches twice.
			if (java.util.regex.Pattern.compile("(?<![A-Za-z0-9_])_[0-9]+").matcher(r.toString()).find()) {
				throw new UnsupportedOperationException("removeRules cannot match rules with anonymous variables (_); name them: " + r);
			}
			texts.add(r.toString());
		}
		if (grounder != null) {
			Set<String> applied = new HashSet<>(texts);
			applied.retainAll(appliedSources.keySet());
			if (!applied.isEmpty()) {
				checkCompiledRulesMatchSources();
			}
		}
		ASPCore2Program current = programBuilder.build();
		ASPCore2ProgramBuilder rebuilt = Programs.builder();
		Set<String> present = new HashSet<>();
		List<at.ac.tuwien.kr.alpha.api.programs.rules.Rule<at.ac.tuwien.kr.alpha.api.programs.rules.heads.Head>> kept = new ArrayList<>();
		for (at.ac.tuwien.kr.alpha.api.programs.rules.Rule<at.ac.tuwien.kr.alpha.api.programs.rules.heads.Head> r : current.getRules()) {
			if (texts.contains(r.toString())) {
				present.add(r.toString());
			} else {
				kept.add(r);
			}
		}
		rebuilt.addFacts(current.getFacts());
		rebuilt.addRules(kept);
		rebuilt.addInlineDirectives(current.getInlineDirectives());
		rebuilt.addTestCases(current.getTestCases());
		this.programBuilder = rebuilt;
		// A not yet applied fragment loses the rule too (it was added before this retraction).
		for (int i = 0; i < pendingRuleFragments.size(); i++) {
			ASPCore2Program fragment = pendingRuleFragments.get(i);
			ASPCore2ProgramBuilder filtered = Programs.builder();
			filtered.addFacts(fragment.getFacts());
			for (at.ac.tuwien.kr.alpha.api.programs.rules.Rule<at.ac.tuwien.kr.alpha.api.programs.rules.heads.Head> r : fragment.getRules()) {
				if (!texts.contains(r.toString())) {
					filtered.addRule(r);
				}
			}
			filtered.addInlineDirectives(fragment.getInlineDirectives());
			filtered.addTestCases(fragment.getTestCases());
			pendingRuleFragments.set(i, filtered.build());
		}
		if (grounder != null) {
			for (String text : texts) {
				if (appliedSources.containsKey(text)) {
					pendingRuleRetractions.add(text);
				}
			}
		}
		return present.size();
	}

	/** Texts of the compiled rules that normalizing this source rule on its own yields (cached). */
	private Set<String> compiledTexts(at.ac.tuwien.kr.alpha.api.programs.rules.Rule<at.ac.tuwien.kr.alpha.api.programs.rules.heads.Head> source) {
		return compiledTextsOfSource.computeIfAbsent(source.toString(), k -> {
			NormalProgram normalized = alpha.normalizeProgram(Programs.builder().addRule(source).build());
			CompiledProgram compiled = alpha.performInternalProgramConstructionWithoutStratifiedEval(normalized);
			Set<String> out = new HashSet<>();
			if (!compiled.getFacts().isEmpty()) {
				// Facts made by normalization (aggregate encodings) are not traced; this entry makes the check below fail.
				out.add("<facts from normalization>");
			}
			for (CompiledRule r : compiled.getRules()) {
				out.add(r.toString());
			}
			return out;
		});
	}

	/**
	 * The ownership argument of {@link #removeRules} needs the grounder's rules to be exactly the union of what the
	 * applied source rules normalize to one by one. Checked before anything is changed.
	 */
	private void checkCompiledRulesMatchSources() {
		Set<String> expected = new HashSet<>();
		for (at.ac.tuwien.kr.alpha.api.programs.rules.Rule<at.ac.tuwien.kr.alpha.api.programs.rules.heads.Head> source : appliedSources.values()) {
			expected.addAll(compiledTexts(source));
		}
		Set<String> known = new HashSet<>();
		for (CompiledRule r : grounder.getKnownNonGroundRules()) {
			known.add(r.toString());
		}
		if (!expected.equals(known)) {
			throw new UnsupportedOperationException("rule retraction is not supported in this session: its compiled rules cannot "
					+ "be traced back to source rules (aggregates are rewritten with fresh names each time)");
		}
	}

	/** Rule retraction, at the start of an incremental solve (before this shot's fragments are applied). */
	private void applyPendingRuleRetractions() {
		if (pendingRuleRetractions.isEmpty()) {
			return;
		}
		checkCompiledRulesMatchSources();
		Set<String> toRemove = new HashSet<>();
		for (String text : pendingRuleRetractions) {
			toRemove.addAll(compiledTexts(appliedSources.get(text)));
		}
		for (String text : pendingRuleRetractions) {
			appliedSources.remove(text);
		}
		pendingRuleRetractions.clear();
		for (at.ac.tuwien.kr.alpha.api.programs.rules.Rule<at.ac.tuwien.kr.alpha.api.programs.rules.heads.Head> source : appliedSources.values()) {
			toRemove.removeAll(compiledTexts(source));
		}
		List<CompiledRule> rules = new ArrayList<>();
		for (CompiledRule r : grounder.getKnownNonGroundRules()) {
			if (toRemove.contains(r.toString())) {
				rules.add(r);
			}
		}
		// The retraction reset drops every learned nogood, even if no compiled rule goes (all were shared).
		ruleRetractionThisShot = true;
		retractionThisShot = true;
		if (rules.isEmpty()) {
			return;
		}
		// Learned nogoods derived through one of these rules' nogoods carry its bit and are dropped (tracking modes).
		pendingRuleBits.or(grounder.ruleBits(rules));
		// A bootstrap-program rule carries no provenance bit: what was learned through it is unmarked, so drop all.
		if (!grounder.allRulesTracked(rules)) {
			untrackedRuleRetracted = true;
		}
		Set<Integer> ids = grounder.retractRules(rules);
		// A nogood these rules share with an untracked rule (deduplicated into its bit-less copy) leaves unmarked
		// learned nogoods behind: drop all. Conservative: checks every id of these rules, removed or not.
		if (grounder.producedUntrackedNoGood(ids)) {
			untrackedRuleRetracted = true;
		}
		List<at.ac.tuwien.kr.alpha.core.common.NoGood> removedNoGoods = sessionGrounder.gcRetractedConstraintNoGoods(ids);
		// Whatever was learned through a removed nogood carries that nogood's own set. That set holds the bit of the
		// rule that produced it FIRST, which need not be one of the rules retracted now: an equal nogood of a second
		// rule was deduplicated into it and kept it alive past the first rule's retraction. Break those bits too.
		// alpha.test.unsoundRuleRetract=noRemovedDeps: UNSOUND fuzz control.
		if (!"noRemovedDeps".equals(UNSOUND_RULE_RETRACT)) {
			for (at.ac.tuwien.kr.alpha.core.common.NoGood removed : removedNoGoods) {
				if (removed.getRetractionDeps() != null) {
					pendingRuleBits.or(removed.getRetractionDeps());
				}
			}
		}
		pendingStructuralRemovals.addAll(removedNoGoods);
	}

	/**
	 * Retention {@code none} (see {@link at.ac.tuwien.kr.alpha.core.solver.RetractionDeps}): treat every warm shot like
	 * a retraction shot, i.e. drop all learned nogoods N_l at the shot boundary and carry only the structural nogoods
	 * N_s (plus grounder and atom store) across shots. Isolates the contribution of learned-nogood reuse.
	 */
	private static final boolean DROP_LEARNED_EVERY_SHOT = at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.NONE;

	AlphaSessionImpl(Alpha alpha) {
		this((AlphaImpl) alpha, null);
	}

	AlphaSessionImpl(Alpha alpha, ASPCore2Program initialProgram) {
		this((AlphaImpl) alpha, initialProgram);
	}

	private AlphaSessionImpl(AlphaImpl alpha, ASPCore2Program initialProgram) {
		this.alpha = alpha;
		this.programBuilder = Programs.builder();
		if (initialProgram != null) {
			this.programBuilder.accumulate(initialProgram);
		}
	}

	@Override
	public void add(String aspCode) {
		if (aspCode == null) {
			throw new NullPointerException("aspCode must not be null");
		}
		if (aspCode.isEmpty()) {
			return;
		}
		add(alpha.readProgramString(aspCode));
	}

	@Override
	public void add(ASPCore2Program program) {
		if (program == null) {
			throw new NullPointerException("program must not be null");
		}
		// Between-shot adds are restricted to facts and constraints. Adding a head-bearing rule whose
		// head predicate already has rules from a previous shot would weaken the existing head's support
		// and silently invalidate learned nogoods derived against it. Constraints (rules with no head)
		// only add restrictions and don't weaken anything — they are sound to add between shots.
		// Until learned-nogood provenance tracking lands, reject head-bearing rule extension; users
		// wanting to rewrite rules can call reset() first.
		if (atomStore != null && !HEAD_RULES) {
			for (at.ac.tuwien.kr.alpha.api.programs.rules.Rule<?> r : program.getRules()) {
				if (!r.isConstraint()) {
					throw new IllegalStateException(
							"AlphaSession.add only accepts facts and constraints after the first solve. "
							+ "Head-bearing rule extension between shots can silently invalidate learned "
							+ "nogoods derived against the previous head support. Call reset() to discard "
							+ "accumulated state and start fresh, then add the new rule in the initial "
							+ "program.");
				}
			}
		}
		if (atomStore != null && !program.getRules().isEmpty()) {
			// A rule that cannot be grounded (unsafe) would otherwise only fail at the next solve(), and keep failing
			// (removeRules too) until reset(). Reject it here, before the session state changes.
			try {
				NormalProgram normalized = alpha.normalizeProgram(Programs.builder().addRules(program.getRules()).build());
				for (CompiledRule r : alpha.performInternalProgramConstructionWithoutStratifiedEval(normalized).getRules()) {
					r.getGroundingInfo().computeGroundingOrders();
				}
			} catch (RuntimeException e) {
				throw new IllegalArgumentException("rejected, the session is unchanged: " + e.getMessage(), e);
			}
		}
		programBuilder.accumulate(program);
		// If any of the added facts are currently scheduled for retraction, drop them from the
		// retraction set — the add wins (and the user just re-asserted them).
		if (!pendingRetractions.isEmpty()) {
			for (Atom fact : program.getFacts()) {
				pendingRetractions.removeAll(expandIntervals(fact));
			}
		}
		if (atomStore == null) {
			// No persistent state yet; nothing to track.
			return;
		}
		// Facts with interval terms (d(1..3).) must be expanded by normalization: send them the rule-fragment way.
		boolean needsNormalization = program.getFacts().stream().anyMatch(f -> f.getTerms().stream()
				.anyMatch(t -> t instanceof at.ac.tuwien.kr.alpha.api.programs.terms.IntervalTerm));
		if (program.getRules().isEmpty() && !needsNormalization) {
			pendingFacts.addAll(program.getFacts());
		} else {
			// Constraints-only fragment (head-bearing rules were blocked above). Route through the
			// rule-fragment path so the grounder's pendingFixedRules picks them up on next solve.
			pendingRuleFragments.add(program);
		}
	}

	@Override
	public void removeFacts(Atom fact) {
		if (fact == null) {
			throw new NullPointerException("fact must not be null");
		}
		recordRetraction(java.util.Collections.singletonList(fact));
	}

	@Override
	public void removeFacts(Iterable<Atom> facts) {
		if (facts == null) {
			throw new NullPointerException("facts must not be null");
		}
		recordRetraction(facts);
	}

	@Override
	public void removeFacts(String aspCode) {
		if (aspCode == null) {
			throw new NullPointerException("aspCode must not be null");
		}
		if (aspCode.isEmpty()) {
			return;
		}
		ASPCore2Program parsed = alpha.readProgramString(aspCode);
		if (!parsed.getRules().isEmpty()) {
			throw new IllegalArgumentException(
					"removeFacts only accepts fact-only fragments; the supplied code contains "
							+ parsed.getRules().size() + " rule(s).");
		}
		recordRetraction(parsed.getFacts());
	}

	@Override
	public void removeFacts(ASPCore2Program program) {
		if (program == null) {
			throw new NullPointerException("program must not be null");
		}
		recordRetraction(program.getFacts());
	}

	/**
	 * Ground facts denoted by a fact atom: d(1..3) gives d(1), d(2), d(3); a fact without top-level interval
	 * terms denotes itself. Retraction works on ground facts, the way the grounder holds them.
	 */
	static List<Atom> expandIntervals(Atom fact) {
		List<List<at.ac.tuwien.kr.alpha.api.programs.terms.Term>> tuples = new ArrayList<>();
		tuples.add(new ArrayList<>());
		boolean hasInterval = false;
		for (at.ac.tuwien.kr.alpha.api.programs.terms.Term t : fact.getTerms()) {
			List<at.ac.tuwien.kr.alpha.api.programs.terms.Term> values = new ArrayList<>();
			if (t instanceof at.ac.tuwien.kr.alpha.api.programs.terms.IntervalTerm) {
				hasInterval = true;
				at.ac.tuwien.kr.alpha.api.programs.terms.IntervalTerm it = (at.ac.tuwien.kr.alpha.api.programs.terms.IntervalTerm) t;
				int lo = intBound(it.getLowerBound(), fact), hi = intBound(it.getUpperBound(), fact);
				for (int i = lo; i <= hi; i++) {
					values.add(at.ac.tuwien.kr.alpha.commons.programs.terms.Terms.newConstant(i));
				}
			} else {
				values.add(t);
			}
			List<List<at.ac.tuwien.kr.alpha.api.programs.terms.Term>> next = new ArrayList<>();
			for (List<at.ac.tuwien.kr.alpha.api.programs.terms.Term> prefix : tuples) {
				for (at.ac.tuwien.kr.alpha.api.programs.terms.Term v : values) {
					List<at.ac.tuwien.kr.alpha.api.programs.terms.Term> tuple = new ArrayList<>(prefix);
					tuple.add(v);
					next.add(tuple);
				}
			}
			tuples = next;
		}
		if (!hasInterval) {
			return java.util.Collections.singletonList(fact);
		}
		List<Atom> result = new ArrayList<>();
		for (List<at.ac.tuwien.kr.alpha.api.programs.terms.Term> tuple : tuples) {
			result.add(at.ac.tuwien.kr.alpha.commons.programs.atoms.Atoms.newBasicAtom(fact.getPredicate(), tuple));
		}
		return result;
	}

	private static int intBound(at.ac.tuwien.kr.alpha.api.programs.terms.Term bound, Atom fact) {
		if (bound instanceof at.ac.tuwien.kr.alpha.api.programs.terms.ConstantTerm
				&& ((at.ac.tuwien.kr.alpha.api.programs.terms.ConstantTerm<?>) bound).getObject() instanceof Integer) {
			return (Integer) ((at.ac.tuwien.kr.alpha.api.programs.terms.ConstantTerm<?>) bound).getObject();
		}
		throw new UnsupportedOperationException("interval bound is not an integer constant in fact " + fact);
	}

	private void recordRetraction(Iterable<Atom> requested) {
		List<Atom> facts = new ArrayList<>();
		for (Atom fact : requested) {
			facts.addAll(expandIntervals(fact));
		}
		for (Atom fact : facts) {
			pendingRetractions.add(fact);
			// Also strip from any not-yet-applied pending fact deltas. Otherwise a fact added then
			// removed in the same session-between-solves window would still be pushed into the
			// persistent grounder before the rebuild path runs.
			pendingFacts.removeIf(f -> f.equals(fact));
		}
		// A fact may also sit in a not-yet-applied rule fragment (a fragment with rules goes to pendingRuleFragments
		// as a whole). Retractions are applied before fragments, so it would otherwise re-enter the grounder.
		if (!pendingRuleFragments.isEmpty()) {
			Set<Atom> retracted = new HashSet<>();
			facts.forEach(retracted::add);
			for (int i = 0; i < pendingRuleFragments.size(); i++) {
				ASPCore2Program fragment = pendingRuleFragments.get(i);
				ASPCore2ProgramBuilder filtered = Programs.builder();
				for (Atom f : fragment.getFacts()) {
					if (!retracted.contains(f)) {
						filtered.addFact(f);
					}
				}
				filtered.addRules(fragment.getRules());
				filtered.addInlineDirectives(fragment.getInlineDirectives());
				filtered.addTestCases(fragment.getTestCases());
				pendingRuleFragments.set(i, filtered.build());
			}
		}
	}

	@Override
	public ASPCore2Program getProgram() {
		return Programs.builder().accumulate(programBuilder.build()).build();
	}

	@Override
	public Stream<AnswerSet> solve() {
		return solve(InputConfig.DEFAULT_FILTER);
	}

	@Override
	public Stream<AnswerSet> solve(Predicate<at.ac.tuwien.kr.alpha.api.programs.Predicate> filter) {
		if (!pendingRetractions.isEmpty()) {
			// Apply retractions grounder-side (filter the program builder, drop the retracted facts' unit
			// nogoods, mark the shot). The live solver is kept; the incremental path below retracts in place.
			applyPendingRetractions();
		}
		final boolean filterChanged = lastFilter != null && lastFilter != filter;
		// A previous shot that ended in UNSAT, even one proven at decision level 0, keeps the live solver: the
		// nogoods that the level-0 conflict left out of the store are kept aside by the solver and added at the
		// start of the next search, and the warm reset clears the whole trail anyway.
		final boolean grounderUsable = atomStore != null && !filterChanged;

		Solver solver;
		if (!grounderUsable) {
			// Rebuild path — the only non-incremental path. Taken on the first solve, after {@link #reset},
			// and on a change of the answer-set filter. Fresh atom store + grounder + solver; the
			// SessionGrounder replays the cumulative structural state into the fresh solver.
			rebuildPersistentState(filter);
			sessionGrounder.armForReplay();
			solver = SolverFactory.getInstance(alpha.getSystemConfig(), atomStore, sessionGrounder);
			if (!(solver instanceof DefaultSolver)) {
				throw new IllegalStateException(
						"AlphaSession (incremental mode) requires the 'default' solver; configured solver is "
						+ solver.getClass().getSimpleName() + ".");
			}
			liveSolver = solver;
			if (at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.CLOSED_WORLD_FOUNDEDNESS) {
				// alpha.test.unsound=foundednessNoCondition: UNSOUND fuzz control (foundedness nogoods never dropped).
				((DefaultSolver) liveSolver).setFoundednessCondition(at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.UNSOUND_FOUNDEDNESS_NO_CONDITION
						? new java.util.BitSet() : supportPredicates);
				if (FOUNDEDNESS_CONE) {
					((DefaultSolver) liveSolver).setFoundednessCone(this::foundednessCone);
				}
			}
		} else {
			// Incremental path — every warm shot. Push new rules/facts, then either warm-start (monotone
			// add-only shot: keep trail + learned nogoods + VSIDS, reset to dl 0) or, if a fact was retracted
			// this shot, retract in place (clear the trail, drop learned nogoods, re-assert surviving units).
			// Either way the grounder, the nogood store, and VSIDS are kept — no re-ingest, no rebuild.
			applyPendingRuleRetractions();
			List<CompiledRule> newRules = applyPendingRuleFragments();
			Set<at.ac.tuwien.kr.alpha.api.programs.Predicate> changedFactPredicates = applyPendingFacts();
			grounder.selectiveWakeUpForNewFacts(changedFactPredicates);
			changedFactPredicates.addAll(fragmentFactPredicates);
			fragmentFactPredicates.clear();
			// EXPERIMENT (head-bearing rule addition): a new defining rule for p gives p new support exactly like a
			// new fact over p does, so it breaks the same conditions (completion nogoods of p, every foundedness
			// nogood whose condition mentions p, and what was learned through them).
			// alpha.test.unsoundHeadRulesNoBreak: UNSOUND fuzz control (rule addition breaks no condition).
			if (!Boolean.getBoolean("alpha.test.unsoundHeadRulesNoBreak")) {
				changedFactPredicates.addAll(fragmentHeadPredicates);
			}
			fragmentHeadPredicates.clear();
			if (!newRules.isEmpty()) {
				grounder.selectiveWakeUpForNewRules(newRules);
			}
			if (retractionThisShot || DROP_LEARNED_EVERY_SHOT) {
				// Retraction tears down the previous shot's enumeration nogoods AND drops all learned nogoods
				// from the store. Neither kind is in the grounder's dedup registry (see SessionGrounder#register),
				// so a constraint that grounds to a structurally-identical nogood is always emitted in its own right.
				// (Also taken on every shot under the N_s-only ablation switch, see DROP_LEARNED_EVERY_SHOT.)
				final boolean pendingStructuralRemovalsWereEmpty = pendingStructuralRemovals.isEmpty();
				// alpha.test.unsoundRuleRetract=keepNoGoods: UNSOUND fuzz control (retracted rules' nogoods stay in the solver).
				if (!pendingStructuralRemovals.isEmpty() && "keepNoGoods".equals(UNSOUND_RULE_RETRACT)) {
					pendingStructuralRemovals.clear();
				}
				if (!pendingStructuralRemovals.isEmpty()) {
					((DefaultSolver) liveSolver).removeStructuralNoGoods(pendingStructuralRemovals);
					pendingStructuralRemovals.clear();
				}
				java.util.BitSet retractedAtoms = sessionGrounder.drainRetractedUnitAtoms();
				if (retractedAtoms != null) {
					retractedAtoms.or(brokenByAddedFacts(changedFactPredicates));
					for (at.ac.tuwien.kr.alpha.api.programs.Predicate predicate : retractedFactPredicates) {
						retractedAtoms.set(at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.predicateRetractBit(predicate));
					}
				}
				retractedFactPredicates.clear();
				if (ruleRetractionThisShot && "keepLearned".equals(UNSOUND_RULE_RETRACT)) {
					// alpha.test.unsoundRuleRetract=keepLearned: UNSOUND fuzz control (learned nogoods survive rule retraction).
					((DefaultSolver) liveSolver).resetForNewShot(sessionGrounder.survivingUnitNoGoods());
				} else if (retractionThisShot && !DROP_LEARNED_EVERY_SHOT && retractedAtoms != null && !untrackedRuleRetracted
						&& (pendingStructuralRemovalsWereEmpty || ruleRetractionThisShot)) {
					// Structural removals only come from rule retraction, whose rule bits are broken here.
					retractedAtoms.or(pendingRuleBits);
					((DefaultSolver) liveSolver).retractInPlace(sessionGrounder.survivingUnitNoGoods(), retractedAtoms);
				} else {
					((DefaultSolver) liveSolver).retractInPlace(sessionGrounder.survivingUnitNoGoods());
				}
				retractionThisShot = false;
				ruleRetractionThisShot = false;
				pendingRuleBits.clear();
				untrackedRuleRetracted = false;
			} else {
				// Monotone (add-only) shot: full trail clear T ← ∅, purge the previous shot's enumeration and
				// foundedness-tainted (TRANSIENT-tagged) nogoods, keep the sound LEARNT nogoods for cross-shot
				// reuse, re-force the surviving units, and reset VSIDS. This is the dual of the retraction case:
				// a fact added this shot can found a previously-unfounded atom, so nothing foundedness-derived may
				// survive — the unconditional enumeration purge guarantees that. Structural nogoods are kept (no
				// re-ground), so this stays far cheaper than a full rebuild.
				java.util.BitSet broken = brokenByAddedFacts(changedFactPredicates);
				if (at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.CLOSED_WORLD && !broken.isEmpty()) {
					((DefaultSolver) liveSolver).resetForNewShot(sessionGrounder.survivingUnitNoGoods(), broken);
				} else {
					((DefaultSolver) liveSolver).resetForNewShot(sessionGrounder.survivingUnitNoGoods());
				}
			}
			solver = liveSolver;
		}
		// Cleared inside the live-solver branch; also clear here so a retraction that fell through to a
		// (re)build path does not leak the flag into the next shot.
		retractionThisShot = false;
		ruleRetractionThisShot = false;
		pendingRuleBits.clear();
		untrackedRuleRetracted = false;
		lastFilter = filter;

		// All shots share one live solver: a stream of an earlier shot must not drive it any more (it would
		// steal answer sets from, or see the state of, the newer shot). Using it fails loudly instead.
		final long generation = ++streamGeneration;
		java.util.Spliterator<AnswerSet> inner = solver.spliterator();
		java.util.Spliterator<AnswerSet> guarded = new java.util.Spliterators.AbstractSpliterator<AnswerSet>(Long.MAX_VALUE, inner.characteristics()) {
			@Override
			public boolean tryAdvance(java.util.function.Consumer<? super AnswerSet> action) {
				if (generation != streamGeneration) {
					throw new IllegalStateException("This answer-set stream belongs to an earlier solve() of the session; "
							+ "a later solve() or reset() has invalidated it.");
				}
				return inner.tryAdvance(action);
			}
		};
		Stream<AnswerSet> stream = StreamSupport.stream(guarded, false);
		return alpha.getSystemConfig().isSortAnswerSets() ? stream.sorted() : stream;
	}

	private long streamGeneration;

	/**
	 * Apply pending fact retractions.
	 *
	 * <ul>
	 *   <li><b>Session-mode</b> (grounder live): keep the grounder + atom store + cumulative structural
	 *       nogoods AND the live solver. Drop the retracted facts from the grounder's working memory
	 *       and from the cumulative replay's unit nogoods; record the retracted atom ids so the next
	 *       live-solver reset un-assigns them at dl 0 (with cascade through dependent derivations).
	 *       Structural nogoods stay valid because fact literals are not elided in session mode.</li>
	 *   <li><b>No persistent state yet</b>: nothing to do beyond filtering the programBuilder; the
	 *       first solve will build the (already-filtered) program from scratch.</li>
	 * </ul>
	 *
	 * In both cases, {@code programBuilder} is rebuilt so that {@link #getProgram()} and subsequent
	 * full rebuilds see the post-retraction program.
	 */
	private void applyPendingRetractions() {
		// Always update programBuilder so getProgram() and any future full rebuild see the right state.
		ASPCore2Program current = programBuilder.build();
		ASPCore2ProgramBuilder rebuilt = Programs.builder();
		for (Atom fact : current.getFacts()) {
			List<Atom> ground = expandIntervals(fact);
			if (ground.size() == 1 && ground.get(0) == fact) {
				if (!pendingRetractions.contains(fact)) {
					rebuilt.addFact(fact);
				}
			} else if (ground.stream().anyMatch(pendingRetractions::contains)) {
				// Split an interval fact that is partly retracted into its surviving ground facts.
				for (Atom g : ground) {
					if (!pendingRetractions.contains(g)) {
						rebuilt.addFact(g);
					}
				}
			} else {
				rebuilt.addFact(fact);
			}
		}
		rebuilt.addRules(current.getRules());
		rebuilt.addInlineDirectives(current.getInlineDirectives());
		rebuilt.addTestCases(current.getTestCases());
		this.programBuilder = rebuilt;

		if (atomStore == null || grounder == null) {
			// No persistent state — next solve will full-build from the freshly-filtered programBuilder.
			this.pendingRetractions.clear();
			return;
		}

		// AlphaInc retract_F (Algorithm 1 case retract_F & Lemma 2 of "Boosting ASP by Incremental Lazy
		// Grounding"): remove each retracted fact's unit nogood {Ff}_1 from the structural store N_s and drop
		// ALL learned nogoods N_l — a learned resolvent may have been derived through {Ff}_1 and would be
		// unsound once f is gone (learning cannot be carried across a retraction).
		// Session-mode retraction: keep the grounder + atom store + all cumulative structural nogoods AND
		// the live solver. Drop only the retracted facts' unit nogoods from the grounder's cumulative
		// recording, and mark the shot so the live-solver path retracts in place: it clears the trail
		// (making every kept watch trivially valid — no re-ingest), drops all learned nogoods (any may be
		// unsound in the reduced program), and re-asserts the surviving units. VSIDS is preserved for free
		// (same solver object). Dead structural nogoods stay inert; re-adding a fact re-activates them.
		for (Atom fact : pendingRetractions) {
			retractedFactPredicates.add(fact.getPredicate());
		}
		Set<Integer> droppedFactUnitNoGoodIds = grounder.retractFacts(pendingRetractions);
		this.pendingRetractions.clear();
		if (droppedFactUnitNoGoodIds.isEmpty()) {
			// Phantom retraction (every "removed" fact had never been asserted): nothing to invalidate.
			return;
		}
		this.sessionGrounder.gcRetractedState(droppedFactUnitNoGoodIds);
		this.retractionThisShot = true;
	}

	private Set<at.ac.tuwien.kr.alpha.api.programs.Predicate> applyPendingFacts() {
		Set<at.ac.tuwien.kr.alpha.api.programs.Predicate> changedFactPredicates = new HashSet<>();
		if (!pendingFacts.isEmpty()) {
			for (Atom fact : pendingFacts) {
				changedFactPredicates.add(fact.getPredicate());
			}
			grounder.extendWithFacts(pendingFacts);
			pendingFacts.clear();
		}
		return changedFactPredicates;
	}

	/**
	 * Compile each pending rule fragment (parse → normalise → InternalProgram) and push its rules
	 * + any embedded facts into the persistent grounder. Returns the list of newly-added compiled
	 * rules so the caller can wake up affected predicates.
	 */
	/** EXPERIMENT (closed-world retention): predicates of facts that arrived inside rule fragments this shot. */
	private final Set<at.ac.tuwien.kr.alpha.api.programs.Predicate> fragmentFactPredicates = new HashSet<>();

	/**
	 * EXPERIMENT ({@code -Dalpha.session.headRules=true}): accept head-bearing rules between shots. Monotone rule
	 * addition: rule-local structural nogoods and everything learned from them are kept; conditions over the new
	 * rule's head predicate are broken as by an added fact.
	 */
	static final boolean HEAD_RULES = Boolean.getBoolean("alpha.session.headRules");

	/** EXPERIMENT (head-bearing rule addition): head predicates of rules added this shot. */
	private final Set<at.ac.tuwien.kr.alpha.api.programs.Predicate> fragmentHeadPredicates = new HashSet<>();

	/** Predicates of facts retracted since the last shot (closed-world foundedness conditions they break). */
	private final Set<at.ac.tuwien.kr.alpha.api.programs.Predicate> retractedFactPredicates = new HashSet<>();

	/**
	 * Closed-world retention with a foundedness cone (-Dalpha.session.foundednessCone=true): a foundedness nogood for
	 * an atom over p is a statement about the ground rules with heads in the dependency cone of p (p and, transitively,
	 * every predicate in a positive or negative body of a rule with its head in the cone) and about the facts over cone
	 * predicates. Nothing outside the cone can give or take support from p's atoms, so the nogood stays valid until a
	 * fact over a cone predicate is added or retracted, or a rule with its head in the cone is added (that rule's head
	 * bit is broken like an added fact's; any predicate a new rule pulls into a cone is reached only through a head in
	 * the cone). Rule retraction only removes support. The cone replaces the global {@link #supportPredicates}.
	 * The edge set only grows (a retracted rule's edges stay): an over-approximation, so still sound.
	 */
	static final boolean FOUNDEDNESS_CONE = Boolean.getBoolean("alpha.session.foundednessCone");

	/** Head predicate -> predicates in positive and negative bodies of its head-bearing rules. Never shrinks. */
	private final java.util.Map<at.ac.tuwien.kr.alpha.api.programs.Predicate, Set<at.ac.tuwien.kr.alpha.api.programs.Predicate>> dependencyEdges = new java.util.HashMap<>();
	private final java.util.Map<at.ac.tuwien.kr.alpha.api.programs.Predicate, java.util.BitSet> coneMemo = new java.util.HashMap<>();

	private void recordDependencyEdges(CompiledRule rule) {
		Set<at.ac.tuwien.kr.alpha.api.programs.Predicate> body = dependencyEdges.computeIfAbsent(rule.getHeadAtom().getPredicate(), k -> new HashSet<>());
		for (at.ac.tuwien.kr.alpha.api.programs.literals.Literal literal : rule.getPositiveBody()) {
			body.add(literal.getPredicate());
		}
		// alpha.test.unsound=positiveCone: UNSOUND fuzz control (support moving along negation is ignored).
		if (!"positiveCone".equals(System.getProperty("alpha.test.unsound"))) {
			for (at.ac.tuwien.kr.alpha.api.programs.literals.Literal literal : rule.getNegativeBody()) {
				body.add(literal.getPredicate());
			}
		}
		coneMemo.clear();
	}

	/** The add and retract bits of every predicate in p's dependency cone (see {@link #FOUNDEDNESS_CONE}). */
	private java.util.BitSet foundednessCone(at.ac.tuwien.kr.alpha.api.programs.Predicate start) {
		return coneMemo.computeIfAbsent(start, st -> {
			java.util.BitSet bits = new java.util.BitSet();
			java.util.ArrayDeque<at.ac.tuwien.kr.alpha.api.programs.Predicate> todo = new java.util.ArrayDeque<>();
			Set<at.ac.tuwien.kr.alpha.api.programs.Predicate> seen = new HashSet<>();
			todo.add(st);
			seen.add(st);
			while (!todo.isEmpty()) {
				at.ac.tuwien.kr.alpha.api.programs.Predicate p = todo.poll();
				bits.set(at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.predicateBit(p));
				bits.set(at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.predicateRetractBit(p));
				// alpha.test.unsound=shallowCone: UNSOUND fuzz control (the cone is only the atom's own predicate).
				if ("shallowCone".equals(System.getProperty("alpha.test.unsound"))) {
					break;
				}
				for (at.ac.tuwien.kr.alpha.api.programs.Predicate q : dependencyEdges.getOrDefault(p, java.util.Collections.emptySet())) {
					if (seen.add(q)) {
						todo.add(q);
					}
				}
			}
			return bits;
		});
	}

	/** Predicate bits of all predicates occurring in head-bearing rules (see rebuildPersistentState). */
	private java.util.BitSet supportPredicates;

	private List<CompiledRule> applyPendingRuleFragments() {
		List<CompiledRule> allNewRules = new ArrayList<>();
		if (pendingRuleFragments.isEmpty()) {
			return allNewRules;
		}
		for (ASPCore2Program fragment : pendingRuleFragments) {
			for (at.ac.tuwien.kr.alpha.api.programs.rules.Rule<at.ac.tuwien.kr.alpha.api.programs.rules.heads.Head> r : fragment.getRules()) {
				appliedSources.put(r.toString(), r);
			}
			NormalProgram normalized = alpha.normalizeProgram(fragment);
			InternalProgram intern = (InternalProgram) alpha.performInternalProgramConstructionWithoutStratifiedEval(normalized);
			grounder.extendWithRules(intern.getRules());
			allNewRules.addAll(intern.getRules());
			for (CompiledRule rule : intern.getRules()) {
				if (rule.isConstraint()) {
					continue;
				}
				// Closed-world condition set grows with the program (see rebuildPersistentState); the shared BitSet
				// is cloned into each foundedness nogood at creation, so this only affects future ones.
				recordDependencyEdges(rule);
				markSupportPredicate(rule.getHeadAtom().getPredicate());
				for (at.ac.tuwien.kr.alpha.api.programs.literals.Literal literal : rule.getPositiveBody()) {
					markSupportPredicate(literal.getPredicate());
				}
				for (at.ac.tuwien.kr.alpha.api.programs.literals.Literal literal : rule.getNegativeBody()) {
					markSupportPredicate(literal.getPredicate());
				}
				fragmentHeadPredicates.add(rule.getHeadAtom().getPredicate());
			}
			// The expanded facts (getFactsByPredicate evaluates intervals such as d(1..3)), not the raw getFacts().
			List<Atom> facts = new ArrayList<>();
			for (java.util.Map.Entry<at.ac.tuwien.kr.alpha.api.programs.Predicate, java.util.LinkedHashSet<at.ac.tuwien.kr.alpha.commons.substitutions.Instance>> e
					: intern.getFactsByPredicate().entrySet()) {
				for (at.ac.tuwien.kr.alpha.commons.substitutions.Instance instance : e.getValue()) {
					facts.add(at.ac.tuwien.kr.alpha.commons.programs.atoms.Atoms.newBasicAtom(e.getKey(), instance.terms));
				}
			}
			if (!facts.isEmpty()) {
				grounder.extendWithFacts(facts);
				for (Atom fact : facts) {
					fragmentFactPredicates.add(fact.getPredicate());
				}
			}
		}
		pendingRuleFragments.clear();
		return allNewRules;
	}

	@Override
	public void reset() {
		streamGeneration++;
		this.programBuilder = Programs.builder();
		this.atomStore = null;
		this.grounder = null;
		this.sessionGrounder = null;
		this.liveSolver = null;
		this.pendingFacts.clear();
		this.pendingRuleFragments.clear();
		this.pendingRetractions.clear();
		this.lastFilter = null;
		this.appliedSources.clear();
		this.pendingRuleRetractions.clear();
		this.pendingStructuralRemovals.clear();
		this.ruleRetractionThisShot = false;
		pendingRuleBits.clear();
		untrackedRuleRetracted = false;
	}

	/** Closed-world retention: an added or a retracted fact over this predicate breaks the foundedness condition. */
	private void markSupportPredicate(at.ac.tuwien.kr.alpha.api.programs.Predicate predicate) {
		supportPredicates.set(at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.predicateBit(predicate));
		supportPredicates.set(at.ac.tuwien.kr.alpha.core.solver.RetractionDeps.predicateRetractBit(predicate));
	}

	private void rebuildPersistentState(Predicate<at.ac.tuwien.kr.alpha.api.programs.Predicate> filter) {
		ASPCore2Program program = programBuilder.build();
		NormalProgram normalized = alpha.normalizeProgram(program);
		// IMPORTANT: stratified evaluation prunes rules whose heads it pre-derives into facts. That
		// breaks incremental state retention because newly-added facts can no longer trigger those
		// rules (they're gone). For session-level use we keep the rules in the compiled program and
		// let the lazy grounder fire them on demand.
		CompiledProgram compiled = alpha.performInternalProgramConstructionWithoutStratifiedEval(normalized);
		// EXPERIMENT (closed-world retention of foundedness nogoods): a foundedness nogood stays valid only while no
		// atom can gain support. Support moves BOTH ways along negation: adding mark(c) under `b(X) :- ..., not mark(X)`
		// removes b(c)'s support, which can give support to anything that depends on `not b(c)` (directly, or through
		// an even loop such as in/out). So ANY added or retracted fact over a predicate occurring anywhere in a
		// head-bearing rule (head, positive or negative body) breaks the condition; only predicates that occur in
		// constraints alone never do (head-bearing rules cannot be added to a live session). Found by RetentionFuzz
		// (experiments/fuzz/traces/closedworld-negbody-add.txt): the earlier rule "add over head or positive body,
		// retract over negative body" missed both directions.
		this.supportPredicates = new java.util.BitSet();
		dependencyEdges.clear();
		coneMemo.clear();
		for (at.ac.tuwien.kr.alpha.core.programs.rules.CompiledRule rule : compiled.getRules()) {
			if (rule.isConstraint()) {
				continue;
			}
			recordDependencyEdges(rule);
			markSupportPredicate(rule.getHeadAtom().getPredicate());
			for (at.ac.tuwien.kr.alpha.api.programs.literals.Literal literal : rule.getPositiveBody()) {
				markSupportPredicate(literal.getPredicate());
			}
			for (at.ac.tuwien.kr.alpha.api.programs.literals.Literal literal : rule.getNegativeBody()) {
				markSupportPredicate(literal.getPredicate());
			}
		}

		this.atomStore = new AtomStoreImpl();
		SystemConfig cfg = alpha.getSystemConfig();
		GrounderHeuristicsConfiguration heur = GrounderHeuristicsConfiguration
				.getInstance(cfg.getGrounderToleranceConstraints(), cfg.getGrounderToleranceRules());
		heur.setAccumulatorEnabled(cfg.isGrounderAccumulatorEnabled());

		// Session mode: facts are materialized as real atoms in the AtomStore, with unit nogoods forcing
		// them TRUE, rather than elided from generated nogoods. This makes structural nogoods valid for
		// any subset of seen facts — the prerequisite for fact retraction without re-grounding.
		this.grounder = new NaiveGrounder(compiled, atomStore, filter, heur, cfg.isDebugInternalChecks(), true);
		this.sessionGrounder = new SessionGrounder(grounder);
		this.liveSolver = null;

		this.pendingFacts.clear();
		this.pendingRuleFragments.clear();
		// The grounder now holds exactly the program's rules; retractions recorded before are already in it.
		this.appliedSources.clear();
		for (at.ac.tuwien.kr.alpha.api.programs.rules.Rule<at.ac.tuwien.kr.alpha.api.programs.rules.heads.Head> r : program.getRules()) {
			this.appliedSources.put(r.toString(), r);
		}
		this.pendingRuleRetractions.clear();
		this.pendingStructuralRemovals.clear();
		this.ruleRetractionThisShot = false;
		pendingRuleBits.clear();
		untrackedRuleRetracted = false;
	}
}
