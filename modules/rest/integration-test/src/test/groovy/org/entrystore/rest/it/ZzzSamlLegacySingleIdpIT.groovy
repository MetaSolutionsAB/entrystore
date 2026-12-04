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
import spock.lang.Shared
import spock.lang.Stepwise

import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

import static java.net.HttpURLConnection.HTTP_OK

/**
 * A SAML login with an EntryStore 5.x single-IdP configuration (no idps list, no idp.{id} keys for the
 * protocol settings). No redirect-method is set, so the AuthnRequest goes out with the redirect binding.
 */
// Zzz prefix sorts this class after all shared-app ITs under Failsafe's alphabetical runOrder.
@Stepwise
class ZzzSamlLegacySingleIdpIT extends KeycloakBaseSpec {

	// below username and password must match the creds configured in Keycloak - "test-realm-keycloak.json"
	static def testUsername = 'testuserrr'
	static def testUserPassword = 'passworded'
	static def successLoginUrl = EntryStoreClient.origin + '/GREAT-SUCCESS/'
	static def failureLoginUrl = EntryStoreClient.origin + '/signin'
	static def legacyAcsUrl = EntryStoreClient.baseUrl + '/auth/saml'

	@Shared
	def idpRedirectUrl = ''

	def setupSpec() {
		stopPreexistingAppIfRunning()
		startKeycloakIfNeeded()

		log.info('Starting EntryStoreApp with a 5.x single-IdP SAML configuration')
		// No 'saml' profile and no spring.security.saml2.* keys. The registration id is the default-idp of
		// entrystore-it.properties (keycloak), which also sets idp.keycloak.user-auto-provisioning.
		startOwnedApp([
			'--entrystore.auth.saml=on',
			'--entrystore.auth.saml.relying-party-id=EntrystoreDev1',
			'--entrystore.auth.saml.idp-metadata.url=' + getKeycloakSamlRealmUrl() + '/descriptor',
			'--entrystore.auth.saml.assertion-consumer-service.url=' + legacyAcsUrl,
			'--entrystore.auth.saml.redirect-failure.url=' + failureLoginUrl
		])
	}

	def '1. GET /auth/saml should redirect to the IdP with the unsigned AuthnRequest of 5.x'() {
		when: 'the redirects of the service provider are followed up to the one that leaves for the IdP'
		def connection = EntryStoreClient.getRequest('/auth/saml' +
			convertMapToQueryParams([successurl: successLoginUrl]), null, null)
		def idpUrl = null
		for (int hop = 0; hop < 5 && idpUrl == null; hop++) {
			assert connection.getResponseCode() in [302, 303, 307]
			def location = connection.getHeaderField('Location')
			if (location.startsWith(getKeycloakSamlRealmUrl())) {
				idpUrl = location
			} else {
				connection = EntryStoreClient.getRequest(location, null, null)
			}
		}

		then: 'the request travels in the query string, without a signature'
		idpUrl != null
		def query = queryParameters(idpUrl)
		query.SAMLRequest != null
		query.RelayState != null
		!query.containsKey('Signature')
		!query.containsKey('SigAlg')

		and: 'it carries the 5.x settings'
		def authnRequest = inflate(query.SAMLRequest)
		// Single-IdP: the ACS URL is used as configured, without an idp parameter.
		authnRequest.contains('AssertionConsumerServiceURL="' + legacyAcsUrl + '"')
		authnRequest.contains('NameIDPolicy Format="urn:oasis:names:tc:SAML:1.1:nameid-format:unspecified"')
		authnRequest =~ /Issuer[^>]*>EntrystoreDev1</
		authnRequest.contains('ProtocolBinding="urn:oasis:names:tc:SAML:2.0:bindings:HTTP-POST"')
		authnRequest.contains('Destination="' + getKeycloakSamlRealmUrl() + '"')
		!authnRequest.contains('Signature')

		cleanup: 'store the redirect for the next step'
		this.idpRedirectUrl = idpUrl
	}

	def '2. POST the SAMLResponse to the 5.x assertion consumer service URL and complete authentication'() {
		given: 'the SAMLResponse form Keycloak returns after the login'
		assert this.idpRedirectUrl: 'idpRedirectUrl is empty, did the previous test step execute correctly?'
		def loginPageConn = EntryStoreClient.getRequest(this.idpRedirectUrl, null, null)
		assert loginPageConn.getResponseCode() == HTTP_OK
		def samlResponsePage = samlResponsePageAfterKeycloakLogin(loginPageConn.inputStream.text,
			EntryStoreClient.toCookieHeader(loginPageConn.getHeaderFields()['Set-Cookie']),
			testUsername, testUserPassword)
		assert formActionUrl(samlResponsePage) == legacyAcsUrl
		def spPostData = [SAMLResponse: hiddenInputValue(samlResponsePage, 'SAMLResponse')]
		def samlRelayState = hiddenInputValue(samlResponsePage, 'RelayState')
		if (samlRelayState) {
			spPostData['RelayState'] = samlRelayState
		}

		when: 'POST SAMLResponse back to Service Provider'
		def spCallbackConn = EntryStoreClient.postRequest(legacyAcsUrl, createFormBody(spPostData),
			null, 'application/x-www-form-urlencoded')

		then: 'Service Provider should authenticate the user, redirecting to success URL'
		spCallbackConn.getResponseCode() in [302, 303, 307]
		spCallbackConn.getHeaderField('Location') == successLoginUrl
		def spCookies = spCallbackConn.getHeaderFields()['Set-Cookie']
		spCookies.any { it.contains('auth_token=') }

		when: 'Query EntryStore using the new session cookie'
		def currentlyLoggedInUserConn = EntryStoreClient.getRequest('/auth/user', null, null,
			[Cookie: EntryStoreClient.toCookieHeader(spCookies)])

		then: 'it names the SAML user'
		currentlyLoggedInUserConn.getResponseCode() == HTTP_OK
		JSON_PARSER.parseText(currentlyLoggedInUserConn.inputStream.text)['user'] == testUsername
	}

	private static Map<String, String> queryParameters(String url) {
		return new URI(url).rawQuery.split('&').collectEntries {
			def pair = it.split('=', 2)
			[(pair[0]): URLDecoder.decode(pair[1], 'UTF-8')]
		}
	}

	/** The XML of a redirect-binding SAML message: Base64, then raw DEFLATE. */
	private static String inflate(String samlRequest) {
		def compressed = new ByteArrayInputStream(Base64.decoder.decode(samlRequest))
		return new InflaterInputStream(compressed, new Inflater(true)).getText('UTF-8')
	}
}
