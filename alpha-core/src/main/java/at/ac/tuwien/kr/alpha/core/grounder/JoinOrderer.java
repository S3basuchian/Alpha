/**
 * Copyright (c) 2019 Siemens AG
 * All rights reserved.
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
package at.ac.tuwien.kr.alpha.core.grounder;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import at.ac.tuwien.kr.alpha.api.programs.atoms.BasicAtom;
import at.ac.tuwien.kr.alpha.api.programs.literals.Literal;
import at.ac.tuwien.kr.alpha.api.programs.terms.Term;
import at.ac.tuwien.kr.alpha.api.programs.terms.VariableTerm;
import at.ac.tuwien.kr.alpha.core.programs.atoms.EnumerationLiteral;
import at.ac.tuwien.kr.alpha.core.programs.rules.CompiledRule;

/**
 * Orders the body literals of one rule for the join that starts from one of its literals, using the current sizes of
 * the relations in the {@link WorkingMemory}: next comes the literal with the fewest instances to scan, given the
 * variables bound so far. The order is recomputed only when the size of a body relation has changed by about a factor
 * of two. Without a clear gain, the order is that of {@link RuleGroundingInfoImpl}.
 */
class JoinOrderer {
	private static final double MIN_GAIN = 1.5;

	private final CompiledRule rule;
	private final Literal startingLiteral;
	private final WorkingMemory workingMemory;
	/** The body in rule order, without the starting literal. */
	private final List<Literal> joinLiterals = new ArrayList<>();
	/** The relations of the positive ordinary body literals, without the starting literal. */
	private final List<IndexedInstanceStorage> relations = new ArrayList<>();
	private final boolean reorderable;

	private int[] sizeClasses;
	private RuleGroundingOrder order;

	JoinOrderer(CompiledRule rule, Literal startingLiteral, WorkingMemory workingMemory) {
		this.rule = rule;
		this.startingLiteral = startingLiteral;
		this.workingMemory = workingMemory;
		boolean hasEnumeration = false;
		for (Literal literal : rule.getBody()) {
			// Evaluating an enumeration literal assigns an index, so its position in the order matters.
			hasEnumeration |= literal instanceof EnumerationLiteral;
			if (literal.equals(startingLiteral)) {
				continue;
			}
			joinLiterals.add(literal);
			if (isRelation(literal)) {
				relations.add(workingMemory.get(literal));
			}
		}
		this.reorderable = !hasEnumeration && !rule.isGround() && relations.size() > 1;
	}

	private static boolean isRelation(Literal literal) {
		// Enumeration atoms are BasicAtoms, too, but are computed and have no instances in the working memory.
		return literal.getAtom() instanceof BasicAtom && !literal.isNegated() && !(literal instanceof EnumerationLiteral);
	}

	/**
	 * @return true if some relation of the join has no instance, so the join yields nothing (unless unassigned atoms are
	 *         tolerated). The rule is joined again from that relation as soon as it receives an instance.
	 */
	boolean hasEmptyRelation() {
		for (IndexedInstanceStorage relation : relations) {
			if (relation.getAllInstances().isEmpty()) {
				return true;
			}
		}
		return false;
	}

	RuleGroundingOrder getOrder() {
		if (!reorderable) {
			return rule.getGroundingInfo().orderStartingFrom(startingLiteral);
		}
		boolean changed = sizeClasses == null;
		if (changed) {
			sizeClasses = new int[relations.size()];
		}
		for (int i = 0; i < sizeClasses.length; i++) {
			int sizeClass = Integer.SIZE - Integer.numberOfLeadingZeros(relations.get(i).getAllInstances().size());
			changed |= sizeClass != sizeClasses[i];
			sizeClasses[i] = sizeClass;
		}
		if (changed) {
			order = computeOrder();
		}
		return order;
	}

	private RuleGroundingOrder computeOrder() {
		Set<VariableTerm> bound = new HashSet<>(startingLiteral.getBindingVariables());
		LinkedHashSet<Literal> remaining = new LinkedHashSet<>(joinLiterals);
		List<Literal> ordered = new ArrayList<>(joinLiterals.size());
		int positionLastVarBound = -1;
		while (!remaining.isEmpty()) {
			Literal next = selectNext(remaining, bound);
			if (next == null) {
				throw new RuntimeException("Could not find a grounding order for rule " + rule + " with starting literal: "
						+ startingLiteral + ". Rule is not safe.");
			}
			remaining.remove(next);
			if (bound.addAll(next.getBindingVariables())) {
				positionLastVarBound = ordered.size();
			}
			ordered.add(next);
		}
		return new RuleGroundingOrderImpl(startingLiteral, ordered, positionLastVarBound, false);
	}

	private Literal selectNext(Set<Literal> remaining, Set<VariableTerm> bound) {
		Literal inRuleOrder = null; // The choice of RuleGroundingInfoImpl: the first literal sharing a variable, else the first one.
		boolean inRuleOrderShares = false;
		Literal best = null;
		double bestEstimate = 0;
		for (Literal literal : remaining) {
			if (!bound.containsAll(literal.getNonBindingVariables())) {
				continue;
			}
			boolean shares = sharesVariable(literal, bound);
			if (inRuleOrder == null || shares && !inRuleOrderShares) {
				inRuleOrder = literal;
				inRuleOrderShares = shares;
			}
			if (!shares && !enablesFilter(literal, remaining, bound)) {
				continue;
			}
			double estimate = estimateInstances(literal, bound);
			if (best == null || estimate < bestEstimate) {
				best = literal;
				bestEstimate = estimate;
			}
		}
		// The order also determines in which sequence rules are ground, so only leave the rule order for a clear gain.
		return best != null && bestEstimate * MIN_GAIN <= estimateInstances(inRuleOrder, bound) ? best : inRuleOrder;
	}

	private static boolean sharesVariable(Literal literal, Set<VariableTerm> bound) {
		return literal.getBindingVariables().stream().anyMatch(bound::contains)
				|| literal.getNonBindingVariables().stream().anyMatch(bound::contains);
	}

	/**
	 * @return true if, once the literal is joined, another relation that also contains a variable bound before has all its
	 *         variables bound. Joining the literal is then no bare cross product.
	 */
	private static boolean enablesFilter(Literal literal, Set<Literal> remaining, Set<VariableTerm> bound) {
		Set<VariableTerm> boundAfter = new HashSet<>(bound);
		boundAfter.addAll(literal.getBindingVariables());
		for (Literal other : remaining) {
			if (other != literal && isRelation(other) && sharesVariable(other, bound)
					&& boundAfter.containsAll(other.getBindingVariables())) {
				return true;
			}
		}
		return false;
	}

	/** The average number of instances found via the most selective index among the positions that are bound. */
	private double estimateInstances(Literal literal, Set<VariableTerm> bound) {
		if (bound.containsAll(literal.getBindingVariables())) {
			return 0; // A pure filter.
		}
		if (!isRelation(literal)) {
			return 1; // Comparisons, intervals, and external atoms do not scan a relation.
		}
		IndexedInstanceStorage relation = workingMemory.get(literal);
		int mostValues = 1;
		List<Term> terms = literal.getTerms();
		for (int i = 0; i < terms.size(); i++) {
			if (bound.containsAll(terms.get(i).getOccurringVariables())) {
				mostValues = Math.max(mostValues, relation.getNumberOfValuesAtPosition(i));
			}
		}
		return (double) relation.getAllInstances().size() / mostValues;
	}
}
