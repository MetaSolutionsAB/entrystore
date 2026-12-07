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

import static java.net.HttpURLConnection.HTTP_OK

/**
 * An IdP configured with entrystore.auth.saml.* keys and one spring.security.saml2 registration key: the Spring
 * key replaces the value it names, and every other value still comes from the EntryStore keys. The configuration
 * is that of ZzzSamlLegacyConfigIT plus the NameID format, so the two AuthnRequests differ in that format only.
 */
// Zzz prefix sorts this class after all shared-app ITs under Failsafe's alphabetical runOrder.
class ZzzSamlOverrideIT extends KeycloakBaseSpec {

	static def acsUrl = EntryStoreClient.baseUrl + '/auth/saml'
	static def emailNameIdFormat = 'urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress'

	def setupSpec() {
		stopPreexistingAppIfRunning()
		startKeycloakIfNeeded()

		log.info('Starting EntryStoreApp with EntryStore SAML keys and one Spring registration key')
		// No 'saml' profile. entrystore-it.properties adds default-idp and idp.keycloak.user-auto-provisioning.
		startOwnedApp([
			'--entrystore.auth.saml=new',
			'--entrystore.auth.saml.idps.1=keycloak',
			'--entrystore.auth.saml.idp.keycloak.relying-party-id=EntrystoreDev1',
			'--entrystore.auth.saml.idp.keycloak.metadata.url=' + getKeycloakSamlRealmUrl() + '/descriptor',
			'--entrystore.auth.saml.idp.keycloak.redirect-method=post',
			'--entrystore.auth.saml.assertion-consumer-service.url=' + acsUrl,
			'--spring.security.saml2.relyingparty.registration.keycloak.name-id-format=' + emailNameIdFormat
		])
	}

	def 'GET /auth/saml should send the request of the EntryStore keys with the NameID format of the Spring key'() {
		when:
		def connection = EntryStoreClient.getRequest('/auth/saml' + convertMapToQueryParams([idp: 'keycloak']),
			null, null)
		// The client disables redirect-following; re-enabling it here still works because
		// HttpURLConnection applies redirects lazily, on the first response read below.
		connection.setInstanceFollowRedirects(true)

		then: 'following the SP redirect chain ends on the self-submitting SAMLRequest form page'
		connection.getResponseCode() == HTTP_OK
		def response = connection.inputStream.text
		response.contains('action="' + getKeycloakSamlRealmUrl() + '"')
		def authnRequest = new String(Base64.decoder.decode(hiddenInputValue(response, 'SAMLRequest')), 'UTF-8')

		and: 'the Spring key sets the NameID format'
		authnRequest.contains('NameIDPolicy Format="' + emailNameIdFormat + '"')

		and: 'the EntryStore keys set everything else'
		authnRequest.contains('AssertionConsumerServiceURL="' + acsUrl + '?idp=keycloak"')
		authnRequest =~ /Issuer[^>]*>EntrystoreDev1</
		authnRequest.contains('ProtocolBinding="urn:oasis:names:tc:SAML:2.0:bindings:HTTP-POST"')
		authnRequest.contains('Destination="' + getKeycloakSamlRealmUrl() + '"')
		!authnRequest.contains('Signature')
	}
}
