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

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The system properties of RDF4J's query circuit breaker as they were when this was created, to restore after a test
 * that sets them. A test that uses it must hold {@code @ResourceLock(Resources.SYSTEM_PROPERTIES)}.
 */
final class HeapBreakerProperties {

	private static final List<String> KEYS = List.of(QueryCircuitBreaker.ENABLED_PROPERTY,
			QueryCircuitBreaker.WARN_FREE_MB_PROPERTY, QueryCircuitBreaker.HIGH_FREE_MB_PROPERTY,
			QueryCircuitBreaker.CRITICAL_FREE_MB_PROPERTY, QueryCircuitBreaker.CANCEL_COOLDOWN_MS_PROPERTY,
			QueryCircuitBreaker.RETRY_AFTER_SECONDS_PROPERTY);

	private final Map<String, String> saved = new HashMap<>();

	HeapBreakerProperties() {
		KEYS.forEach(key -> saved.put(key, System.getProperty(key)));
	}

	void restore() {
		saved.forEach((key, value) -> {
			if (value == null) {
				System.clearProperty(key);
			} else {
				System.setProperty(key, value);
			}
		});
	}

	/** Turns RDF4J's breaker on with every free-heap threshold at {@code megabytes}. */
	static void setFreeHeapThresholds(String megabytes) {
		System.setProperty(QueryCircuitBreaker.ENABLED_PROPERTY, "true");
		System.setProperty(QueryCircuitBreaker.WARN_FREE_MB_PROPERTY, megabytes);
		System.setProperty(QueryCircuitBreaker.HIGH_FREE_MB_PROPERTY, megabytes);
		System.setProperty(QueryCircuitBreaker.CRITICAL_FREE_MB_PROPERTY, megabytes);
	}
}
