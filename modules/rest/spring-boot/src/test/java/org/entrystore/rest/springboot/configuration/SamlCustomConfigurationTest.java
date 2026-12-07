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
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SamlCustomConfigurationTest {

	@Test
	void metadataMaxAge_defaultsToSevenDays_whenNotConfigured() {
		var config = bind(Map.of(
				"entrystore.auth.saml.enabled", "true",
				"entrystore.auth.saml.idp.acme.user-auto-provisioning", "true"));

		assertEquals(604800L, config.idp().get("acme").metadata().maxAge());
	}

	@Test
	void metadataMaxAge_bindsConfiguredValue() {
		var config = bind(Map.of(
				"entrystore.auth.saml.enabled", "true",
				"entrystore.auth.saml.idp.acme.metadata.max-age", "120"));

		assertEquals(120L, config.idp().get("acme").metadata().maxAge());
	}

	@Test
	void metadataMaxAge_belowMinimum_isRejected() {
		// zero, negative, and a positive-but-too-small value all violate the 60s floor.
		assertRejected("idp.acme.metadata.max-age", "0", "at least");
		assertRejected("idp.acme.metadata.max-age", "-1", "at least");
		assertRejected("idp.acme.metadata.max-age", "30", "at least");
	}

	// Routing is configured by domains, user-auto-provisioning and metadata.max-age only.
	@Test
	void idpWithProtocolKeysOnly_getsNoRoutingEntry() {
		var config = bind(Map.of(
				"entrystore.auth.saml.enabled", "true",
				"entrystore.auth.saml.idp.acme.metadata.url", "https://idp.example.org/metadata",
				"entrystore.auth.saml.idp.acme.relying-party-id", "urn:example:sp",
				"entrystore.auth.saml.idp.acme.redirect-method", "post"));

		assertTrue(config.idp().isEmpty(), String.valueOf(config.idp()));
	}

	// Config-side case variance: domains must be lowercased at binding, because the routing lookup
	// (SamlAuthService.findIdpIdForDomain) compares against a case-folded request domain — an
	// uppercase entry would otherwise silently misroute to the wildcard IdP (mirrors
	// OidcCustomConfiguration.Provider).
	@Test
	void idpDomains_areLowercasedAtBinding() {
		var config = bind(Map.of(
				"entrystore.auth.saml.enabled", "true",
				"entrystore.auth.saml.idp.acme.domains", "EXAMPLE.com,*"));

		assertEquals(List.of("example.com", "*"), config.idp().get("acme").domains());
	}

	@Test
	void requestLifetime_defaultsToFifteenMinutes_whenNotConfigured() {
		var config = bind(Map.of("entrystore.auth.saml.enabled", "true"));

		assertEquals(Duration.ofMinutes(15), config.requestLifetime());
	}

	@Test
	void requestLifetime_bindsConfiguredValue() {
		var config = bind(Map.of(
				"entrystore.auth.saml.enabled", "true",
				"entrystore.auth.saml.request-lifetime", "30m"));

		assertEquals(Duration.ofMinutes(30), config.requestLifetime());
	}

	@Test
	void requestLifetime_outsideOneMinuteToOneHour_isRejected() {
		// Below 1m recreates the failure for users who take their time at the IdP; above 1h lets a slower
		// flood fill the anonymously writable request caches.
		assertRejected("request-lifetime", "59s", "must be between 1m and 60m");
		assertRejected("request-lifetime", "61m", "must be between 1m and 60m");
	}

	@Test
	void requestLifetime_atOneMinuteAndOneHour_isAccepted() {
		assertEquals(Duration.ofMinutes(1), bind(Map.of(
				"entrystore.auth.saml.enabled", "true",
				"entrystore.auth.saml.request-lifetime", "1m")).requestLifetime());
		assertEquals(Duration.ofMinutes(60), bind(Map.of(
				"entrystore.auth.saml.enabled", "true",
				"entrystore.auth.saml.request-lifetime", "60m")).requestLifetime());
	}

	private static void assertRejected(String key, String value, String expectedMessage) {
		var ex = assertThrows(BindException.class, () -> bind(Map.of(
				"entrystore.auth.saml.enabled", "true",
				"entrystore.auth.saml." + key, value)));

		assertTrue(rootCauseMessage(ex).contains(expectedMessage),
				key + "=" + value + " should be rejected with '" + expectedMessage + "', got: " + rootCauseMessage(ex));
	}

	private static SamlCustomConfiguration bind(Map<String, String> properties) {
		var source = new MapConfigurationPropertySource(properties);
		return new Binder(source).bind("entrystore.auth.saml", SamlCustomConfiguration.class).get();
	}

	private static String rootCauseMessage(Throwable throwable) {
		var cause = throwable;
		while (cause.getCause() != null) {
			cause = cause.getCause();
		}
		return String.valueOf(cause.getMessage());
	}
}
