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

import org.eclipse.rdf4j.common.iteration.CloseableIteration;
import org.eclipse.rdf4j.common.iteration.CloseableIteratorIteration;
import org.eclipse.rdf4j.common.iteration.Iterations;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.QueryResults;
import org.eclipse.rdf4j.query.algebra.evaluation.EvaluationStrategy;
import org.eclipse.rdf4j.query.algebra.evaluation.TripleSource;
import org.eclipse.rdf4j.query.algebra.evaluation.impl.EvaluationStatistics;
import org.eclipse.rdf4j.query.impl.EmptyBindingSet;
import org.eclipse.rdf4j.query.parser.ParsedTupleQuery;
import org.eclipse.rdf4j.query.parser.QueryParserUtil;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.repository.sail.SailTupleQuery;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Counts the solutions of queries on a store that holds each statement in an entry graph and in its context graph, as
 * the public repository does, rewritten as /sparql rewrites them, against the same queries on a store of only the
 * context graphs: the limit means the statements a query can see.
 */
class ContextGraphCountTest {

	private static final String BASE = "http://example.org/store/";

	private static final String PREFIX = "PREFIX ex: <http://example.org/ns#> ";

	private static final int SUBJECTS = 60;

	enum Store { MEMORY, NATIVE }

	@TempDir
	Path storeDirectory;

	private final List<SailRepository> repositories = new ArrayList<>();

	@AfterEach
	void shutDown() {
		repositories.forEach(SailRepository::shutDown);
	}

	static Stream<Arguments> queries() {
		List<Arguments> rows = new ArrayList<>();
		for (Store store : Store.values()) {
			for (boolean hidden : new boolean[] {true, false}) {
				String mode = hidden ? "entry graphs hidden" : "entry graphs exposed";
				rows.add(Arguments.of(store, mode, "COUNT(*)", "SELECT (COUNT(*) AS ?n) WHERE { ?s ?p ?o }", hidden));
				rows.add(Arguments.of(store, mode, "DISTINCT", "SELECT DISTINCT ?p WHERE { ?s ?p ?o }", hidden));
				rows.add(Arguments.of(store, mode, "sorted scan", "SELECT ?s ?o WHERE { ?s ex:p ?o } ORDER BY ?o",
						hidden));
				rows.add(Arguments.of(store, mode, "OFFSET and LIMIT",
						"SELECT ?s WHERE { ?s ex:p ?o } OFFSET 10 LIMIT 5", hidden));
				rows.add(Arguments.of(store, mode, "UNION",
						"SELECT * WHERE { { ?s ex:p ?o } UNION { ?s ex:q ?v } }", hidden));
				rows.add(Arguments.of(store, mode, "OPTIONAL",
						"SELECT * WHERE { ?s ex:p ?o OPTIONAL { ?s ex:q ?v } }", hidden));
				rows.add(Arguments.of(store, mode, "MINUS", "SELECT * WHERE { ?s ex:p ?o MINUS { ?s ex:q ?v } }",
						hidden));
				rows.add(Arguments.of(store, mode, "FILTER",
						"SELECT * WHERE { ?s ex:p ?o FILTER(STRENDS(STR(?o), \"1\")) }", hidden));
				rows.add(Arguments.of(store, mode, "join", "SELECT * WHERE { ?s ex:p ?o . ?s ex:q ?v }", hidden));
				rows.add(Arguments.of(store, mode, "join of nested groups",
						"SELECT * WHERE { { ?s ex:p ?o } { ?s ex:q ?v } }", hidden));
				rows.add(Arguments.of(store, mode, "subquery",
						"SELECT * WHERE { ?s ex:p ?o { SELECT ?s ?v WHERE { ?s ex:q ?v } } }", hidden));
				rows.add(Arguments.of(store, mode, "OPTIONAL with a subquery",
						"SELECT * WHERE { ?s ex:p ?o OPTIONAL { SELECT ?s ?v WHERE { ?s ex:q ?v } } }", hidden));
			}
			rows.add(Arguments.of(store, "entry graphs hidden", "GRAPH",
					"SELECT ?g ?s WHERE { GRAPH ?g { ?s ex:p ?o } }", true));
		}
		return rows.stream();
	}

	@ParameterizedTest(name = "{0}, {1}: {2}")
	@MethodSource("queries")
	void rewrittenQuery_countsAsOnlyTheContextGraphs(Store store, String mode, String shape, String query,
			boolean hidden) {
		SailRepository both = repository(store, "both", true);
		SailRepository contextGraphsOnly = repository(store, "context", false);
		QueryBudget rewritten = budget(BASE, hidden);
		QueryBudget plain = budget(null, false);

		List<BindingSet> visible = evaluate(both, PREFIX + query, hidden, rewritten);
		List<BindingSet> expected = evaluate(contextGraphsOnly, PREFIX + query, null, plain);

		assertEquals(expected.size(), visible.size());
		assertTrue(plain.solutions() > 0);
		assertEquals(plain.solutions(), rewritten.solutions());
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Store.class)
	void graphVariableWithEntryGraphsExposed_countsEveryCopy(Store store) {
		SailRepository both = repository(store, "both", true);
		String query = PREFIX + "SELECT ?g ?s WHERE { GRAPH ?g { ?s ex:p ?o } }";
		QueryBudget rewritten = budget(BASE, false);
		QueryBudget plain = budget(null, false);

		evaluate(both, query, false, rewritten);
		evaluate(both, query, null, plain);

		assertEquals(2 * SUBJECTS, rewritten.solutions());
		assertEquals(plain.solutions(), rewritten.solutions());
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Store.class)
	void userFilterShapedLikeTheRewrites_countsAsAnyUserFilter(Store store) {
		SailRepository both = repository(store, "both", true);
		QueryBudget shapedLikeTheRewrite = budget(BASE, false);
		QueryBudget other = budget(BASE, false);

		evaluate(both, PREFIX + "SELECT * WHERE { ?s ex:p ?o . GRAPH ?g { ?s ex:q ?v } FILTER(isIRI(?g)) }", false,
				shapedLikeTheRewrite);
		evaluate(both, PREFIX + "SELECT * WHERE { ?s ex:p ?o . GRAPH ?g { ?s ex:q ?v } FILTER(STRLEN(STR(?g)) > 0) }",
				false, other);

		assertEquals(other.solutions(), shapedLikeTheRewrite.solutions());
	}

	@Test
	void patternInAGraphBoundToAnEntryGraph_readsNothingFromIt() {
		ValueFactory vf = SimpleValueFactory.getInstance();
		IRI contextGraph = vf.createIRI(BASE + "1");
		IRI entryGraph = vf.createIRI(BASE + "1/metadata/1");
		Model model = new LinkedHashModel();
		for (IRI graph : List.of(contextGraph, entryGraph)) {
			model.add(vf.createIRI("http://example.org/ns#s"), vf.createIRI("http://example.org/ns#inGraph"),
					entryGraph, graph);
			for (int i = 0; i < SUBJECTS; i++) {
				model.add(vf.createIRI("http://example.org/ns#s" + i), vf.createIRI("http://example.org/ns#p"),
						vf.createLiteral("o" + i), graph);
			}
		}
		long[] readFromEntryGraphs = {0};
		TripleSource statements = new TripleSource() {
			@Override
			public CloseableIteration<? extends Statement> getStatements(Resource subject, IRI predicate, Value object,
					Resource... contexts) {
				return new CloseableIteratorIteration<>(model.filter(subject, predicate, object, contexts).stream()
						.peek(read -> readFromEntryGraphs[0] += read.getContext().equals(entryGraph) ? 1 : 0)
						.iterator());
			}

			@Override
			public ValueFactory getValueFactory() {
				return vf;
			}
		};
		ParsedTupleQuery query = QueryParserUtil.parseTupleQuery(QueryLanguage.SPARQL,
				PREFIX + "SELECT ?a WHERE { ex:s ex:inGraph ?g . GRAPH ?g { ?a ?b ?c } }", null);
		ContextGraphRewriter.hideEntryGraphs(query, BASE);

		List<BindingSet> solutions = ScopedValue.where(QueryBudget.CURRENT, budget(BASE, true)).call(() -> {
			EvaluationStrategy strategy = new BoundedEvaluationStrategyFactory().createEvaluationStrategy(null,
					statements, new EvaluationStatistics());
			return Iterations.asList(strategy.evaluate(query.getTupleExpr(), EmptyBindingSet.getInstance()));
		});

		assertEquals(List.of(), solutions);
		// Only the copy of ex:s ex:inGraph in the entry graph, which the rewrite drops.
		assertEquals(1, readFromEntryGraphs[0]);
	}

	/**
	 * {@code SUBJECTS} subjects with {@code ex:p}, every second one also with {@code ex:q}, in two contexts; each
	 * subject's statements in its own entry graph too if {@code withEntryGraphs}.
	 */
	private SailRepository repository(Store store, String name, boolean withEntryGraphs) {
		BoundedEvaluationStrategyFactory factory = new BoundedEvaluationStrategyFactory();
		SailRepository repository = new SailRepository(switch (store) {
			case MEMORY -> {
				MemoryStore sail = new MemoryStore();
				sail.setEvaluationStrategyFactory(factory);
				yield sail;
			}
			case NATIVE -> {
				NativeStore sail = new NativeStore(storeDirectory.resolve(name).toFile());
				sail.setEvaluationStrategyFactory(factory);
				yield sail;
			}
		});
		repository.init();
		repositories.add(repository);
		try (RepositoryConnection rc = repository.getConnection()) {
			ValueFactory vf = rc.getValueFactory();
			IRI p = vf.createIRI("http://example.org/ns#p");
			IRI q = vf.createIRI("http://example.org/ns#q");
			for (int i = 0; i < SUBJECTS; i++) {
				IRI subject = vf.createIRI("http://example.org/ns#s" + i);
				String context = BASE + (1 + i % 2);
				List<IRI> graphs = withEntryGraphs
						? List.of(vf.createIRI(context), vf.createIRI(context + "/metadata/" + i))
						: List.of(vf.createIRI(context));
				for (IRI graph : graphs) {
					rc.add(subject, p, vf.createLiteral("o" + i), graph);
					if (i % 2 == 0) {
						rc.add(subject, q, vf.createLiteral("v" + i), graph);
					}
				}
			}
		}
		return repository;
	}

	/**
	 * Evaluates {@code query} within {@code budget}, rewritten as /sparql rewrites it with entry graphs hidden or
	 * exposed, or as it is if {@code hidden} is null.
	 */
	private static List<BindingSet> evaluate(SailRepository repository, String query, Boolean hidden,
			QueryBudget budget) {
		try (RepositoryConnection rc = repository.getConnection()) {
			SailTupleQuery tupleQuery = (SailTupleQuery) rc.prepareTupleQuery(query);
			if (Boolean.TRUE.equals(hidden)) {
				ContextGraphRewriter.hideEntryGraphs(tupleQuery.getParsedQuery(), BASE);
			} else if (Boolean.FALSE.equals(hidden)) {
				ContextGraphRewriter.restrictDefaultGraph(tupleQuery.getParsedQuery().getTupleExpr(), BASE);
			}
			return ScopedValue.where(QueryBudget.CURRENT, budget)
					.call(() -> QueryResults.asList(tupleQuery.evaluate()));
		}
	}

	private static QueryBudget budget(String contextGraphPrefix, boolean graphPatternsRestricted) {
		return new QueryBudget(1_000_000, System.nanoTime() + TimeUnit.HOURS.toNanos(1), contextGraphPrefix,
				graphPatternsRestricted);
	}
}
