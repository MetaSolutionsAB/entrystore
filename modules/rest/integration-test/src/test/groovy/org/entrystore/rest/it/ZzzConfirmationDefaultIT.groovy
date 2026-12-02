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

import groovy.json.JsonOutput
import org.entrystore.rest.it.util.EntryStoreClient

import static java.net.HttpURLConnection.HTTP_OK

// Starts its own app without entrystore.auth.confirmation.legacy, which the shared BaseSpec app sets.
// The Zzz prefix sorts this class after all shared-app ITs under Failsafe's alphabetical runOrder.
class ZzzConfirmationDefaultIT extends BaseSpec {

	def setupSpec() {
		stopPreexistingAppIfRunning()
		startOwnedApp(['--entrystore.auth.recaptcha.url=' + getRecaptchaStubUrl()])
	}

	def "GET /auth/pwreset asks only for the email address when the confirmation mode is not configured"() {
		when:
		def conn = EntryStoreClient.getRequest('/auth/pwreset', '', 'text/html')

		then:
		conn.getResponseCode() == HTTP_OK
		def html = conn.inputStream.text
		html.contains('name="email"')
		!html.contains('name="password"')
	}

	def "POST /auth/pwreset needs no password when the confirmation mode is not configured"() {
		given:
		def requestBody = JsonOutput.toJson([email: 'confirmationDefault@test.com', grecaptcharesponse: 'anything'])

		when:
		def conn = EntryStoreClient.postRequest('/auth/pwreset', requestBody, '')

		then:
		conn.getResponseCode() == HTTP_OK
	}
}
