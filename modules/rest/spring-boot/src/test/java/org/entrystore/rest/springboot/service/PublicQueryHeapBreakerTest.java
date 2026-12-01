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

import org.eclipse.rdf4j.http.client.QueryCircuitBreaker;
import org.eclipse.rdf4j.http.client.QueryCircuitBreaker.CircuitBreakerException;
import org.eclipse.rdf4j.http.client.QueryExecutionContext;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.RepositoryException;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import java.time.Duration;

import static org.awaitility.Awaitility.await;
import static org.entrystore.rest.springboot.service.HeapBreakerProperties.setFreeHeapThresholds;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class PublicQueryHeapBreakerTest {

	/** Long enough for RDF4J's breaker to leave a pressure state that an earlier test left it in. */
	private static final Duration RECOVERY_WAIT = Duration.ofSeconds(5);

	private HeapBreakerProperties previous;

	private SailRepository repository;

	@BeforeEach
	void rememberProperties() {
		previous = new HeapBreakerProperties();
	}

	@AfterEach
	void restorePropertiesAndShutDown() {
		previous.restore();
		if (repository != null) {
			repository.shutDown();
		}
	}

	@Test
	void constructor_onWithoutTheRdf4jProperty_enablesTheBreaker() {
		System.clearProperty(QueryCircuitBreaker.ENABLED_PROPERTY);

		new PublicQueryHeapBreaker(true);

		assertEquals("true", System.getProperty(QueryCircuitBreaker.ENABLED_PROPERTY));
	}

	@Test
	void constructor_onFromItsKey_enablesTheBreaker() {
		System.clearProperty(QueryCircuitBreaker.ENABLED_PROPERTY);

		new ApplicationContextRunner().withUserConfiguration(PublicQueryHeapBreaker.class)
				.withPropertyValues("entrystore.repository.public.sparql.heap-breaker=on")
				.run(context -> assertEquals("true", System.getProperty(QueryCircuitBreaker.ENABLED_PROPERTY)));
	}

	@Test
	void constructor_onWithTheRdf4jPropertyTrue_keepsIt() {
		System.setProperty(QueryCircuitBreaker.ENABLED_PROPERTY, "TRUE");

		new PublicQueryHeapBreaker(true);

		assertEquals("TRUE", System.getProperty(QueryCircuitBreaker.ENABLED_PROPERTY));
	}

	@Test
	void constructor_onWithTheRdf4jPropertyNotTrue_throws() {
		System.setProperty(QueryCircuitBreaker.ENABLED_PROPERTY, "on");

		assertThrows(IllegalStateException.class, () -> new PublicQueryHeapBreaker(true));
	}

	@Test
	void constructor_offWithTheRdf4jPropertyNotTrue_keepsIt() {
		System.setProperty(QueryCircuitBreaker.ENABLED_PROPERTY, "false");

		new PublicQueryHeapBreaker(false);

		assertEquals("false", System.getProperty(QueryCircuitBreaker.ENABLED_PROPERTY));
	}

	@Test
	void run_onAndTheEvaluationFails_rethrowsTheFailure() {
		IllegalStateException failure = new IllegalStateException("evaluation failed");

		RuntimeException thrown = runOnWithoutPressure(() -> {
			throw failure;
		});

		assertSame(failure, thrown);
	}

	@Test
	void run_onAndCancelledWhileRunning_answers503() {
		boolean[] evaluated = {false};

		RuntimeException thrown = runOnWithoutPressure(() -> {
			evaluated[0] = true;
			checkpointUnderPressure();
		});

		assertTrue(evaluated[0]);
		SparqlBusyException rejected = assertInstanceOf(SparqlBusyException.class, thrown);
		assertEquals(HttpStatus.SERVICE_UNAVAILABLE, rejected.getStatus());
		assertEquals("7", rejected.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
		assertFalse(Thread.currentThread().isInterrupted());
	}

	@Test
	void run_onAndTheEvaluationSucceeds_runsItAndCompletesTheQuery() {
		boolean[] evaluated = {false};
		setFreeHeapThresholds("1");
		int runningBefore = QueryCircuitBreaker.getInstance().snapshotStatus().getActiveQueryCount();

		RuntimeException thrown = runOnWithoutPressure(() -> evaluated[0] = true);

		assertNull(thrown);
		assertTrue(evaluated[0]);
		assertEquals(runningBefore, QueryCircuitBreaker.getInstance().snapshotStatus().getActiveQueryCount());
		assertFalse(Thread.currentThread().isInterrupted());
	}

	@Test
	void run_onAndCancelledQueryFailsOnItsConnection_answers503() {
		RepositoryException closed = new RepositoryException("connection closed");

		RuntimeException thrown = runOnWithoutPressure(() -> {
			try {
				checkpointUnderPressure();
			} catch (CircuitBreakerException cancelled) {
				throw closed;
			}
		});

		SparqlBusyException rejected = assertInstanceOf(SparqlBusyException.class, thrown);
		assertSame(closed, rejected.getSuppressed()[0]);
		assertFalse(Thread.currentThread().isInterrupted());
	}

	@Test
	void run_onAndCancelledQueryReturnsACutOffResult_answers503() {
		boolean[] evaluated = {false};

		RuntimeException thrown = runOnWithoutPressure(() -> {
			evaluated[0] = true;
			try {
				checkpointUnderPressure();
			} catch (CircuitBreakerException cancelled) {
				// As an iteration ends when the breaker closes the connection, and the query returns what it has.
			}
		});

		assertTrue(evaluated[0]);
		SparqlBusyException rejected = assertInstanceOf(SparqlBusyException.class, thrown);
		assertEquals(HttpStatus.SERVICE_UNAVAILABLE, rejected.getStatus());
		assertFalse(Thread.currentThread().isInterrupted());
	}

	/**
	 * Runs {@code evaluation} through a breaker that is on, once RDF4J's breaker sees no pressure.
	 *
	 * @return what {@link PublicQueryHeapBreaker#run} threw, or null
	 */
	private RuntimeException runOnWithoutPressure(Runnable evaluation) {
		setFreeHeapThresholds("1");
		System.setProperty(QueryCircuitBreaker.CANCEL_COOLDOWN_MS_PROPERTY, "0");
		System.setProperty(QueryCircuitBreaker.RETRY_AFTER_SECONDS_PROPERTY, "7");
		PublicQueryHeapBreaker breaker = new PublicQueryHeapBreaker(true);
		await("RDF4J's query circuit breaker leaves its pressure state").atMost(RECOVERY_WAIT)
				.pollInterval(Duration.ofMillis(50))
				.until(() -> "NORMAL".equals(QueryCircuitBreaker.getInstance().snapshotStatus().getState()));
		repository = new SailRepository(new MemoryStore());
		try (RepositoryConnection rc = repository.getConnection()) {
			breaker.run("SELECT * WHERE { ?s ?p ?o }", rc, evaluation);
			return null;
		} catch (RuntimeException e) {
			return e;
		}
	}

	/** Puts the heap under critical pressure, as RDF4J's breaker sees it, at a checkpoint of the running query. */
	private static void checkpointUnderPressure() {
		setFreeHeapThresholds("1000000");
		QueryCircuitBreaker.getInstance().checkpoint(QueryExecutionContext.getHandle(), "test");
	}
}
