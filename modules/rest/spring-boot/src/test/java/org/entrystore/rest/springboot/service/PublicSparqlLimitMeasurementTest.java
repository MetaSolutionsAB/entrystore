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
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.entrystore.impl.PublicRepository;
import org.entrystore.impl.RepositoryManagerImpl;
import org.entrystore.rest.springboot.model.exception.CustomResponseException;
import org.entrystore.rest.springboot.util.SparqlResultFormat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.net.URI;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Reports the peak heap of public SPARQL queries at the default limits, on data shaped as the public repository
 * stores it: each statement in its entry's graph and in its context's graph. Run it to check the default of
 * {@code max-intermediate-solutions} against a heap size:
 * {@code ./mvnw clean test -pl modules/rest/spring-boot -Dtest=PublicSparqlLimitMeasurementTest
 * -Dentrystore.sparql.measure=true}. It asserts nothing.
 */
@EnabledIfSystemProperty(named = "entrystore.sparql.measure", matches = "true")
class PublicSparqlLimitMeasurementTest {

	private static final String BASE = "http://example.org/store/";

	private static final String NS = "http://example.org/ns#";

	private static final String PREFIX = "PREFIX ex: <" + NS + "> ";

	private static final int AWARDS = 1000;

	private static final int CONTEXTS = 10;

	private static final long DEFAULT_MAX_INTERMEDIATE_SOLUTIONS = 1_000_000L;

	private record Scenario(String name, boolean exposeEntryGraphs, String query) {
	}

	private static final List<Scenario> SCENARIOS = List.of(
			new Scenario("five patterns, six OPTIONALs, DISTINCT, ORDER BY", false, PREFIX + """
					SELECT DISTINCT ?award ?laureate ?year ?category ?prize ?label ?motivation ?order ?portion
					       ?amount ?date
					WHERE {
					  ?award a ex:Award ; ex:laureate ?laureate ; ex:year ?year ; ex:category ?category ;
					         ex:partOf ?prize .
					  OPTIONAL { ?award ex:label ?label } OPTIONAL { ?award ex:motivation ?motivation }
					  OPTIONAL { ?award ex:sortOrder ?order } OPTIONAL { ?award ex:portion ?portion }
					  OPTIONAL { ?award ex:amount ?amount } OPTIONAL { ?award ex:date ?date }
					} ORDER BY ?year ?category
					"""),
			new Scenario("each pattern in its own GRAPH, entry graphs exposed", true, PREFIX + """
					SELECT DISTINCT ?award ?year ?category WHERE {
					  GRAPH ?g1 { ?award a ex:Award } GRAPH ?g2 { ?award ex:year ?year }
					  GRAPH ?g3 { ?award ex:category ?category } GRAPH ?g4 { ?award ex:laureate ?laureate }
					  GRAPH ?g5 { ?award ex:partOf ?prize }
					} ORDER BY ?year
					"""),
			new Scenario("three-way join on a shared category, sorted", false, PREFIX + """
					SELECT ?a ?b ?d WHERE { ?a ex:category ?c . ?b ex:category ?c . ?d ex:category ?c }
					ORDER BY ?a ?b ?d
					"""));

	private static Repository repository;

	@BeforeAll
	static void fillRepository() {
		MemoryStore store = new MemoryStore();
		store.setEvaluationStrategyFactory(new BoundedEvaluationStrategyFactory());
		repository = new SailRepository(store);
		repository.init();
		try (RepositoryConnection rc = repository.getConnection()) {
			ValueFactory vf = rc.getValueFactory();
			rc.begin();
			for (int i = 0; i < AWARDS; i++) {
				int context = i % CONTEXTS;
				Resource[] graphs = {vf.createIRI(BASE + context + "/metadata/" + i), vf.createIRI(BASE + context)};
				IRI award = vf.createIRI(NS + "award" + i);
				rc.add(award, RDF.TYPE, vf.createIRI(NS + "Award"), graphs);
				add(rc, award, "laureate", vf.createIRI(NS + "laureate" + (i % 900)), graphs);
				add(rc, award, "year", vf.createLiteral(1901 + i % 120), graphs);
				add(rc, award, "category", vf.createIRI(NS + "category" + (i % 6)), graphs);
				add(rc, award, "partOf", vf.createIRI(NS + "prize" + (i % 600)), graphs);
				add(rc, award, "label", vf.createLiteral("Award " + i, "en"), graphs);
				add(rc, award, "motivation", vf.createLiteral("Motivation " + i, "en"), graphs);
				add(rc, award, "sortOrder", vf.createLiteral(1 + i % 3), graphs);
				add(rc, award, "portion", vf.createLiteral("1/" + (1 + i % 3)), graphs);
				add(rc, award, "amount", vf.createLiteral(100_000 + i), graphs);
				add(rc, award, "date", vf.createLiteral((1901 + i % 120) + "-12-10"), graphs);
			}
			rc.commit();
		}
	}

	@AfterAll
	static void shutDown() {
		repository.shutDown();
	}

	@Test
	void reportPeakHeapPerScenario() throws Exception {
		for (Scenario scenario : SCENARIOS) {
			SparqlService service = service(scenario.exposeEntryGraphs());
			System.gc();
			List<MemoryPoolMXBean> heapPools = ManagementFactory.getMemoryPoolMXBeans().stream()
					.filter(pool -> pool.getType() == MemoryType.HEAP && pool.isValid())
					.toList();
			heapPools.forEach(MemoryPoolMXBean::resetPeakUsage);
			long started = System.nanoTime();
			String outcome;
			try {
				service.runQuery(SparqlResultFormat.SPARQL_RESULTS_JSON, scenario.query(), null,
						OutputStream.nullOutputStream());
				outcome = "200";
			} catch (CustomResponseException e) {
				outcome = e.getStatus().value() + " " + e.getMessage();
			} catch (RuntimeException e) {
				outcome = e.getClass().getSimpleName() + " " + e.getMessage();
			}
			long peakBytes = heapPools.stream().mapToLong(pool -> pool.getPeakUsage().getUsed()).sum();
			System.out.printf("%s: %s in %d ms, peak heap at most %d MB%n", scenario.name(), outcome,
					TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), peakBytes / (1024 * 1024));
		}
	}

	private static void add(RepositoryConnection rc, IRI subject, String predicate, Value object,
			Resource... graphs) {
		rc.add(subject, rc.getValueFactory().createIRI(NS + predicate), object, graphs);
	}

	private static SparqlService service(boolean exposeEntryGraphs) throws Exception {
		RepositoryManagerImpl repositoryManager = mock(RepositoryManagerImpl.class);
		PublicRepository publicRepository = mock(PublicRepository.class);
		when(repositoryManager.getPublicRepository()).thenReturn(publicRepository);
		when(publicRepository.getConnection()).thenAnswer(_ -> repository.getConnection());
		when(repositoryManager.getRepositoryURL()).thenReturn(URI.create(BASE).toURL());
		return new SparqlService(repositoryManager, mock(ContextService.class), mock(ReservedNamesService.class),
				10, 64L * 1024 * 1024, 4, exposeEntryGraphs, 1, DEFAULT_MAX_INTERMEDIATE_SOLUTIONS,
				new SparqlQueryShapeGuard(50, 4, false), new PublicQueryHeapBreaker(false));
	}
}
