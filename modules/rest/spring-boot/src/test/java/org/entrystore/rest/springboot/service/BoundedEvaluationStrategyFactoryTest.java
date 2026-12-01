/*
 * Copyright (c) 2007-2026 MetaSolutions AB
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.entrystore.rest.springboot.service;

import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.QueryEvaluationException;
import org.eclipse.rdf4j.query.QueryInterruptedException;
import org.eclipse.rdf4j.query.QueryResults;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;
import org.entrystore.rest.springboot.service.QueryBudget.SolutionLimitExceededException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BoundedEvaluationStrategyFactoryTest {

	private static final String PREFIX = "PREFIX ex: <http://example.org/ns#> ";

	private static final int SUBJECTS = 100;

	/** Every pair of subjects: {@code SUBJECTS * SUBJECTS} solutions. */
	private static final String EVERY_PAIR = PREFIX + "SELECT ?a ?c WHERE { ?a ex:p ?b . ?c ex:p ?d }";

	enum Store { MEMORY, NATIVE }

	@TempDir
	Path storeDirectory;

	private Repository repository;

	@AfterEach
	void shutDown() {
		if (repository != null) {
			repository.shutDown();
		}
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Store.class)
	void withinTheBudget_returnsTheSolutionsOfAnUnlimitedEvaluation(Store store) {
		repository = repository(store);
		String query = PREFIX + "SELECT ?a ?v WHERE { ?a ex:p ?b OPTIONAL { ?a ex:q ?v } } ORDER BY ?a";

		List<BindingSet> limited = evaluate(query, budget(1_000_000));

		assertEquals(SUBJECTS, limited.size());
		assertEquals(evaluate(query), limited);
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Store.class)
	void withoutABudget_evaluatesWithoutLimit(Store store) {
		repository = repository(store);

		assertEquals(SUBJECTS * SUBJECTS, evaluate(EVERY_PAIR).size());
	}

	static Stream<Arguments> queriesOverTheBudget() {
		return Stream.of(Store.values()).flatMap(store -> Stream.of(
				Arguments.of(store, "every pair", EVERY_PAIR, SUBJECTS * SUBJECTS / 2),
				Arguments.of(store, "what an aggregate consumes",
						PREFIX + "SELECT (COUNT(*) AS ?n) WHERE { ex:s1 ex:p ?b OPTIONAL { ?c ex:p ?d } }",
						SUBJECTS / 2),
				Arguments.of(store, "inside EXISTS", PREFIX + "SELECT ?b WHERE { ex:s1 ex:p ?b "
						+ "FILTER EXISTS { SELECT ?c WHERE { ?c ex:p ?d } ORDER BY DESC(?c) } }", SUBJECTS / 2),
				// 100 and 50 solutions read into the join's table before it joins them into 50
				Arguments.of(store, "what a join of nested groups reads into memory",
						PREFIX + "SELECT * WHERE { { ?a ex:p ?b } { ?a ex:q ?c } }", SUBJECTS),
				Arguments.of(store, "every pair along a property path",
						PREFIX + "SELECT ?a ?b WHERE { ?a ex:next+ ?b }", 1_000),
				Arguments.of(store, "what MINUS reads into memory",
						PREFIX + "SELECT * WHERE { ex:s1 ex:p ?b MINUS { ?a ex:p ?b } }", SUBJECTS / 2),
				Arguments.of(store, "what MINUS removes",
						PREFIX + "SELECT * WHERE { ?a ex:p ?b . ?c ex:p ?d MINUS { ?a ex:p ?b } }",
						SUBJECTS * 10),
				Arguments.of(store, "what a FILTER on a joined pattern removes",
						PREFIX + "SELECT * WHERE { ?a ex:q ?b . ?c ex:p ?d FILTER(STRLEN(STR(?d)) < 0) }",
						SUBJECTS * 10)));
	}

	@ParameterizedTest(name = "{0}: {1}")
	@MethodSource("queriesOverTheBudget")
	void overTheBudget_stopsTheQuery(Store store, String counted, String query, long maxSolutions) {
		repository = repository(store);

		QueryEvaluationException thrown = assertThrows(QueryEvaluationException.class,
				() -> evaluate(query, budget(maxSolutions)));

		assertTrue(causedBy(thrown, SolutionLimitExceededException.class), thrown.toString());
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Store.class)
	void countsEachSolutionOnceWhereItIsProduced(Store store) {
		repository = repository(store);
		String star = PREFIX + "SELECT ?a WHERE { ?a ex:p ?b . ?a ex:p ?c . ?a ex:p ?d . ?a ex:p ?e }";
		QueryBudget budget = budget(1_000_000);

		assertEquals(SUBJECTS, evaluate(star, budget).size());

		// One per solution of each of the three joins; the joined patterns and the projection add none.
		assertEquals(3 * SUBJECTS, budget.solutions());
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Store.class)
	void countsTheSolutionsOfAUnionOnce(Store store) {
		repository = repository(store);
		String union = PREFIX + "SELECT * WHERE { { ?a ex:p ?b } UNION { ?a ex:q ?c } }";
		QueryBudget budget = budget(1_000_000);

		assertEquals(SUBJECTS + SUBJECTS / 2, evaluate(union, budget).size());

		assertEquals(SUBJECTS + SUBJECTS / 2, budget.solutions());
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Store.class)
	void countsAMatchedOptionalTwice(Store store) {
		repository = repository(store);
		String optional = PREFIX + "SELECT * WHERE { ?a ex:p ?b OPTIONAL { ?a ex:q ?v } }";
		QueryBudget budget = budget(1_000_000);

		assertEquals(SUBJECTS, evaluate(optional, budget).size());

		// The right side's statements and the OPTIONAL's solutions; the left side passes through.
		assertEquals(SUBJECTS / 2 + SUBJECTS, budget.solutions());
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Store.class)
	void countsTheLeftSideOfAnOptionalWithASubqueryOnce(Store store) {
		repository = repository(store);
		String optionalSubquery = PREFIX
				+ "SELECT * WHERE { ?a ex:p ?b OPTIONAL { SELECT ?a ?c WHERE { ?a ex:q ?c } } }";
		QueryBudget budget = budget(1_000_000);

		assertEquals(SUBJECTS, evaluate(optionalSubquery, budget).size());

		// The subquery's pattern and the OPTIONAL's solutions; the left side passes through.
		assertEquals(SUBJECTS / 2 + SUBJECTS, budget.solutions());
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Store.class)
	void pastTheDeadline_stopsTheQueryWhileItSorts(Store store) {
		repository = repository(store);
		long passed = System.nanoTime() - 1;

		QueryEvaluationException thrown = assertThrows(QueryEvaluationException.class,
				() -> evaluate(EVERY_PAIR + " ORDER BY ?a ?c", new QueryBudget(1_000_000, passed, null, false)));

		assertTrue(causedBy(thrown, QueryInterruptedException.class), thrown.toString());
	}

	private Repository repository(Store store) {
		BoundedEvaluationStrategyFactory factory = new BoundedEvaluationStrategyFactory();
		SailRepository created = switch (store) {
			case MEMORY -> {
				MemoryStore sail = new MemoryStore();
				sail.setEvaluationStrategyFactory(factory);
				yield new SailRepository(sail);
			}
			case NATIVE -> {
				NativeStore sail = new NativeStore(storeDirectory.toFile());
				sail.setEvaluationStrategyFactory(factory);
				yield new SailRepository(sail);
			}
		};
		created.init();
		try (RepositoryConnection rc = created.getConnection()) {
			ValueFactory vf = rc.getValueFactory();
			IRI p = vf.createIRI("http://example.org/ns#p");
			IRI q = vf.createIRI("http://example.org/ns#q");
			IRI next = vf.createIRI("http://example.org/ns#next");
			for (int i = 0; i < SUBJECTS; i++) {
				IRI subject = vf.createIRI("http://example.org/ns#s" + i);
				rc.add(subject, p, vf.createIRI("http://example.org/ns#o" + i));
				if (i % 2 == 0) {
					rc.add(subject, q, vf.createLiteral("v" + i));
				}
				if (i > 0) {
					rc.add(vf.createIRI("http://example.org/ns#s" + (i - 1)), next, subject);
				}
			}
		}
		return created;
	}

	private List<BindingSet> evaluate(String query) {
		try (RepositoryConnection rc = repository.getConnection()) {
			return QueryResults.asList(rc.prepareTupleQuery(query).evaluate());
		}
	}

	private List<BindingSet> evaluate(String query, QueryBudget budget) {
		return ScopedValue.where(QueryBudget.CURRENT, budget).call(() -> evaluate(query));
	}

	/** A budget of {@code maxSolutions} for a query that the context-graph rewrite did not touch. */
	private static QueryBudget budget(long maxSolutions) {
		return new QueryBudget(maxSolutions, inAnHour(), null, false);
	}

	private static long inAnHour() {
		return System.nanoTime() + TimeUnit.HOURS.toNanos(1);
	}

	private static boolean causedBy(Throwable thrown, Class<? extends Throwable> type) {
		for (Throwable t = thrown; t != null; t = t.getCause()) {
			if (type.isInstance(t)) {
				return true;
			}
		}
		return false;
	}
}
