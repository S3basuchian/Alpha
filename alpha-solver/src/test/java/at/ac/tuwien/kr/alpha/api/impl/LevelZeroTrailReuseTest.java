package at.ac.tuwien.kr.alpha.api.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import at.ac.tuwien.kr.alpha.api.AlphaSession;
import at.ac.tuwien.kr.alpha.api.AnswerSet;

/**
 * Regression tests for the reuse of the level-0 trail across shots and for incrementally built answer sets: after every
 * shot the session is compared with a fresh solve of the accumulated program. The scenarios were found by fuzzing with
 * one of the three cut conditions disabled (-Dalpha.test.unsoundTrailReuse); each fails without "its" condition.
 */
public class LevelZeroTrailReuseTest {

	private static final String RULES = "r(X,Y) :- e(X,Y). r(X,Z) :- r(X,Y), e(Y,Z). in(X) :- v(X), not out(X). out(X) :- v(X), not in(X). :- in(X), in(Y), r(X,Y), r(Y,X), X != Y. cov(X) :- in(X). cov(X) :- in(Y), e(Y,X). :- need(X), not cov(X). ";
	private static final String MORE_RULES = "far(X) :- in(X), r(X,Y), mark(Y). :- far(X), far(Y), e(X,Y). blocked(X) :- v(X), not in(X), not mark(X). :- blocked(X), blocked(Y), e(X,Y), need(X). ";

	/** Steps: "+facts" adds, "-fact" retracts, "n" asks for n answer sets and abandons the search, "all" asks for all. */
	private static void check(String rules, String... steps) {
		AlphaSession session = new AlphaImpl().newSession();
		session.add(rules);
		List<String> facts = new ArrayList<>();
		for (String step : steps) {
			if (step.startsWith("+")) {
				session.add(step.substring(1));
				facts.addAll(List.of(step.substring(1).split(" ")));
			} else if (step.startsWith("-")) {
				session.removeFacts(step.substring(1));
				assertTrue(facts.remove(step.substring(1)));
			} else {
				AlphaSession fresh = new AlphaImpl().newSession();
				fresh.add(rules + String.join(" ", facts));
				List<AnswerSet> expected = fresh.solve().collect(Collectors.toList());
				long limit = step.equals("all") ? Long.MAX_VALUE : Long.parseLong(step);
				List<AnswerSet> actual = session.solve().limit(limit).collect(Collectors.toList());
				assertEquals(Math.min(limit, expected.size()), actual.size(), "number of answer sets with " + facts);
				assertEquals(actual.size(), Set.copyOf(actual).size(), "duplicate answer sets");
				assertTrue(Set.copyOf(expected).containsAll(actual), "not an answer set of the program");
				// Same printed form too: the session's answer sets are sorted like the ones built from scratch.
				Set<String> printed = expected.stream().map(AnswerSet::toString).collect(Collectors.toSet());
				assertTrue(actual.stream().map(AnswerSet::toString).allMatch(printed::contains), "answer set printed differently");
			}
		}
	}

	@Test
	public void valueRestingOnEnumerationNoGoodIsCut() {
		check(RULES + MORE_RULES,
				"+v(1). v(2). v(3). v(4). v(5). v(6). blocked(6). e(1,3). e(6,3). e(1,2). need(5). e(3,1). e(3,2). cov(2). e(2,3). e(4,3).",
				"8",
				"all");
	}

	@Test
	public void valueRestingOnEnumerationNoGoodIsCutAfterFactAddition() {
		check(RULES + MORE_RULES,
				"+v(1). v(2). v(3). v(4). v(5). v(6). e(1,4). need(3). blocked(6). e(3,1). e(1,5). mark(5). in(2). cov(5). blocked(5). e(5,1). mark(6). e(5,6).",
				"7",
				"+cov(2).",
				"1",
				"+far(2).",
				"all");
	}

	@Test
	public void consequencesOfRetractedEdgeAreCut() {
		check(RULES,
				"+v(1). v(2). v(3). v(4). v(5). v(6). far(1). e(4,1). e(4,2). far(4). mark(5). cov(2). e(6,2). out(2). e(6,4). in(2). e(2,4).",
				"3",
				"+far(6).",
				"-e(4,2).",
				"+mark(3).",
				"2");
	}

	@Test
	public void consequencesOfTwoRetractedFactsAreCut() {
		check(RULES,
				"+v(1). v(2). v(3). v(4). v(5). v(6). v(7). v(8). e(7,2). out(1). far(3). e(4,5). blocked(2). e(6,1). mark(1). e(3,6). need(3). e(2,3). e(4,3). cov(2). e(1,7). e(2,4). e(2,1). e(5,3). e(7,6). mark(4). e(8,3). need(6). cov(3).",
				"4",
				"-e(2,3).",
				"-blocked(2).",
				"7");
	}

	@Test
	public void propagationRestartsForLaterNoGoodsAfterReAdd() {
		check(RULES,
				"+v(1). v(2). v(3). v(4). v(5). v(6). v(7). e(4,1). in(7). out(4). need(2). e(6,2). e(3,7). e(2,6). e(3,6). e(1,2). far(7). e(5,2). e(1,3). blocked(1). in(5).",
				"2",
				"+e(3,4).",
				"2",
				"-in(5).",
				"+in(5).",
				"+e(4,3).",
				"8");
	}

	@Test
	public void propagationRestartsForLaterNoGoodsAfterAdditions() {
		check(RULES,
				"+v(1). v(2). v(3). v(4). v(5). v(6). v(7). need(4). e(1,2). far(3). mark(6). e(3,2). blocked(4). out(2). mark(4). need(3). blocked(6). blocked(3).",
				"6",
				"+need(7).",
				"all",
				"+e(2,5).",
				"+e(2,1).",
				"+e(3,7).",
				"3",
				"+in(6).",
				"7");
	}
}
