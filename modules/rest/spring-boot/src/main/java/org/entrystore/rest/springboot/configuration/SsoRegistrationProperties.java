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

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.logging.Log;
import org.entrystore.repository.config.Settings;
import org.entrystore.rest.springboot.security.SamlAcsRequestMatcher;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName.Form;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.IterableConfigurationPropertySource;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

/**
 * Derives the Spring Security registration of each SAML IdP from its {@code entrystore.auth.saml.*} keys, so that
 * an operator configures an IdP in EntryStore's namespace. The derived keys go into one property source of the
 * lowest precedence: a {@code spring.security.saml2.relyingparty.registration.<id>.*} key that is set explicitly,
 * in any spelling, replaces the one value it names and nothing else.
 *
 * <p>An IdP gets derived keys only if it has a protocol key of its own (metadata URL, relying-party id or redirect
 * method), so an IdP configured with Spring keys alone is left as it is. The values 5.x used without a key are
 * derived with them: the redirect binding, the unspecified NameID format and an unsigned request.
 *
 * <p>Nothing is derived while SAML is disabled: Spring Boot would build registrations from the derived keys alone
 * and fetch the IdP metadata at startup.
 */
public final class SsoRegistrationProperties implements EnvironmentPostProcessor, Ordered {

	static final String PROPERTY_SOURCE_NAME = "entrystore-sso-registrations";

	// Per-IdP key suffix (entrystore.auth.saml.idp.<id>.<suffix>) -> the single-IdP key for the same setting.
	private static final Map<String, String> SINGLE_IDP_KEYS = Map.of(
			"metadata.url", Settings.AUTH_SAML_LEGACY_IDP_METADATA_URL,
			"relying-party-id", Settings.AUTH_SAML_LEGACY_RELYING_PARTY_ID,
			"redirect-method", Settings.AUTH_SAML_LEGACY_REDIRECT_METHOD,
			"metadata.max-age", Settings.AUTH_SAML_LEGACY_IDP_METADATA_MAXAGE,
			"user-auto-provisioning", Settings.AUTH_SAML_LEGACY_USER_AUTO_PROVISIONING);
	// The per-IdP keys that make an IdP one configured in EntryStore's namespace.
	private static final List<String> PROTOCOL_KEYS = List.of("metadata.url", "relying-party-id", "redirect-method");
	// Per-IdP key suffix -> the key under spring.security.saml2.relyingparty.registration.<id>, value unchanged.
	private static final Map<String, String> REGISTRATION_KEYS = Map.of(
			"metadata.url", "assertingparty.metadata-uri",
			"relying-party-id", "entity-id");

	private static final String IDP_KEY_TEMPLATE = "entrystore.auth.saml.idp.%s.%s";
	private static final ConfigurationPropertyName IDP_PREFIX =
			ConfigurationPropertyName.of("entrystore.auth.saml.idp");
	private static final String REGISTRATION = "spring.security.saml2.relyingparty.registration.%s";
	private static final String METADATA_URI = "assertingparty.metadata-uri";

	private final Log log;

	public SsoRegistrationProperties(DeferredLogFactory logFactory) {
		this.log = logFactory.getLog(SsoRegistrationProperties.class);
	}

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		var derived = new LinkedHashMap<String, Object>();
		new Derivation(environment, log, derived).saml();
		if (!derived.isEmpty()) {
			environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, derived));
		}
	}

	// After LegacyPropertyTranslator, whose entrystore.auth.saml.enabled this reads.
	@Override
	public int getOrder() {
		return Ordered.LOWEST_PRECEDENCE - 2;
	}

	private record Derivation(ConfigurableEnvironment environment, Log log, Map<String, Object> derived) {

		private void saml() {
			if (!Binder.get(environment).bind(Settings.AUTH_SAML_ENABLED, Boolean.class).orElse(false)) {
				return;
			}
			// 5.x chose the form by this value; without it, by the presence of the single-IdP keys.
			String selector = StringUtils.lowerCase(value("entrystore.auth.saml"), Locale.ROOT);
			boolean singleIdpKeys = value(SINGLE_IDP_KEYS.get("relying-party-id")) != null
					|| value(SINGLE_IDP_KEYS.get("metadata.url")) != null;
			if ("on".equals(selector) || (!"new".equals(selector) && singleIdpKeys)) {
				singleIdp();
			} else {
				multiIdp();
			}
		}

		private void singleIdp() {
			String id = Objects.requireNonNullElse(value(Settings.AUTH_SAML_DEFAULT_IDP), "default");
			if (!registration(id, SINGLE_IDP_KEYS::get, UnaryOperator.identity())) {
				return;
			}
			derive(SINGLE_IDP_KEYS.get("metadata.max-age"), IDP_KEY_TEMPLATE.formatted(id, "metadata.max-age"),
					UnaryOperator.identity());
			String provisioningKey = IDP_KEY_TEMPLATE.formatted(id, "user-auto-provisioning");
			derive(SINGLE_IDP_KEYS.get("user-auto-provisioning"), provisioningKey,
					value -> Boolean.toString("on".equalsIgnoreCase(value)));
			// Always set: it also makes the IdP known to the domain routing, which then sends every login to it.
			imply(provisioningKey, "false");
			imply(Settings.AUTH_SAML_DEFAULT_IDP, id);
		}

		private void multiIdp() {
			String bareIdps = value(Settings.AUTH_SAML_IDPS);
			Collection<String> ids = bareIdps != null ? List.of(bareIdps) : numberedValues(Settings.AUTH_SAML_IDPS);
			if (ids.isEmpty()) {
				ids = idsWithMetadataUrl();
			}
			for (String id : ids) {
				registration(id, suffix -> IDP_KEY_TEMPLATE.formatted(id, suffix), acsUrl -> acsUrl
						+ (acsUrl.contains("?") ? "&" : "?") + SamlAcsRequestMatcher.LEGACY_IDP_PARAMETER + "=" + id);
			}
		}

		/**
		 * Derives the relying-party registration of one IdP, reading each per-IdP setting from the key that
		 * {@code key} maps its suffix to; returns whether it did. An IdP without a metadata URL in either namespace
		 * is skipped with a WARN, so that the other IdPs still start.
		 */
		private boolean registration(String id, UnaryOperator<String> key, UnaryOperator<String> acsLocation) {
			if (PROTOCOL_KEYS.stream().map(key).map(this::value).allMatch(Objects::isNull)) {
				return false;
			}
			String registration = REGISTRATION.formatted(id);
			String metadataUrlKey = key.apply("metadata.url");
			if (value(metadataUrlKey) == null && !isSet(registration + "." + METADATA_URI)) {
				log.warn("SAML IdP '" + id + "' gets no registration: neither " + metadataUrlKey + " nor "
						+ registration + "." + METADATA_URI + " is set.");
				return false;
			}
			REGISTRATION_KEYS.forEach((suffix, registrationKey) -> derive(key.apply(suffix),
					registration + "." + registrationKey, UnaryOperator.identity()));
			derive(Settings.AUTH_SAML_LEGACY_ASSERTION_CONSUMER_SERVICE_URL, registration + ".acs.location",
					acsLocation);
			String bindingKey = registration + ".assertingparty.singlesignon.binding";
			// 5.x sent the authentication request with GET unless redirect-method was post.
			derive(key.apply("redirect-method"), bindingKey,
					value -> "post".equalsIgnoreCase(value) ? "post" : "redirect");
			imply(bindingKey, "redirect");
			// 5.x always asked for this format; without one, an IdP may return a NameID that names another user.
			imply(registration + ".name-id-format", "urn:oasis:names:tc:SAML:1.1:nameid-format:unspecified");
			// EntryStore applies no signing credentials, and some IdPs' metadata asks for signed requests.
			imply(registration + ".assertingparty.singlesignon.sign-request", "false");
			return true;
		}

		/** The ids that have {@code entrystore.auth.saml.idp.<id>.metadata.url} in any source and spelling. */
		private Set<String> idsWithMetadataUrl() {
			int idIndex = IDP_PREFIX.getNumberOfElements();
			Set<String> ids = new TreeSet<>();
			for (var source : ConfigurationPropertySources.get(environment)) {
				if (source instanceof IterableConfigurationPropertySource names) {
					for (ConfigurationPropertyName name : names) {
						if (IDP_PREFIX.isAncestorOf(name) && name.getNumberOfElements() == idIndex + 3
								&& "metadata".equals(name.getElement(idIndex + 1, Form.UNIFORM))
								&& "url".equals(name.getElement(idIndex + 2, Form.UNIFORM))) {
							ids.add(name.getElement(idIndex, Form.ORIGINAL));
						}
					}
				}
			}
			return ids;
		}

		private List<String> numberedValues(String key) {
			return IntStream.iterate(1, i -> i + 1)
					.mapToObj(i -> environment.getProperty(key + "." + i))
					.takeWhile(Objects::nonNull)
					.toList();
		}

		/** Derives {@code derivedKey} from a set {@code sourceKey}, unless derivedKey is set explicitly. */
		private void derive(String sourceKey, String derivedKey, UnaryOperator<String> transformation) {
			String sourceValue = value(sourceKey);
			if (sourceValue != null) {
				imply(derivedKey, transformation.apply(sourceValue));
			}
		}

		/** Sets a key unless it is set explicitly or was derived already; values are never logged. */
		private void imply(String key, String value) {
			if (isSet(key)) {
				if (log.isDebugEnabled()) {
					log.debug("'" + key + "' is set and is not derived from the entrystore.auth.* keys.");
				}
				return;
			}
			derived.putIfAbsent(key, value);
		}

		private String value(String key) {
			return StringUtils.stripToNull(environment.getProperty(key));
		}

		private boolean isSet(String key) {
			var name = ConfigurationPropertyName.adapt(key, '.');
			return StreamSupport.stream(ConfigurationPropertySources.get(environment).spliterator(), false)
					.anyMatch(source -> source.getConfigurationProperty(name) != null);
		}
	}
}
