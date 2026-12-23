package at.ac.tuwien.kr.alpha.core.grounder.structure;

import static at.ac.tuwien.kr.alpha.commons.util.Util.oops;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import at.ac.tuwien.kr.alpha.api.programs.Predicate;
import at.ac.tuwien.kr.alpha.api.programs.atoms.Atom;
import at.ac.tuwien.kr.alpha.api.programs.atoms.BasicAtom;
import at.ac.tuwien.kr.alpha.api.programs.literals.ComparisonLiteral;
import at.ac.tuwien.kr.alpha.api.programs.literals.Literal;
import at.ac.tuwien.kr.alpha.api.programs.terms.ConstantTerm;
import at.ac.tuwien.kr.alpha.api.programs.terms.Term;
import at.ac.tuwien.kr.alpha.api.programs.terms.VariableTerm;
import at.ac.tuwien.kr.alpha.commons.Predicates;
import at.ac.tuwien.kr.alpha.commons.programs.atoms.Atoms;
import at.ac.tuwien.kr.alpha.commons.substitutions.Instance;
import at.ac.tuwien.kr.alpha.commons.substitutions.Unifier;
import at.ac.tuwien.kr.alpha.core.common.Assignment;
import at.ac.tuwien.kr.alpha.core.common.AtomStore;
import at.ac.tuwien.kr.alpha.core.grounder.Unification;
import at.ac.tuwien.kr.alpha.core.programs.CompiledProgram;
import at.ac.tuwien.kr.alpha.core.programs.rules.CompiledRule;
import at.ac.tuwien.kr.alpha.core.solver.ThriceTruth;

/**
 * Copyright (c) 2018-2020, the Alpha Team.
 */
public class AnalyzeUnjustified {
	private static final Logger LOGGER = LoggerFactory.getLogger(AnalyzeUnjustified.class);
	/**
	 * Defining rules per head predicate. A mutable copy of the program's map so that a session can add
	 * head-bearing rules between shots ({@link #addDefiningRule}); justification analysis must see every rule
	 * that can support an atom, or it derives foundedness nogoods that are too strong.
	 */
	private final Map<Predicate, LinkedHashSet<CompiledRule>> definingRules = new java.util.HashMap<>();
	private final AtomStore atomStore;
	private final Map<Predicate, LinkedHashSet<Instance>> factsFromProgram;
	private int renamingCounter;
	private int padDepth;

	public AnalyzeUnjustified(CompiledProgram programAnalysis, AtomStore atomStore, Map<Predicate, LinkedHashSet<Instance>> factsFromProgram) {
		for (Map.Entry<Predicate, LinkedHashSet<CompiledRule>> e : programAnalysis.getPredicateDefiningRules().entrySet()) {
			definingRules.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
		}
		this.atomStore = atomStore;
		this.factsFromProgram = factsFromProgram;
		padDepth = 0;
	}

	/** Session mode: a head-bearing rule added between shots becomes a possible support. */
	public void addDefiningRule(CompiledRule rule) {
		definingRules.computeIfAbsent(rule.getHeadAtom().getPredicate(), k -> new LinkedHashSet<>()).add(rule);
	}

	/** Session mode: a retracted rule no longer supports anything. */
	public void removeDefiningRule(CompiledRule rule) {
		LinkedHashSet<CompiledRule> rules = definingRules.get(rule.getHeadAtom().getPredicate());
		if (rules != null) {
			rules.remove(rule);
		}
	}

	private Map<Predicate, List<Atom>> assignedAtoms;

	public Set<Literal> analyze(int atomToJustify, Assignment currentAssignment) {
		padDepth = 0;
		Atom atom = atomStore.get(atomToJustify);
		if (!(atom instanceof BasicAtom)) {
			throw oops("Starting atom must be a BasicAtom, but received: " + atom + " of type: " + atom.getClass());
		}
		//@formatter:off
		// Calling code must make sure it is a BasicAtom and take precautions.
		// Potential solutions:
		// If atom instanceof RuleAtom and atom is MBT, then the corresponding rule body has a BasicAtom that is MBT.
		// If atom instanceof ChoiceAtom and atom is MBT, then the corresponding rule body has a BasicAtom that is MBT.
		// If atom instanceof RuleAtom and atom is FALSE, then this comes from a violated constraint in the end and the corresponding rule body can be taken as the single rule deriving the RuleAtom.
		//@formatter:on
		assignedAtoms = new LinkedHashMap<>();
		for (int i = 1; i <= atomStore.getMaxAtomId(); i++) {
			ThriceTruth truth = currentAssignment.getTruth(i);
			if (truth == null) {
				continue;
			}
			Atom assignedAtom = atomStore.get(i);
			assignedAtoms.putIfAbsent(assignedAtom.getPredicate(), new ArrayList<>());
			assignedAtoms.get(assignedAtom.getPredicate()).add(assignedAtom);
		}
		return analyze((BasicAtom) atom, currentAssignment);
	}

	private Set<Literal> analyze(BasicAtom atom, Assignment currentAssignment) {
		log("Starting analyze, current assignment is: {}", currentAssignment);
		LinkedHashSet<Literal> vL = new LinkedHashSet<>();
		LinkedHashSet<LitSet> vToDo = new LinkedHashSet<>(Collections.singleton(new LitSet(atom, new LinkedHashSet<>())));
		LinkedHashSet<LitSet> vDone = new LinkedHashSet<>();
		while (!vToDo.isEmpty()) {
			Iterator<LitSet> it = vToDo.iterator();
			LitSet x = it.next();
			it.remove();
			log("");
			log("Treating now: {}", x);
			vDone.add(x);
			ReturnExplainUnjust unjustRet = explainUnjust(x, currentAssignment);
			log("Additional ToDo: {}", unjustRet.vToDo);
			// Check each new LitSet if it does not already occur as done.
			for (LitSet todoLitSet : unjustRet.vToDo) {
				if (!vDone.contains(todoLitSet)) {
					vToDo.add(todoLitSet);
				}
			}
			vL.addAll(unjustRet.vL);
		}
		return vL;
	}

	private ReturnExplainUnjust explainUnjust(LitSet x, Assignment currentAssignment) {
		padDepth += 2;
		log("Begin explainUnjust(): {}", x);
		Atom p = x.getAtom();

		ReturnExplainUnjust ret = new ReturnExplainUnjust();

		// Construct set of all 'rules' such that head unifies with p.
		List<RuleAndUnifier> rulesUnifyingWithP = rulesHeadUnifyingWith(p);
		log("Rules unifying with {} are {}", p, rulesUnifyingWithP);
		rulesLoop: for (RuleAndUnifier ruleUnifier : rulesUnifyingWithP) {
			Unifier sigma = ruleUnifier.unifier;
			Set<Literal> bodyR = ruleUnifier.ruleBody;
			Atom sigmaHr = ruleUnifier.originalHead.substitute(sigma);
			log("Considering now: {}", ruleUnifier);
			Set<Unifier> vN = new LinkedHashSet<>(x.getComplementSubstitutions());
			for (Unifier sigmaN : vN) {
				if (Unification.instantiate(p.substitute(sigmaN), sigmaHr) != null) {
					log("Unifier is excluded by: {}", sigmaN);
					continue rulesLoop;
				}
			}
			Set<Unifier> vNp = new LinkedHashSet<>();
			for (Unifier substitution : vN) {
				Unifier merged = Unifier.mergeIntoLeft(substitution, sigma);
				// Ignore inconsistent merges.
				if (merged == null) {
					continue;
				}
				vNp.add(merged);
			}
			log("Adapting N to N'. Original N is {}", vN);
			log("Adapted N' is {}", vNp);
			log("Searching for falsified negated literals in the body: {}", bodyR);
			for (Literal lit : bodyR) {
				if (!lit.isNegated()) {
					continue;
				}
				Atom lb = lit.getAtom().substitute(sigma);
				log("Found: {}, searching falsifying ground instances of {} (with unifier from the head) now.", lit, lb);
				Iterator<Atom> assignedAtomsOverPredicate = getAssignedAtomsMatching(lb);
				while (assignedAtomsOverPredicate.hasNext()) {
					Atom lg = assignedAtomsOverPredicate.next();
					log("Considering: {}", lg);
					if (atomStore.contains(lg)) {
						int atomId = atomStore.get(lg);
						if (!currentAssignment.getTruth(atomId).toBoolean()) {
							log("{} is not assigned TRUE or MBT. Skipping.", lg);
							continue;
						}
					} // Note: in case the atom is not in the atomStore, it came from a fact and hence is true.
					log("{} is TRUE or MBT.", lg);
					Unifier sigmagb = Unification.unifyAtoms(lg, lb);
					if (sigmagb == null) {
						log("{} does not unify with {}", lg, lb);
						continue;
					}
					log("Checking if {} is already covered.", lb);
					boolean isCovered = false;
					for (Unifier sigmaN : vN) {
						if (Unification.instantiate(p.substitute(sigmaN), sigmaHr.substitute(sigmagb)) != null) {
							log("{} is already covered by {}", lb, sigmaN);
							isCovered = true;
							break;
						}
					}
					if (!isCovered) {
						Unifier sigmacirc = new Unifier(sigma).extendWith(sigmagb);
						vNp.add(sigmacirc);
						log("Literal {} is not excluded and falsifies body literal {}", lg, lit);
						ret.vL.add(lg.toLiteral());
						log("Reasons extended by: {}", lg);
					}
				}

			}
			List<Literal> bodyPos = new ArrayList<>();
			for (Literal literal : bodyR) {
				if (!literal.isNegated()) {
					bodyPos.add(literal);
				}
			}
			log("Calling UnjustCover() for positive body.");
			ret.vToDo.addAll(unjustCover(bodyPos, Collections.singleton(sigma), vNp, currentAssignment));
		}
		log("End explainUnjust().");
		padDepth -= 2;
		return ret;
	}

	private Set<LitSet> unjustCover(List<Literal> vB, Set<Unifier> vY, Set<Unifier> vN, Assignment currentAssignment) {
		padDepth += 2;
		log("Begin UnjustCoverFixed()");
		log("Finding unjustified body literals in: {} / {} excluded {}", vB, vY, vN);
		Set<LitSet> ret = new LinkedHashSet<>();
		if (vB.isEmpty() || vY.isEmpty()) {
			log("End unjustCover().");
			padDepth -= 2;
			return Collections.emptySet();
		}
		int chosenLiteralPos = 0;
		// Find a body literal that is not a ComparisonLiteral, because these do not generate/have atoms assigned.
		for (int i = 0; i < vB.size(); i++) {
			if (!(vB.get(i) instanceof ComparisonLiteral)) { // TODO: Should this be FixedInterpretationLiteral instead??
				chosenLiteralPos = i;
				break;
			}
		}
		Atom b = vB.get(chosenLiteralPos).getAtom();
		// The exclusion test below, prepared once per exclusion: sigma always maps exactly the variables of b.
		List<Atom> genericAtoms = null;
		List<Atom> genericAtomsSubstituted = null;
		log("Picked literal from body is: {}", b);
		for (Unifier sigmaY : vY) {
			Atom bSigmaY = b.substitute(sigmaY);
			log("Treating substitution for: {}", bSigmaY);
			Set<Unifier> vYp = new LinkedHashSet<>();

			log("Checking atoms over predicate: {}", b.getPredicate());
			Iterator<Atom> assignedAtomsOverPredicate = getAssignedAtomsMatching(bSigmaY);
			atomLoop: while (assignedAtomsOverPredicate.hasNext()) {
				Atom atom = assignedAtomsOverPredicate.next();
				// Check that atom is justified/true.
				log("Checking atom: {}", atom);
				if (atomStore.contains(atom)) {
					int atomId = atomStore.get(atom);
					if (currentAssignment.getTruth(atomId) != ThriceTruth.TRUE) {
						log("Atom is not TRUE. Skipping.");
						continue;
					}
				} // Note: in case the atom is not in the atomStore, it came from a fact and hence is true.
				Unifier sigma = Unification.instantiate(b, atom);
				if (sigma == null) {
					log("Atom does not unify with picked body literal.");
					continue;
				}

				Atom bSigma = b.substitute(sigma);
				if (!bSigma.isGround()) {
					throw oops("Resulting atom is not ground.");
				}
				Set<VariableTerm> variablesOccurringInSigma = sigma.getMappedVariables();
				if (Unification.instantiate(bSigmaY, bSigma) != null) {
					if (genericAtoms == null) {
						genericAtoms = new ArrayList<>(vN.size());
						genericAtomsSubstituted = new ArrayList<>(vN.size());
						for (Unifier sigmaN : vN) {
							ArrayList<Term> occurringVariables = new ArrayList<>(variablesOccurringInSigma);
							occurringVariables.addAll(sigmaN.getMappedVariables());
							BasicAtom genericAtom = Atoms.newBasicAtom(Predicates.getPredicate("_", occurringVariables.size(), true), occurringVariables);
							genericAtoms.add(genericAtom);
							genericAtomsSubstituted.add(genericAtom.substitute(sigmaN).renameVariables("_analyzeTest"));
						}
					}
					for (int i = 0; i < genericAtoms.size(); i++) {
						if (Unification.instantiate(genericAtomsSubstituted.get(i), genericAtoms.get(i).substitute(sigma)) != null) {
							log("Atom is excluded by: {} via {}", genericAtomsSubstituted.get(i), sigma);
							continue atomLoop;
						}
					}
					log("Adding corresponding substitution to Y': {}", sigma);
					vYp.add(sigma);
				}
			}

			log("Unjustified body literals: {}", vYp);

			Set<Unifier> vYpUN = new LinkedHashSet<>();
			vYpUN.addAll(vYp);
			// An exclusion sigmaN only removes instances of b*sigmaY that it actually covers. If it is inconsistent
			// with sigmaY (e.g. sigmaN = {X->2} while sigmaY = {X->3}), it excludes nothing here; adding it anyway made
			// b*sigmaY look excluded whenever b*sigmaY does not mention the bound variable (LitSet#coversNothing), so a
			// rule instance that could still support the atom was dropped from the explanation and the justification
			// nogood came out too strong (lost answer sets). Likewise, sigmaN binding a variable that neither occurs in b
			// nor is fixed by sigmaY leaves other values of that variable open, so it excludes no atom of b either.
			// Dropping an exclusion only adds atoms to justify (more reasons, a weaker nogood), which is always sound.
			Set<VariableTerm> variablesOfB = new HashSet<>(b.getOccurringVariables());
			for (Unifier sigmaN : vN) {
				Unifier merged = Unifier.mergeIntoLeft(sigmaN, sigmaY);
				if (merged == null) {
					continue;
				}
				boolean coversInstancesOfB = true;
				for (VariableTerm variable : sigmaN.getMappedVariables()) {
					if (!variablesOfB.contains(variable) && !sigmaY.isVariableSet(variable)) {
						coversInstancesOfB = false;
						break;
					}
				}
				if (coversInstancesOfB) {
					vYpUN.add(merged);
				}
			}
			LitSet toJustify = new LitSet(bSigmaY, vYpUN);
			if (!toJustify.coversNothing()) {
				log("New litset to do: {}", toJustify);
				ret.add(toJustify);
			} else {
				log("Generated LitSet covers nothing. Ignoring: {}", toJustify);
			}
			ArrayList<Literal> newB = new ArrayList<>(vB);
			newB.remove(chosenLiteralPos);
			ret.addAll(unjustCover(newB, vYp, vN, currentAssignment));
			log("Literal set(s) to treat: {}", ret);
		}
		log("End unjustCover().");
		padDepth -= 2;
		return ret;
	}

	private String pad(String string) {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < padDepth; i++) {
			sb.append(" ");
		}
		sb.append(string);
		return sb.toString();
	}

	/**
	 * Atoms over the pattern's predicate that agree with the pattern on all of its ground arguments. Every caller
	 * unifies the candidates with the pattern anyway, so candidates differing in a ground argument can never match;
	 * skipping them here avoids building and unifying one atom per fact.
	 */
	private Iterator<Atom> getAssignedAtomsMatching(Atom pattern) {
		Predicate predicate = pattern.getPredicate();
		Iterator<Atom> all = getAssignedAtomsOverPredicate(predicate);
		List<Term> patternTerms = pattern.getTerms();
		int n = patternTerms.size();
		int[] groundPos = new int[n];
		int cnt = 0;
		for (int i = 0; i < n; i++) {
			if (patternTerms.get(i).isGround()) {
				groundPos[cnt++] = i;
			}
		}
		if (cnt == 0) {
			return all;
		}
		final int groundCount = cnt;
		List<Atom> out = new ArrayList<>();
		List<Atom> assigned = this.assignedAtoms.get(predicate);
		if (assigned != null) {
			candidates: for (Atom atom : assigned) {
				List<Term> terms = atom.getTerms();
				for (int k = 0; k < groundCount; k++) {
					if (!patternTerms.get(groundPos[k]).equals(terms.get(groundPos[k]))) {
						continue candidates;
					}
				}
				out.add(atom);
			}
		}
		LinkedHashSet<Instance> facts = factsFromProgram.get(predicate);
		if (facts != null) {
			instances: for (Instance instance : facts) {
				for (int k = 0; k < groundCount; k++) {
					if (!patternTerms.get(groundPos[k]).equals(instance.terms.get(groundPos[k]))) {
						continue instances;
					}
				}
				out.add(Atoms.newBasicAtom(predicate, instance.terms));
			}
		}
		return out.iterator();
	}

	private AssignedAtomsIterator getAssignedAtomsOverPredicate(Predicate predicate) {
		// Find more substitutions, consider currentAssignment.
		List<Atom> assignedAtoms = this.assignedAtoms.get(predicate);
		// Consider instances from facts.
		LinkedHashSet<Instance> factsOverPredicate = factsFromProgram.get(predicate);
		return new AssignedAtomsIterator(predicate, assignedAtoms, factsOverPredicate);
	}

	private static class AssignedAtomsIterator implements Iterator<Atom> {
		private final Predicate predicate;
		private final Iterator<Atom> assignedAtomsIterator;
		private final Iterator<Instance> factsIterator;

		public AssignedAtomsIterator(Predicate predicate, List<Atom> assignedAtoms, Set<Instance> facts) {
			this.predicate = predicate;
			this.assignedAtomsIterator = assignedAtoms == null ? Collections.emptyIterator() : assignedAtoms.iterator();
			this.factsIterator = facts == null ? Collections.emptyIterator() : facts.iterator();
		}

		@Override
		public boolean hasNext() {
			return assignedAtomsIterator.hasNext() || factsIterator.hasNext();
		}

		@Override
		public Atom next() {
			if (assignedAtomsIterator.hasNext()) {
				return assignedAtomsIterator.next();
			}
			if (factsIterator.hasNext()) {
				return Atoms.newBasicAtom(predicate, factsIterator.next().terms);
			}
			throw new NoSuchElementException();
		}
	}

	private List<RuleAndUnifier> rulesHeadUnifyingWith(Atom p) {

		List<RuleAndUnifier> rulesWithUnifier = new ArrayList<>();
		Predicate predicate = p.getPredicate();

		ArrayList<FactOrNonGroundRule> definingRulesAndFacts = new ArrayList<>();
		// Get facts over the same predicate.
		LinkedHashSet<Instance> factInstances = factsFromProgram.get(predicate);
		if (factInstances != null) {
			for (Instance factInstance : factInstances) {
				if (differInGroundConstant(p.getTerms(), factInstance.terms)) {
					continue;
				}
				definingRulesAndFacts.add(new FactOrNonGroundRule(factInstance));
			}
		}

		HashSet<CompiledRule> rulesDefiningPredicate = definingRules.get(predicate);
		if (rulesDefiningPredicate != null) {
			for (CompiledRule nonGroundRule : rulesDefiningPredicate) {
				if (differInGroundConstant(p.getTerms(), nonGroundRule.getHeadAtom().getTerms())) {
					continue;
				}
				definingRulesAndFacts.add(new FactOrNonGroundRule(nonGroundRule));
			}
		}
		for (FactOrNonGroundRule factOrNonGroundRule : definingRulesAndFacts) {
			boolean isNonGroundRule = factOrNonGroundRule.nonGroundRule != null;
			Set<Literal> renamedBody;
			Atom headAtom;
			if (isNonGroundRule) {
				// First rename all variables in the rule.
				CompiledRule rule = factOrNonGroundRule.nonGroundRule.renameVariables("_" + renamingCounter++);
				renamedBody = rule.getBody();
				headAtom = rule.getHeadAtom();
			} else {
				// Create atom and empty rule body out of instance.
				headAtom = Atoms.newBasicAtom(p.getPredicate(), factOrNonGroundRule.factInstance.terms);
				renamedBody = Collections.emptySet();
			}
			// Unify rule head with literal to justify.
			Unifier unifier = Unification.unifyAtoms(p, headAtom);
			// Note: maybe it is faster to first check unification and only rename the whole rule afterwards?
			// Skip if unification failed.
			if (unifier == null) {
				continue;
			}
			rulesWithUnifier.add(new RuleAndUnifier(renamedBody, unifier, headAtom));
		}
		return rulesWithUnifier;
	}

	/** Whether two atoms over the same predicate have different constants at some position, i.e. cannot unify. */
	private static boolean differInGroundConstant(List<Term> left, List<Term> right) {
		for (int i = 0; i < left.size(); i++) {
			if (left.get(i) instanceof ConstantTerm && right.get(i) instanceof ConstantTerm && !left.get(i).equals(right.get(i))) {
				return true;
			}
		}
		return false;
	}

	private void log(String msg, Object... refs) {
		if (LOGGER.isTraceEnabled()) {
			LOGGER.trace(pad(msg), refs);
		}
	}

	private static class ReturnExplainUnjust {
		Set<Literal> vL;
		Set<LitSet> vToDo;

		ReturnExplainUnjust() {
			vL = new LinkedHashSet<>();
			vToDo = new LinkedHashSet<>();
		}
	}

	private static class RuleAndUnifier {
		final Set<Literal> ruleBody;
		final Unifier unifier;
		final Atom originalHead;

		private RuleAndUnifier(Set<Literal> ruleBody, Unifier unifier, Atom originalHead) {
			this.ruleBody = ruleBody;
			this.unifier = unifier;
			this.originalHead = originalHead;
		}

		@Override
		public String toString() {
			return unifier + "@" + originalHead + " :- " + ruleBody;
		}
	}

	private static class FactOrNonGroundRule {
		final Instance factInstance;
		final CompiledRule nonGroundRule;

		private FactOrNonGroundRule(Instance factInstance) {
			this.factInstance = factInstance;
			this.nonGroundRule = null;
		}

		private FactOrNonGroundRule(CompiledRule nonGroundRule) {
			this.nonGroundRule = nonGroundRule;
			this.factInstance = null;
		}
	}

}
