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

import org.entrystore.rest.springboot.model.exception.CustomResponseException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

/**
 * 503 with Retry-After for a public SPARQL query the endpoint cannot run now. Has no stack trace: it marks expected
 * load, and AppExceptionHandler logs every one.
 */
final class SparqlBusyException extends CustomResponseException {

	SparqlBusyException(String message, int retryAfterSeconds) {
		super(message, HttpStatus.SERVICE_UNAVAILABLE, retryAfterHeaders(retryAfterSeconds));
	}

	private static HttpHeaders retryAfterHeaders(int retryAfterSeconds) {
		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.RETRY_AFTER, Integer.toString(Math.max(1, retryAfterSeconds)));
		return headers;
	}

	@Override
	public synchronized Throwable fillInStackTrace() {
		return this;
	}
}
