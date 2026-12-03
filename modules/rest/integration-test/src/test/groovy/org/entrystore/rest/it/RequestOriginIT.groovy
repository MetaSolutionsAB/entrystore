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

package org.entrystore.rest.it

import groovy.json.JsonSlurper
import org.entrystore.rest.it.util.EntryStoreClient

import static java.net.HttpURLConnection.HTTP_CREATED
import static java.net.HttpURLConnection.HTTP_FORBIDDEN
import static java.net.HttpURLConnection.HTTP_OK
import static java.net.HttpURLConnection.HTTP_UNAUTHORIZED

/**
 * The origin check of state-changing requests on the shared app, which leaves
 * {@code entrystore.csrf.origin-check} at its default. The foreign origin is on the app's
 * {@code entrystore.cors.origins} but not on its credentials list, and each rejection is identified by
 * the check's own error text.
 */
class RequestOriginIT extends BaseSpec {

	private static final String GROUPS_PATH = '/_principals/groups'
	private static final String FOREIGN_ORIGIN = 'http://example.com'
	private static final String CREDENTIALS_ORIGIN = 'http://localhost:3000'
	private static final String REJECTED = 'Requests from this origin are not accepted'

	def "POST with the session cookie from a foreign origin is answered 403 and the session stays valid"() {
		when:
		def conn = EntryStoreClient.postRequest(GROUPS_PATH, '{}', 'admin', 'application/json',
			['Origin': FOREIGN_ORIGIN, 'Sec-Fetch-Site': 'cross-site'])

		then:
		conn.getResponseCode() == HTTP_FORBIDDEN
		new JsonSlurper().parseText(conn.errorStream.text).error == REJECTED
		conn.getHeaderFields()['Set-Cookie'] == null

		and: 'the same session still works'
		EntryStoreClient.getRequest('/auth/user', 'admin').getResponseCode() == HTTP_OK
	}

	def "POST with the session cookie and only a foreign Origin header is answered 403"() {
		when:
		def conn = EntryStoreClient.postRequest(GROUPS_PATH, '{}', 'admin', 'application/json',
			['Origin': FOREIGN_ORIGIN])

		then:
		conn.getResponseCode() == HTTP_FORBIDDEN
		new JsonSlurper().parseText(conn.errorStream.text).error == REJECTED
	}

	def "POST with the session cookie from an origin on the credentials list succeeds"() {
		when:
		def conn = EntryStoreClient.postRequest(GROUPS_PATH, '{}', 'admin', 'application/json',
			['Origin': CREDENTIALS_ORIGIN, 'Sec-Fetch-Site': 'cross-site'])

		then:
		conn.getResponseCode() == HTTP_CREATED
	}

	def "POST with the session cookie and Sec-Fetch-Site same-origin succeeds"() {
		when:
		def conn = EntryStoreClient.postRequest(GROUPS_PATH, '{}', 'admin', 'application/json',
			['Sec-Fetch-Site': 'same-origin'])

		then:
		conn.getResponseCode() == HTTP_CREATED
	}

	def "POST with the session cookie and the base URL's origin succeeds"() {
		when:
		def conn = EntryStoreClient.postRequest(GROUPS_PATH, '{}', 'admin', 'application/json',
			['Origin': EntryStoreClient.origin])

		then:
		conn.getResponseCode() == HTTP_CREATED
	}

	def "POST with Basic credentials from a foreign origin is answered 403"() {
		given:
		def basicAuth = 'Basic ' + Base64.getEncoder().encodeToString('admin:adminpass'.getBytes())

		when:
		def conn = EntryStoreClient.postRequest(GROUPS_PATH, '{}', '', 'application/json',
			['Authorization': basicAuth, 'Origin': FOREIGN_ORIGIN])

		then:
		conn.getResponseCode() == HTTP_FORBIDDEN
		new JsonSlurper().parseText(conn.errorStream.text).error == REJECTED
	}

	def "POST without credentials from a foreign origin is not checked"() {
		when:
		def conn = EntryStoreClient.postRequest(GROUPS_PATH, '{}', '', 'application/json',
			['Origin': FOREIGN_ORIGIN, 'Sec-Fetch-Site': 'cross-site'])

		then: 'the guest is refused by the access check, not by the origin check'
		conn.getResponseCode() == HTTP_UNAUTHORIZED
		new JsonSlurper().parseText(conn.errorStream.text).error != REJECTED
	}

	def "GET with the session cookie from a foreign origin succeeds"() {
		when:
		def conn = EntryStoreClient.getRequest('/auth/user', 'admin', 'application/json',
			['Origin': FOREIGN_ORIGIN, 'Sec-Fetch-Site': 'cross-site'])

		then:
		conn.getResponseCode() == HTTP_OK
	}
}
