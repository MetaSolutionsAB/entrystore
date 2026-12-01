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

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.eclipse.rdf4j.http.client.QueryCircuitBreaker;
import org.eclipse.rdf4j.http.client.QueryCircuitBreaker.CircuitBreakerException;
import org.eclipse.rdf4j.http.client.QueryCircuitBreakerHandle;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Lets RDF4J's query circuit breaker reject public SPARQL queries while the heap is under pressure, and cancel a
 * running one that sorts, groups or removes duplicates: RDF4J 6.1 cancels only a query that has reached such an
 * operator. The breaker watches the whole JVM, but only queries run through {@link #run} can be rejected or cancelled.
 * Its thresholds are the {@code rdf4j.query.breaker.*} system properties, which it reads on every check.
 */
@Slf4j
@Component
public class PublicQueryHeapBreaker {

	private static final String REPOSITORY_ID = "public";

	private static final int DEFAULT_RETRY_AFTER_SECONDS = 5;

	private final boolean enabled;

	/**
	 * @param enabled when on, sets {@code rdf4j.query.breaker.enabled=true} unless that system property is already set
	 * @throws IllegalStateException when on and that system property is set to a value RDF4J does not read as true,
	 *                               which would turn the breaker off
	 */
	public PublicQueryHeapBreaker(
			@Value("${entrystore.repository.public.sparql.heap-breaker:false}") boolean enabled) {
		this.enabled = enabled;
		if (enabled) {
			String breakerEnabled = System.getProperty(QueryCircuitBreaker.ENABLED_PROPERTY);
			if (breakerEnabled == null) {
				System.setProperty(QueryCircuitBreaker.ENABLED_PROPERTY, "true");
			} else if (!Boolean.parseBoolean(breakerEnabled)) {
				throw new IllegalStateException("entrystore.repository.public.sparql.heap-breaker is on, but "
						+ QueryCircuitBreaker.ENABLED_PROPERTY + "=" + breakerEnabled + " turns RDF4J's breaker off");
			}
			log.info("Public SPARQL heap breaker is on");
		}
	}

	/**
	 * Runs {@code evaluation}, which evaluates {@code query} on {@code connection} on the calling thread, as a query
	 * the breaker may reject before it starts or cancel while it runs.
	 *
	 * @throws SparqlBusyException when the breaker rejects or cancels the query
	 */
	void run(String query, RepositoryConnection connection, Runnable evaluation) {
		if (!enabled) {
			evaluation.run();
			return;
		}
		QueryCircuitBreaker breaker = QueryCircuitBreaker.getInstance();
		QueryCircuitBreakerHandle handle = breaker.register(QueryCircuitBreakerHandle.Source.SERVER, REPOSITORY_ID,
				query);
		try {
			breaker.<Void, RuntimeException>execute(handle, connection, () -> {
				evaluation.run();
				return null;
			});
		} catch (RuntimeException e) {
			CircuitBreakerException breakerException = ExceptionUtils.throwableOfType(e,
					CircuitBreakerException.class);
			if (breakerException != null) {
				throw rejected(handle, breakerException.getRetryAfterSeconds());
			}
			if (!handle.isCancelRequested()) {
				throw e;
			}
			// A cancelled query can also fail on its connection, which the breaker closes.
			SparqlBusyException rejected = rejected(handle, DEFAULT_RETRY_AFTER_SECONDS);
			rejected.addSuppressed(e);
			throw rejected;
		} finally {
			breaker.complete(handle);
		}
		// Closing the connection of a cancelled query ends its iterations, so it can also return a cut-off result.
		if (handle.isCancelRequested()) {
			throw rejected(handle, DEFAULT_RETRY_AFTER_SECONDS);
		}
	}

	private static SparqlBusyException rejected(QueryCircuitBreakerHandle handle, int retryAfterSeconds) {
		if (handle.isCancelRequested()) {
			// The breaker interrupts the thread of a query it cancels; the query has ended, so the thread goes on.
			Thread.interrupted();
		}
		return new SparqlBusyException("SPARQL endpoint is busy; retry later", retryAfterSeconds);
	}
}
