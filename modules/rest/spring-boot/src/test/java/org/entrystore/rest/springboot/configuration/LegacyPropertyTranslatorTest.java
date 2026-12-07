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
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyPropertyTranslatorTest {

	private final List<String> warnings = new ArrayList<>();

	// --- enable keys ---

	@ParameterizedTest(name = "{0}={1} -> {0}.enabled={2}")
	@CsvSource({
			"entrystore.auth.cas, on, true",
			"entrystore.auth.cas, true, false",
			"entrystore.auth.http-basic, on, true",
			"entrystore.auth.http-basic, TRUE, true",
			"entrystore.auth.http-basic, yes, false"
	})
	void legacyEnableKey_isTranslatedWithTheValueFiveXDerived(String legacyKey, String value, String enabled) {
		var env = translate(new MockEnvironment().withProperty(legacyKey, value));

		assertEquals(enabled, env.getProperty(legacyKey + ".enabled"));
		assertWarned("'" + legacyKey + "'", "'" + legacyKey + ".enabled=" + enabled + "'");
	}

	// The 5.x SAML keys are the 6.x configuration, so their enable key is not deprecated.
	@ParameterizedTest(name = "entrystore.auth.saml={0} -> enabled={1}")
	@CsvSource({"on, true", "NEW, true", "true, false", "off, false"})
	void samlEnableKey_isTranslatedWithoutAWarning(String value, String enabled) {
		var env = translate(new MockEnvironment().withProperty("entrystore.auth.saml", value));

		assertEquals(enabled, env.getProperty("entrystore.auth.saml.enabled"));
		assertTrue(warnings.isEmpty(), String.valueOf(warnings));
	}

	@Test
	void samlEnableKey_nextToAnExplicitEnabledKey_isIgnoredWithoutAWarning() {
		var env = translate(new MockEnvironment()
				.withProperty("entrystore.auth.saml", "new")
				.withProperty("entrystore.auth.saml.enabled", "false"));

		assertEquals("false", env.getProperty("entrystore.auth.saml.enabled"));
		assertTrue(warnings.isEmpty(), String.valueOf(warnings));
	}

	@Test
	void explicitEnabledKey_winsInAnySpelling() {
		var env = withEnvironmentVariables(new MockEnvironment().withProperty("entrystore.auth.cas", "on"),
				Map.of("ENTRYSTORE_AUTH_CAS_ENABLED", "false"));

		translate(env);

		assertEquals("false", env.getProperty("entrystore.auth.cas.enabled"));
		assertWarned("ignored because 'entrystore.auth.cas.enabled' is set");
	}

	// --- CAS ---

	@Test
	void casLoginUrl_isTranslated() {
		var env = translate(new MockEnvironment()
				.withProperty("entrystore.auth.cas.server.url", "https://cas.example.org/cas")
				.withProperty("entrystore.auth.cas.server.url.login", "https://cas.example.org/custom-login"));

		assertEquals("https://cas.example.org/custom-login", cas(env).server().resolvedLoginUrl());
	}

	@Test
	void casLoginUrl_explicitSixXKeyWins() {
		var env = translate(new MockEnvironment()
				.withProperty("entrystore.auth.cas.server.url", "https://cas.example.org/cas")
				.withProperty("entrystore.auth.cas.server.url.login", "https://cas.example.org/legacy-login")
				.withProperty("entrystore.auth.cas.server.url-login", "https://cas.example.org/login-6x"));

		assertEquals("https://cas.example.org/login-6x", cas(env).server().resolvedLoginUrl());
	}

	// --- 5.x numbered lists ---

	@Test
	void numberedWhitelist_bindsTheEntriesFiveXRead() {
		var env = translate(new MockEnvironment()
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist.1", "app.example.org")
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist.2", "portal.example.org"));

		assertEquals(List.of("app.example.org", "portal.example.org"), saml(env).redirectDomainWhitelist());
		assertTrue(warnings.isEmpty(), String.valueOf(warnings));
	}

	@Test
	void numberedWhitelistWithAGap_bindsTheEntriesBeforeTheGap() {
		var env = translate(new MockEnvironment()
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist.1", "app.example.org")
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist.3", "portal.example.org"));

		assertEquals(List.of("app.example.org"), saml(env).redirectDomainWhitelist());
	}

	@Test
	void whitelistNumberedFromZero_isLeftToSpring() {
		var env = translate(new MockEnvironment()
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist.0", "app.example.org")
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist.1", "portal.example.org"));

		assertEquals(List.of("app.example.org", "portal.example.org"), saml(env).redirectDomainWhitelist());
		assertTrue(warnings.isEmpty(), String.valueOf(warnings));
	}

	@Test
	void bracketedWhitelist_isLeftToSpring() {
		var env = translate(new MockEnvironment()
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist[0]", "app.example.org")
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist.1", "portal.example.org"));

		// Spring binds .1 as the second entry of the list that [0] starts.
		assertEquals(List.of("app.example.org", "portal.example.org"), saml(env).redirectDomainWhitelist());
		assertTrue(warnings.isEmpty(), String.valueOf(warnings));
	}

	@Test
	void bareWhitelistWithNumberedEntries_keepsTheBareValue() {
		var env = translate(new MockEnvironment()
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist", "app.example.org")
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist.1", "portal.example.org"));

		assertEquals(List.of("app.example.org"), saml(env).redirectDomainWhitelist());
		assertWarned("'entrystore.auth.saml.redirect-domain-whitelist.1'",
				"ignored because 'entrystore.auth.saml.redirect-domain-whitelist' is set");
	}

	@Test
	void emptyBareWhitelistWithNumberedEntries_keepsTheWhitelistEmpty() {
		var env = translate(new MockEnvironment()
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist", "")
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist.1", "portal.example.org"));

		assertEquals(List.of(), saml(env).redirectDomainWhitelist());
		assertWarned("ignored because 'entrystore.auth.saml.redirect-domain-whitelist' is set");
	}

	@Test
	void numberedIdpDomains_bindTheEntriesFiveXRead() {
		var env = translate(new MockEnvironment()
				.withProperty("entrystore.auth.saml.idp.google.domains.1", "Example.org")
				.withProperty("entrystore.auth.saml.idp.google.domains.2", "example.com"));

		assertEquals(List.of("example.org", "example.com"), saml(env).idp().get("google").domains());
		assertTrue(warnings.isEmpty(), String.valueOf(warnings));
	}

	// --- no legacy keys, wiring ---

	@Test
	void noLegacyKeys_addNoPropertySourceAndLogNothing() {
		var env = translate(new MockEnvironment()
				.withProperty("entrystore.auth.saml.enabled", "true")
				.withProperty("entrystore.auth.saml.default-idp", "keycloak")
				.withProperty("entrystore.auth.saml.idp.keycloak.user-auto-provisioning", "on")
				.withProperty("entrystore.auth.saml.redirect-domain-whitelist", "localhost"));

		assertFalse(env.getPropertySources().contains(LegacyPropertyTranslator.PROPERTY_SOURCE_NAME));
		assertTrue(warnings.isEmpty(), String.valueOf(warnings));
	}

	@Test
	void runsAfterConfigData() {
		assertEquals(Ordered.LOWEST_PRECEDENCE - 3, new LegacyPropertyTranslator(_ -> new RecordingLog(warnings)).getOrder());
	}

	@Test
	void springFactoriesWiresThisTranslator() {
		assertTrue(RegisteredEnvironmentPostProcessors.load().stream().anyMatch(LegacyPropertyTranslator.class::isInstance));
	}

	private MockEnvironment translate(MockEnvironment env) {
		new LegacyPropertyTranslator(_ -> new RecordingLog(warnings)).postProcessEnvironment(env, null);
		return env;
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

	// Bound as @ConfigurationProperties binds them: a scalar legacy enable key at the prefix is not a direct value.
	private static SamlCustomConfiguration saml(ConfigurableEnvironment env) {
		return Binder.get(env).bindOrCreate("entrystore.auth.saml",
				Bindable.of(SamlCustomConfiguration.class).withBindRestrictions(BindRestriction.NO_DIRECT_PROPERTY));
	}

	private static CasCustomConfiguration cas(ConfigurableEnvironment env) {
		return Binder.get(env).bindOrCreate("entrystore.auth.cas",
				Bindable.of(CasCustomConfiguration.class).withBindRestrictions(BindRestriction.NO_DIRECT_PROPERTY));
	}
}
