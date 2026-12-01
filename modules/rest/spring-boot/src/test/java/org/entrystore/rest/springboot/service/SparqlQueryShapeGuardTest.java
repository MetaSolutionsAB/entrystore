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

import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.algebra.TupleExpr;
import org.eclipse.rdf4j.query.parser.QueryParserUtil;
import org.entrystore.rest.springboot.model.exception.BadRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SparqlQueryShapeGuardTest {

	private static final String PREFIX = "PREFIX ex: <http://example.org/ns#> ";

	private static final String UNCONNECTED = "SPARQL query joins patterns that share no variable";

	private final SparqlQueryShapeGuard guard = new SparqlQueryShapeGuard(50, 4, true);

	static Stream<Arguments> connectedQueries() {
		return Stream.of(
				Arguments.of("one pattern", "SELECT * WHERE { ?s ?p ?o }"),
				Arguments.of("patterns sharing a variable", "SELECT * WHERE { ?a ex:p ?b . ?b ex:q ?c }"),
				Arguments.of("connected through a third pattern",
						"SELECT * WHERE { ?a ex:p ?x . ?b ex:q ?y . ?x ex:r ?y }"),
				Arguments.of("sequence path", "SELECT * WHERE { ?a ex:p/ex:q/ex:r ?b }"),
				Arguments.of("OPTIONAL sharing a variable", "SELECT * WHERE { ?a ex:p ?b OPTIONAL { ?a ex:q ?c } }"),
				Arguments.of("OPTIONAL first in its group", "SELECT * WHERE { OPTIONAL { ?a ex:q ?c } }"),
				Arguments.of("VALUES", "SELECT * WHERE { VALUES ?x { 1 2 } ?a ex:p ?b }"),
				Arguments.of("VALUES connecting two patterns",
						"SELECT * WHERE { ?a ex:p ?x . ?b ex:q ?y . VALUES (?x ?y) { (1 2) } }"),
				Arguments.of("subquery aggregating without GROUP BY",
						"SELECT * WHERE { { SELECT (COUNT(*) AS ?n) WHERE { ?s ?p ?o } } ?a ex:p ?b }"),
				Arguments.of("BIND without patterns", "SELECT * WHERE { BIND(1 AS ?x) ?a ex:p ?b }"),
				Arguments.of("BIND in an OPTIONAL without patterns",
						"SELECT * WHERE { OPTIONAL { BIND(ex:g AS ?g) } GRAPH ?g { ?a ex:p ?b } }"),
				Arguments.of("constant subjects",
						"SELECT ?t ?n WHERE { ex:dataset ex:title ?t . ex:stats ex:count ?n }"),
				Arguments.of("constant subject of a sequence path",
						"SELECT * WHERE { ex:a ex:p/ex:q ?x . ex:b ex:p ?y }"),
				Arguments.of("variable BIND computes from a pattern variable",
						"SELECT * WHERE { ?s ex:p ?o . BIND(STR(?o) AS ?x) ?y ex:q ?x }"),
				Arguments.of("IRI built by BIND", "SELECT * WHERE { ?e ex:id ?id . "
						+ "BIND(IRI(CONCAT(\"http://example.org/\", STR(?id))) AS ?r) ?r ?p ?o }"),
				Arguments.of("variable renamed by a subquery",
						"SELECT * WHERE { { SELECT (?s AS ?d) WHERE { ?s a ex:T } } ?d ?p ?o }"),
				Arguments.of("NOT EXISTS joined through the enclosing pattern", "SELECT ?d WHERE { ?d ex:publisher ?p "
						+ "FILTER NOT EXISTS { ?d ex:title ?t . ?p ex:name ?n } }"),
				Arguments.of("OPTIONAL joined through the enclosing pattern",
						"SELECT * WHERE { ?d ex:publisher ?p OPTIONAL { ?d ex:title ?t . ?p ex:name ?n } }"),
				Arguments.of("EXISTS bound before ORDER BY",
						"SELECT ?s ?k WHERE { ?s ?p ?o BIND(EXISTS { ?s ex:q ?v } AS ?k) } ORDER BY ?k"),
				Arguments.of("chained OPTIONALs", "SELECT * WHERE { ?s a ex:T . "
						+ "OPTIONAL { ?s ex:p ?c } OPTIONAL { ?c ex:name ?n } }"),
				Arguments.of("OPTIONAL chained through a group in an OPTIONAL", "SELECT * WHERE { ?s ex:p ?o . "
						+ "OPTIONAL { ?o ex:q ?z . ?z ex:r ?y } OPTIONAL { ?y ex:w ?k } }"),
				Arguments.of("EXISTS in an aggregate joined through the grouped pattern", "SELECT "
						+ "(SUM(IF(EXISTS { ?x ex:p ?a . ?y ex:q ?b }, 1, 0)) AS ?n) WHERE { ?x ex:r ?y }"),
				Arguments.of("EXISTS joined through a variable an OPTIONAL binds", "SELECT * WHERE { ?s a ex:T "
						+ "OPTIONAL { ?s ex:p ?c } FILTER EXISTS { ?s ex:q ?v . ?c ex:name ?n } }"),
				Arguments.of("EXISTS in an aggregate joined through a variable an OPTIONAL binds", "SELECT "
						+ "(SUM(IF(EXISTS { ?s ex:q ?v . ?c ex:name ?n }, 1, 0)) AS ?k) "
						+ "WHERE { ?s a ex:T OPTIONAL { ?s ex:p ?c } }"),
				Arguments.of("EXISTS in an OPTIONAL's FILTER joined through both sides", "SELECT * WHERE { ?s a ex:T "
						+ "OPTIONAL { ?s ex:p ?c FILTER EXISTS { ?c ex:q ?v . ?s ex:r ?w } } }"),
				Arguments.of("UNION of unrelated patterns", "SELECT * WHERE { { ?a ex:p ?b } UNION { ?c ex:q ?d } }"),
				Arguments.of("MINUS of unrelated patterns", "SELECT * WHERE { ?a ex:p ?b MINUS { ?c ex:q ?d } }"));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("connectedQueries")
	void check_connectedQuery_passes(String name, String query) {
		assertDoesNotThrow(() -> guard.check(parse(query)));
	}

	static Stream<Arguments> unconnectedQueries() {
		return Stream.of(
				Arguments.of("two unrelated patterns", "SELECT * WHERE { ?a ?b ?c . ?d ?e ?f }"),
				Arguments.of("unrelated patterns with constant objects",
						"SELECT * WHERE { ?s a ex:A . ?t a ex:B }"),
				Arguments.of("patterns sharing only their predicate", "SELECT * WHERE { ?a ex:p ?b . ?c ex:p ?d }"),
				Arguments.of("OPTIONAL sharing only a predicate",
						"SELECT * WHERE { ?a ex:p ?b OPTIONAL { ?c ex:p ?d } }"),
				Arguments.of("OPTIONAL without a shared variable",
						"SELECT * WHERE { ?a ex:p ?b OPTIONAL { ?c ex:q ?d } }"),
				Arguments.of("in a subquery",
						"SELECT * WHERE { { SELECT * WHERE { ?a ex:p ?b . ?c ex:q ?d } } }"),
				Arguments.of("in EXISTS",
						"SELECT * WHERE { ?s ?p ?o FILTER EXISTS { ?a ex:p ?b . ?c ex:q ?d } }"),
				Arguments.of("in an OPTIONAL", "SELECT * WHERE { ?s ?p ?o OPTIONAL { ?s ex:p ?b . ?c ex:q ?d } }"),
				Arguments.of("in EXISTS in an OPTIONAL's FILTER", "SELECT * WHERE { ?s ?p ?o "
						+ "OPTIONAL { ?s ex:p ?b FILTER EXISTS { ?a ex:q ?x . ?c ex:r ?d } } }"),
				Arguments.of("subquery with GROUP BY", "SELECT * WHERE { "
						+ "{ SELECT ?x (COUNT(*) AS ?n) WHERE { ?x ex:p ?y } GROUP BY ?x } ?a ex:q ?b }"),
				Arguments.of("variable shared with one UNION branch only",
						"SELECT * WHERE { ?a ?p ?b . { ?c ?q ?d } UNION { ?a ?r ?e } }"),
				Arguments.of("variable a subquery projects but does not bind",
						"SELECT * WHERE { ?a ?p ?b { SELECT ?c ?a WHERE { ?c ?q ?d } } }"),
				Arguments.of("variable set by BIND on both sides",
						"SELECT * WHERE { { ?a ?b ?c BIND(1 AS ?k) } { ?d ?e ?f BIND(1 AS ?k) } }"),
				Arguments.of("variable bound only in OPTIONAL on both sides", "SELECT * WHERE { "
						+ "{ ?a ?b ?c OPTIONAL { ?a ex:p ?z } } { ?d ?e ?f OPTIONAL { ?d ex:p ?z } } }"),
				Arguments.of("variable computed only inside OPTIONAL", "SELECT * WHERE { "
						+ "{ ?a ?b ?c OPTIONAL { ?a ex:p ?z BIND(STR(?z) AS ?k) } } { ?d ?e ?k } }"),
				Arguments.of("pattern in EXISTS not joined to the enclosing one", "SELECT ?d WHERE { "
						+ "?d ex:publisher ?p FILTER EXISTS { ?d ex:title ?t . ?x ex:name ?n } }"),
				Arguments.of("pattern joined through a variable only an OPTIONAL binds",
						"SELECT * WHERE { ?s a ex:T OPTIONAL { ?s ex:p ?c } ?c ex:name ?n }"));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("unconnectedQueries")
	void check_unconnectedQuery_isRejected(String name, String query) {
		BadRequestException thrown = assertThrows(BadRequestException.class, () -> guard.check(parse(query)));
		assertEquals(UNCONNECTED, thrown.getMessage());
	}

	@Test
	void check_existsInOrderBy_isRejected() {
		String sortedByExists = "SELECT ?s WHERE { ?s ?p ?o } ORDER BY ASC(EXISTS { ?s ex:q ?v })";

		BadRequestException thrown = assertThrows(BadRequestException.class,
				() -> guard.check(parse(sortedByExists)));
		assertEquals("SPARQL query uses EXISTS in ORDER BY", thrown.getMessage());
	}

	@Test
	void check_unconnectedQueryWithTheRuleOff_passes() {
		SparqlQueryShapeGuard permissive = new SparqlQueryShapeGuard(50, 4, false);

		assertDoesNotThrow(() -> permissive.check(parse("SELECT * WHERE { ?a ?b ?c . ?d ?e ?f }")));
	}

	@Test
	void check_maximumTriplePatterns_passes() {
		assertDoesNotThrow(() -> guard.check(parse(patterns(50))));
	}

	@Test
	void check_moreThanTheMaximumTriplePatterns_isRejected() {
		BadRequestException thrown = assertThrows(BadRequestException.class, () -> guard.check(parse(patterns(51))));
		assertEquals("SPARQL query has more than 50 triple patterns", thrown.getMessage());
	}

	@Test
	void check_triplePatternsOfAPath_count() {
		SparqlQueryShapeGuard twoPatterns = new SparqlQueryShapeGuard(2, 4, true);

		String threePatterns = "SELECT * WHERE { ?a ex:p/ex:q/ex:r ?b }";

		assertThrows(BadRequestException.class, () -> twoPatterns.check(parse(threePatterns)));
	}

	@Test
	void check_triplePatternsOfAnAggregate_countOnce() {
		SparqlQueryShapeGuard twoPatterns = new SparqlQueryShapeGuard(2, 4, true);

		String twoPatternsOneInAnAggregate = "SELECT (SUM(IF(EXISTS { ?x ex:p ?a }, 1, 0)) AS ?n) WHERE { ?x ex:r ?y }";

		assertDoesNotThrow(() -> twoPatterns.check(parse(twoPatternsOneInAnAggregate)));
	}

	@Test
	void check_maximumPathClosures_passes() {
		assertDoesNotThrow(() -> guard.check(parse(closures(4))));
	}

	@Test
	void check_moreThanTheMaximumPathClosures_isRejected() {
		BadRequestException thrown = assertThrows(BadRequestException.class, () -> guard.check(parse(closures(5))));
		assertEquals("SPARQL query has more than 4 transitive property paths", thrown.getMessage());
	}

	@Test
	void check_maximumClauses_passes() {
		assertDoesNotThrow(() -> guard.check(parse(filters(199))));
	}

	@Test
	void check_moreThanTheMaximumClauses_isRejected() {
		BadRequestException thrown = assertThrows(BadRequestException.class, () -> guard.check(parse(filters(200))));
		assertEquals("SPARQL query has more than 200 OPTIONAL, BIND, FILTER, UNION, MINUS, VALUES and SELECT clauses",
				thrown.getMessage());
	}

	/** Each clause is one node of the kind, so the test fails if that kind is not counted. */
	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', value = {
			"BIND     | BIND(1 AS ?x%d)",
			"VALUES   | VALUES ?x%d { 1 }",
			"UNION    | { } UNION { }",
			"OPTIONAL | OPTIONAL { }",
			"MINUS    | MINUS { }",
			"subquery | { SELECT * WHERE { } }"})
	void check_moreThanTheMaximumClausesOfOneKind_isRejected(String kind, String clause) {
		String oneHundredClauses = IntStream.range(0, 100)
				.mapToObj(clause::formatted)
				.collect(Collectors.joining(" "));
		String query = "SELECT * WHERE { ?s ex:p ?o " + oneHundredClauses + " }";

		BadRequestException thrown = assertThrows(BadRequestException.class,
				() -> new SparqlQueryShapeGuard(25, 4, true).check(parse(query)));
		assertEquals("SPARQL query has more than 100 OPTIONAL, BIND, FILTER, UNION, MINUS, VALUES and SELECT clauses",
				thrown.getMessage());
	}

	@Test
	void check_optionalPaths_areNoClosures() {
		String fiveOptionalSteps = "SELECT * WHERE { ?a ex:p? ?b . ?b ex:p? ?c . ?c ex:p? ?d . ?d ex:p? ?e . "
				+ "?e ex:p? ?f }";

		assertDoesNotThrow(() -> guard.check(parse(fiveOptionalSteps)));
	}

	@Test
	void maxTriplePatterns_isReadFromItsKey() {
		SparqlQueryShapeGuard configured = configuredGuard("entrystore.repository.public.sparql.max-triple-patterns=1");

		BadRequestException thrown = assertThrows(BadRequestException.class,
				() -> configured.check(parse(patterns(2))));
		assertEquals("SPARQL query has more than 1 triple patterns", thrown.getMessage());
	}

	@Test
	void maxPathClosures_isReadFromItsKey() {
		SparqlQueryShapeGuard configured = configuredGuard("entrystore.repository.public.sparql.max-path-closures=1");

		BadRequestException thrown = assertThrows(BadRequestException.class,
				() -> configured.check(parse(closures(2))));
		assertEquals("SPARQL query has more than 1 transitive property paths", thrown.getMessage());
	}

	@Test
	void rejectCrossProducts_isReadFromItsKey() {
		SparqlQueryShapeGuard configured = configuredGuard(
				"entrystore.repository.public.sparql.reject-cross-products=on");

		BadRequestException thrown = assertThrows(BadRequestException.class,
				() -> configured.check(parse("SELECT * WHERE { ?a ?b ?c . ?d ?e ?f }")));
		assertEquals(UNCONNECTED, thrown.getMessage());
	}

	@Test
	void rejectCrossProducts_isOffByDefault() {
		SparqlQueryShapeGuard configured = configuredGuard();

		assertDoesNotThrow(() -> configured.check(parse("SELECT * WHERE { ?a ?b ?c . ?d ?e ?f }")));
	}

	@ParameterizedTest(name = "max-triple-patterns={0}, max-path-closures={1}")
	@CsvSource({"0, 4", "-1, 4", "50, 0", "50, -1"})
	void constructor_limitNotPositive_throws(int maxTriplePatterns, int maxPathClosures) {
		assertThrows(IllegalStateException.class,
				() -> new SparqlQueryShapeGuard(maxTriplePatterns, maxPathClosures, true));
	}

	/** The guard as Spring creates it with {@code properties} set. */
	private static SparqlQueryShapeGuard configuredGuard(String... properties) {
		AtomicReference<SparqlQueryShapeGuard> guard = new AtomicReference<>();
		new ApplicationContextRunner().withUserConfiguration(SparqlQueryShapeGuard.class)
				.withPropertyValues(properties)
				.run(context -> guard.set(context.getBean(SparqlQueryShapeGuard.class)));
		return guard.get();
	}

	/** {@code count} patterns of one subject, so they are connected. */
	private static String patterns(int count) {
		return "SELECT * WHERE { " + IntStream.range(0, count)
				.mapToObj(i -> "?s ex:p" + i + " ?o" + i + " .")
				.collect(Collectors.joining(" ")) + " }";
	}

	/** One pattern under {@code count} FILTERs and the query's own projection, which counts as a clause too. */
	private static String filters(int count) {
		return "SELECT * WHERE { ?s ex:p ?o " + IntStream.range(0, count)
				.mapToObj(i -> "FILTER(?o != " + i + ")")
				.collect(Collectors.joining(" ")) + " }";
	}

	/** {@code count} chained {@code p+} paths. */
	private static String closures(int count) {
		return "SELECT * WHERE { " + IntStream.range(0, count)
				.mapToObj(i -> "?n" + i + " ex:p+ ?n" + (i + 1) + " .")
				.collect(Collectors.joining(" ")) + " }";
	}

	private static TupleExpr parse(String query) {
		return QueryParserUtil.parseTupleQuery(QueryLanguage.SPARQL, PREFIX + query, null).getTupleExpr();
	}
}
