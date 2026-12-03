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

import org.entrystore.rest.it.util.EntryStoreClient

import static java.net.HttpURLConnection.HTTP_CREATED
import static java.net.HttpURLConnection.HTTP_OK

// Starts its own app with entrystore.csrf.origin-check=false; RequestOriginIT covers the default on the shared app.
// The Zzz prefix sorts this class after all shared-app ITs under Failsafe's alphabetical runOrder.
class ZzzRequestOriginCheckOffIT extends BaseSpec {

	def setupSpec() {
		stopPreexistingAppIfRunning()
		startOwnedApp(['--entrystore.csrf.origin-check=false'])
	}

	def "POST with the session cookie from a foreign origin succeeds when the origin check is off"() {
		given:
		def login = EntryStoreClient.postRequest('/auth/cookie',
			'auth_username=admin&auth_password=adminpass', '', 'application/x-www-form-urlencoded')
		assert login.getResponseCode() == HTTP_OK
		def authToken = EntryStoreClient.findCookieValue(login, 'auth_token')

		when:
		def conn = EntryStoreClient.postRequest('/_principals/groups', '{}', '', 'application/json',
			[Cookie: 'auth_token=' + authToken, 'Origin': 'http://example.com', 'Sec-Fetch-Site': 'cross-site'])

		then:
		conn.getResponseCode() == HTTP_CREATED
	}
}
