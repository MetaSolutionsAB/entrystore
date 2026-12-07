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

package org.entrystore.rest.springboot.configuration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Bindable.BindRestriction;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.security.saml2.autoconfigure.Saml2RelyingPartyProperties;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.saml2.provider.service.registration.Saml2MessageBinding;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SsoRegistrationPropertiesTest {

	private static final String ACS_URL = "https://store.example.org/store/auth/saml";
	private static final String METADATA_URL = "https://idp.example.org/metadata";
	private static final String SPRING_METADATA_URL = "https://idp.example.org/metadata-from-the-spring-key";
	private static final String UNSPECIFIED_NAME_ID_FORMAT = "urn:oasis:names:tc:SAML:1.1:nameid-format:unspecified";
	private static final String EMAIL_NAME_ID_FORMAT = "urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress";
	private static final String REGISTRATION = "spring.security.saml2.relyingparty.registration.";

	private final List<String> warnings = new ArrayList<>();

	// --- multi-IdP form ---

	@Test
	void multiIdp_getsTheRegistrationFiveXBuilt() {
		var env = derive(multiIdpConfig("google")
				.withProperty("entrystore.auth.saml.idp.google.redirect-method", "post"));

		var registration = registration(env, "google");
		assertEquals("urn:example:sp", registration.getEntityId());
		assertEquals(METADATA_URL, registration.getAssertingparty().getMetadataUri());
		assertEquals(ACS_URL + "?idp=google", registration.getAcs().getLocation());
		assertEquals(Saml2MessageBinding.POST, registration.getAssertingparty().getSinglesignon().getBinding());
		assertEquals(Boolean.FALSE, registration.getAssertingparty().getSinglesignon().getSignRequest());
		assertEquals(UNSPECIFIED_NAME_ID_FORMAT, registration.getNameIdFormat(), "5.x always asked for this format");
		assertTrue(saml(env).enabled());
	}

	@Test
	void multiIdp_acsUrlWithQuery_appendsTheIdpParameter() {
		var env = derive(multiIdpConfig("google")
				.withProperty("entrystore.auth.saml.assertion-consumer-service.url", ACS_URL + "?tenant=a"));

		assertEquals(ACS_URL + "?tenant=a&idp=google", registration(env, "google").getAcs().getLocation());
	}

	// 5.x sent the request with GET unless redirect-method was post, so an unknown value means redirect.
	@ParameterizedTest(name = "redirect-method={0} -> binding {1}")
	@CsvSource({"get, REDIRECT", "GET, REDIRECT", "post, POST", "Post, POST", "artifact, REDIRECT"})
	void multiIdp_redirectMethod_becomesTheSingleSignOnBinding(String redirectMethod, Saml2MessageBinding binding) {
		var env = derive(multiIdpConfig("google")
				.withProperty("entrystore.auth.saml.idp.google.redirect-method", redirectMethod));

		assertEquals(binding, registration(env, "google").getAssertingparty().getSinglesignon().getBinding());
	}

	@Test
	void multiIdp_withoutRedirectMethod_defaultsToTheRedirectBinding() {
		var env = derive(multiIdpConfig("google"));

		assertEquals(Saml2MessageBinding.REDIRECT,
				registration(env, "google").getAssertingparty().getSinglesignon().getBinding(),
				"5.x defaulted redirect-method to get");
	}

	@Test
	void multiIdp_idWithAHyphen_isDerived() {
		var env = derive(multiIdpConfig("keycloak-closed"));

		assertEquals(ACS_URL + "?idp=keycloak-closed", registration(env, "keycloak-closed").getAcs().getLocation());
	}

	@Test
	void multiIdp_bareIdpsValue_winsOverNumberedEntries() {
		var env = derive(multiIdpConfig("google")
				.withProperty("entrystore.auth.saml.idps", "google")
				.withProperty("entrystore.auth.saml.idps.1", "other"));

		assertEquals(ACS_URL + "?idp=google", registration(env, "google").getAcs().getLocation());
	}

	@Test
	void multiIdp_idpsListWithAGap_derivesTheIdpsBeforeTheGap() {
		var env = derive(multiIdpConfig("google")
				.withProperty("entrystore.auth.saml.idps.3", "okta")
				.withProperty("entrystore.auth.saml.idp.okta.relying-party-id", "urn:example:sp")
				.withProperty("entrystore.auth.saml.idp.okta.metadata.url", METADATA_URL));

		assertEquals(ACS_URL + "?idp=google", registration(env, "google").getAcs().getLocation());
		assertNull(registration(env, "okta"));
	}

	@Test
	void multiIdp_withoutIdpsList_findsTheIdpsByTheirMetadataUrl() {
		var env = derive(new MockEnvironment()
				.withProperty("entrystore.auth.saml.enabled", "true")
				.withProperty("entrystore.auth.saml.idp.google.relying-party-id", "urn:example:sp")
				.withProperty("entrystore.auth.saml.idp.google.metadata.url", METADATA_URL)
				.withProperty("entrystore.auth.saml.idp.keycloak-closed.metadata.url", METADATA_URL)
				.withProperty("entrystore.auth.saml.assertion-consumer-service.url", ACS_URL));

		assertEquals(ACS_URL + "?idp=google", registration(env, "google").getAcs().getLocation());
		assertEquals(ACS_URL + "?idp=keycloak-closed", registration(env, "keycloak-closed").getAcs().getLocation());
	}

	@Test
	void multiIdp_withoutIdpsList_findsAnIdpWhoseMetadataUrlIsAnEnvironmentVariable() {
		var env = withEnvironmentVariables(new MockEnvironment().withProperty("entrystore.auth.saml.enabled", "true"),
				Map.of("ENTRYSTORE_AUTH_SAML_IDP_GOOGLE_METADATA_URL", METADATA_URL));

		derive(env);

		assertEquals(METADATA_URL, registration(env, "google").getAssertingparty().getMetadataUri());
	}

	@Test
	void multiIdp_whileSamlIsDisabled_derivesNothing() {
		var env = derive(multiIdpConfig("google").withProperty("entrystore.auth.saml", "off"));

		assertNull(registration(env, "google"));
		assertFalse(env.getPropertySources().contains(SsoRegistrationProperties.PROPERTY_SOURCE_NAME));
	}

	// --- Spring keys next to EntryStore keys ---

	@Test
	void springKeyForOneValue_replacesOnlyThatValue() {
		var env = derive(multiIdpConfig("google")
				.withProperty(REGISTRATION + "google.name-id-format", EMAIL_NAME_ID_FORMAT));

		var registration = registration(env, "google");
		assertEquals(EMAIL_NAME_ID_FORMAT, registration.getNameIdFormat());
		assertEquals("urn:example:sp", registration.getEntityId());
		assertEquals(METADATA_URL, registration.getAssertingparty().getMetadataUri());
		assertEquals(ACS_URL + "?idp=google", registration.getAcs().getLocation());
		assertEquals(Saml2MessageBinding.REDIRECT, registration.getAssertingparty().getSinglesignon().getBinding());
		assertEquals(Boolean.FALSE, registration.getAssertingparty().getSinglesignon().getSignRequest());
	}

	@Test
	void springKeyInAnotherSpelling_replacesOnlyItsValue() {
		var env = withEnvironmentVariables(multiIdpConfig("google"),
				Map.of("SPRING_SECURITY_SAML2_RELYINGPARTY_REGISTRATION_GOOGLE_ENTITYID", "explicit"));

		derive(env);

		var registration = registration(env, "google");
		assertEquals("explicit", registration.getEntityId());
		assertEquals(ACS_URL + "?idp=google", registration.getAcs().getLocation());
		assertFalse(env.getPropertySources().get(SsoRegistrationProperties.PROPERTY_SOURCE_NAME)
				.containsProperty(REGISTRATION + "google.entity-id"), "the set key is not derived a second time");
	}

	@Test
	void springMetadataUri_servesAnIdpThatHasOtherEntryStoreKeys() {
		var env = derive(new MockEnvironment()
				.withProperty("entrystore.auth.saml", "new")
				.withProperty("entrystore.auth.saml.idps.1", "google")
				.withProperty("entrystore.auth.saml.idp.google.relying-party-id", "urn:example:sp")
				.withProperty(REGISTRATION + "google.assertingparty.metadata-uri", SPRING_METADATA_URL));

		var registration = registration(env, "google");
		assertEquals(SPRING_METADATA_URL, registration.getAssertingparty().getMetadataUri());
		assertEquals("urn:example:sp", registration.getEntityId());
		assertEquals(UNSPECIFIED_NAME_ID_FORMAT, registration.getNameIdFormat());
	}

	@Test
	void idpWithoutAMetadataUrlInEitherNamespace_getsNoRegistrationAndAWarning() {
		var env = derive(new MockEnvironment()
				.withProperty("entrystore.auth.saml", "new")
				.withProperty("entrystore.auth.saml.idps.1", "google")
				.withProperty("entrystore.auth.saml.idp.google.relying-party-id", "urn:example:sp")
				.withProperty("entrystore.auth.saml.assertion-consumer-service.url", ACS_URL));

		assertNull(registration(env, "google"));
		assertWarned("IdP 'google' gets no registration", "entrystore.auth.saml.idp.google.metadata.url",
				REGISTRATION + "google.assertingparty.metadata-uri");
	}

	// An IdP configured with Spring keys keeps exactly those: none of these keys is a protocol key.
	@ParameterizedTest(name = "{0}")
	@CsvSource({
			"entrystore.auth.saml.idp.google.domains, example.org",
			"entrystore.auth.saml.idp.google.user-auto-provisioning, on",
			"entrystore.auth.saml.idp.google.metadata.max-age, 86400",
			"entrystore.auth.saml.assertion-consumer-service.url, https://store.example.org/store/auth/saml"
	})
	void idpWithSpringKeysAndNoProtocolKey_getsNoDerivedKey(String key, String value) {
		var env = derive(new MockEnvironment()
				.withProperty("entrystore.auth.saml.enabled", "true")
				.withProperty("entrystore.auth.saml.idps.1", "google")
				.withProperty(REGISTRATION + "google.assertingparty.metadata-uri", SPRING_METADATA_URL)
				.withProperty(key, value));

		assertFalse(env.getPropertySources().contains(SsoRegistrationProperties.PROPERTY_SOURCE_NAME));
		assertNull(registration(env, "google").getNameIdFormat());
		assertTrue(warnings.isEmpty(), String.valueOf(warnings));
	}

	// --- single-IdP form ---

	@Test
	void singleIdp_getsARegistrationNamedDefault() {
		var env = derive(singleIdpConfig());

		var registration = registration(env, "default");
		assertEquals("urn:example:sp", registration.getEntityId());
		assertEquals(METADATA_URL, registration.getAssertingparty().getMetadataUri());
		assertEquals(ACS_URL, registration.getAcs().getLocation(), "5.x used the single-IdP ACS URL verbatim");
		assertEquals(Saml2MessageBinding.REDIRECT, registration.getAssertingparty().getSinglesignon().getBinding(),
				"5.x defaulted redirect-method to get");
		assertEquals(UNSPECIFIED_NAME_ID_FORMAT, registration.getNameIdFormat());
		var saml = saml(env);
		assertEquals("default", saml.defaultIdp());
		assertEquals(List.of("*"), saml.idp().get("default").domains(), "every login routes to the one IdP");
	}

	@Test
	void singleIdp_defaultIdp_namesTheRegistration() {
		var env = derive(singleIdpConfig().withProperty("entrystore.auth.saml.default-idp", "google"));

		assertEquals(ACS_URL, registration(env, "google").getAcs().getLocation());
		assertNull(registration(env, "default"));
	}

	@ParameterizedTest(name = "user-auto-provisioning={0} -> {1}")
	@CsvSource({"on, true", "ON, true", "true, false", "yes, false"})
	void singleIdp_userAutoProvisioning_isEnabledOnlyByOn(String value, boolean enabled) {
		var env = derive(singleIdpConfig().withProperty("entrystore.auth.saml.user-auto-provisioning", value));

		assertEquals(enabled, saml(env).idp().get("default").userAutoProvisioning());
	}

	@Test
	void singleIdp_metadataMaxAge_movesToTheIdp() {
		var env = derive(singleIdpConfig().withProperty("entrystore.auth.saml.idp-metadata.max-age", "86400"));

		assertEquals(86400L, saml(env).idp().get("default").metadata().maxAge());
	}

	@Test
	void singleIdp_multiIdpKeys_areIgnoredAsInFiveX() {
		var env = derive(singleIdpConfig()
				.withProperty("entrystore.auth.saml.idps.1", "google")
				.withProperty("entrystore.auth.saml.idp.google.metadata.url", METADATA_URL));

		assertNull(registration(env, "google"));
	}

	@Test
	void singleIdp_selectorWithoutAnyProtocolKey_derivesNothing() {
		var env = derive(new MockEnvironment().withProperty("entrystore.auth.saml", "on"));

		assertFalse(env.getPropertySources().contains(SsoRegistrationProperties.PROPERTY_SOURCE_NAME));
		assertTrue(warnings.isEmpty(), String.valueOf(warnings));
	}

	@Test
	void bothSamlFormsWithoutSelector_deriveTheSingleIdpForm() {
		var env = derive(new MockEnvironment()
				.withProperty("entrystore.auth.saml.enabled", "true")
				.withProperty("entrystore.auth.saml.relying-party-id", "urn:example:sp")
				.withProperty("entrystore.auth.saml.idp-metadata.url", METADATA_URL)
				.withProperty("entrystore.auth.saml.idps.1", "google")
				.withProperty("entrystore.auth.saml.idp.google.metadata.url", METADATA_URL));

		assertEquals(METADATA_URL, registration(env, "default").getAssertingparty().getMetadataUri());
		assertNull(registration(env, "google"));
	}

	// --- no deprecation warning, wiring ---

	@Test
	void fiveXMultiIdpConfiguration_startsWithoutAWarning() {
		var env = multiIdpConfig("google")
				.withProperty("entrystore.auth.saml.idp.google.redirect-method", "post")
				.withProperty("entrystore.auth.saml.idp.google.domains.1", "example.org")
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist.1", "app.example.org");

		runRegisteredPostProcessors(env);

		assertEquals(METADATA_URL, registration(env, "google").getAssertingparty().getMetadataUri());
		assertTrue(warnings.isEmpty(), String.valueOf(warnings));
	}

	@Test
	void fiveXSingleIdpConfiguration_startsWithoutAWarning() {
		var env = singleIdpConfig()
				.withProperty("entrystore.auth.saml.redirect-method", "post")
				.withProperty("entrystore.auth.saml.user-auto-provisioning", "on")
				.withProperty("entrystore.auth.saml.idp-metadata.max-age", "86400");

		runRegisteredPostProcessors(env);

		assertEquals(METADATA_URL, registration(env, "default").getAssertingparty().getMetadataUri());
		assertTrue(warnings.isEmpty(), String.valueOf(warnings));
	}

	@Test
	void runsAfterTheLegacyTranslator() {
		var translator = new LegacyPropertyTranslator(_ -> new RecordingLog(warnings));
		var registrations = new SsoRegistrationProperties(_ -> new RecordingLog(warnings));

		assertEquals(Ordered.LOWEST_PRECEDENCE - 2, registrations.getOrder());
		assertTrue(translator.getOrder() < registrations.getOrder());
	}

	/** Runs the legacy translator and then the derivation, as at startup. */
	private MockEnvironment derive(MockEnvironment env) {
		new LegacyPropertyTranslator(_ -> new RecordingLog(warnings)).postProcessEnvironment(env, null);
		new SsoRegistrationProperties(_ -> new RecordingLog(warnings)).postProcessEnvironment(env, null);
		return env;
	}

	/** Runs every post-processor that EntryStore registers in spring.factories, in Boot's order. */
	private void runRegisteredPostProcessors(MockEnvironment env) {
		var processors = RegisteredEnvironmentPostProcessors.load(_ -> new RecordingLog(warnings, new ArrayList<>()))
				.stream()
				.filter(processor -> processor.getClass().getPackageName().startsWith("org.entrystore"))
				.toList();
		assertEquals(4, processors.size(), String.valueOf(processors));
		processors.forEach(processor -> processor.postProcessEnvironment(env, null));
	}

	/** Asserts that one WARN contains every fragment. */
	private void assertWarned(String... fragments) {
		assertTrue(warnings.stream().anyMatch(warning -> Arrays.stream(fragments).allMatch(warning::contains)),
				String.valueOf(warnings));
	}

	private static MockEnvironment withEnvironmentVariables(MockEnvironment env, Map<String, Object> variables) {
		env.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
				StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables));
		return env;
	}

	/** The dev.entryscape.com shape: a complete 5.x multi-IdP configuration for one IdP. */
	private static MockEnvironment multiIdpConfig(String id) {
		return new MockEnvironment()
				.withProperty("entrystore.auth.saml", "new")
				.withProperty("entrystore.auth.saml.idps.1", id)
				.withProperty("entrystore.auth.saml.idp." + id + ".relying-party-id", "urn:example:sp")
				.withProperty("entrystore.auth.saml.idp." + id + ".metadata.url", METADATA_URL)
				.withProperty("entrystore.auth.saml.assertion-consumer-service.url", ACS_URL);
	}

	private static MockEnvironment singleIdpConfig() {
		return new MockEnvironment()
				.withProperty("entrystore.auth.saml", "on")
				.withProperty("entrystore.auth.saml.relying-party-id", "urn:example:sp")
				.withProperty("entrystore.auth.saml.idp-metadata.url", METADATA_URL)
				.withProperty("entrystore.auth.saml.assertion-consumer-service.url", ACS_URL);
	}

	// Bound as @ConfigurationProperties binds them: a scalar legacy enable key at the prefix is not a direct value.
	private static SamlCustomConfiguration saml(ConfigurableEnvironment env) {
		return Binder.get(env).bindOrCreate("entrystore.auth.saml",
				Bindable.of(SamlCustomConfiguration.class).withBindRestrictions(BindRestriction.NO_DIRECT_PROPERTY));
	}

	private static Saml2RelyingPartyProperties.Registration registration(ConfigurableEnvironment env, String id) {
		return Binder.get(env).bindOrCreate("spring.security.saml2.relyingparty", Saml2RelyingPartyProperties.class)
				.getRegistration().get(id);
	}
}
