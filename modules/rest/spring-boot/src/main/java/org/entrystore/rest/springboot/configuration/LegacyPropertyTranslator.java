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
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

/**
 * Translates EntryStore 5.x SAML, CAS and HTTP Basic settings that 6.x no longer reads into their 6.x keys, so a
 * 5.x configuration keeps working unchanged. Values are translated as 5.x read them. The translations go into one
 * property source of the lowest precedence, so a 6.x key that is set explicitly, in any spelling, always wins.
 *
 * <p>A CAS or HTTP Basic translation is logged at WARN with the 6.x key to set instead. The SAML enable key and
 * the SAML lists in the 5.x numbering are translated without one: the 5.x SAML keys are the 6.x configuration,
 * and {@link SsoRegistrationProperties} derives the Spring Security registrations from them.
 *
 * <p>Adding a future rename that keeps its value: append it to {@link #RENAMED_KEYS}.
 */
public final class LegacyPropertyTranslator implements EnvironmentPostProcessor, Ordered {

	static final String PROPERTY_SOURCE_NAME = "entrystore-legacy-translations";

	// Legacy key -> 6.x key, the value carried over unchanged.
	private static final Map<String, String> RENAMED_KEYS = Map.of(
			Settings.AUTH_CAS_SERVER_LOGIN_URL, "entrystore.auth.cas.server.url-login");
	// Legacy enable key -> the (lowercase) values with which 5.x enabled the feature; its 6.x key adds ".enabled".
	private static final Map<String, Set<String>> ENABLE_KEYS = Map.of(
			"entrystore.auth.saml", Set.of("on", "new"),
			"entrystore.auth.cas", Set.of("on"),
			"entrystore.auth.http-basic", Set.of("on", "true"));
	// The legacy enable keys that are not deprecated, and so translated without a WARN.
	private static final Set<String> CURRENT_ENABLE_KEYS = Set.of("entrystore.auth.saml");

	private static final String IDP_KEY_TEMPLATE = "entrystore.auth.saml.idp.%s.%s";
	private static final Pattern IDP_KEY = Pattern.compile("entrystore\\.auth\\.saml\\.idp\\.([^.\\[\\]]+)\\.(.+)");

	private final Log log;

	public LegacyPropertyTranslator(DeferredLogFactory logFactory) {
		this.log = logFactory.getLog(LegacyPropertyTranslator.class);
	}

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		var translated = new LinkedHashMap<String, Object>();
		var translation = new Translation(environment, log, translated);
		ENABLE_KEYS.forEach((key, enablingValues) -> translation.transform(key, key + ".enabled",
				value -> Boolean.toString(enablingValues.contains(value.toLowerCase(Locale.ROOT))),
				!CURRENT_ENABLE_KEYS.contains(key)));
		RENAMED_KEYS.forEach(translation::rename);
		translation.list(Settings.AUTH_SAML_REDIRECT_DOMAIN_WHITELIST);
		translation.idpIds(suffix -> suffix.startsWith("domains."))
				.forEach(id -> translation.list(IDP_KEY_TEMPLATE.formatted(id, "domains")));
		if (!translated.isEmpty()) {
			environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, translated));
		}
	}

	// Must run after ConfigDataEnvironmentPostProcessor so entrystore.properties (imported via
	// spring.config.import) is part of the Environment, and before SsoRegistrationProperties.
	@Override
	public int getOrder() {
		return Ordered.LOWEST_PRECEDENCE - 3;
	}

	private record Translation(ConfigurableEnvironment environment, Log log, Map<String, Object> translated) {

		/**
		 * Translates a list in the 5.x numbering ({@code key.1}, {@code key.2}, … up to the first gap), which 6.x
		 * binds as an empty list, into {@code key[0]}, {@code key[1]}, …. A bare value or an entry at index 0 is
		 * left to Spring, which binds it. A bare value, even an empty one, overrides numbered entries, as in 5.x,
		 * and a WARN says so. The translation itself is not logged: both lists are SAML settings.
		 */
		private void list(String key) {
			if (isSet(key)) {
				if (environment.containsProperty(key + ".1")) {
					log.warn("EntryStore property '" + key + ".1', '" + key + ".2', ... is ignored because '" + key
							+ "' is set.");
				}
				return;
			}
			if (isSet(key + "[0]")) {
				return;
			}
			List<String> values = numberedValues(key);
			if (values.isEmpty()) {
				return;
			}
			for (int i = 0; i < values.size(); i++) {
				translated.put(key + "[" + i + "]", values.get(i));
			}
		}

		/** The ids of {@code entrystore.auth.saml.idp.<id>.<suffix>} keys whose suffix matches. */
		private Set<String> idpIds(Predicate<String> suffix) {
			Set<String> ids = new TreeSet<>();
			for (var source : environment.getPropertySources()) {
				if (source instanceof EnumerablePropertySource<?> enumerable) {
					for (String name : enumerable.getPropertyNames()) {
						Matcher matcher = IDP_KEY.matcher(name);
						if (matcher.matches() && suffix.test(matcher.group(2))) {
							ids.add(matcher.group(1));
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

		private void rename(String legacyKey, String newKey) {
			transform(legacyKey, newKey, UnaryOperator.identity(), true);
		}

		/**
		 * Maps a set {@code legacyKey} to {@code newKey}, unless the transformation yields null or newKey is set;
		 * a {@code deprecated} legacyKey is reported at WARN.
		 */
		private void transform(String legacyKey, String newKey, UnaryOperator<String> transformation,
							   boolean deprecated) {
			String legacyValue = legacy(legacyKey);
			String value = legacyValue == null ? null : transformation.apply(legacyValue);
			if (value == null) {
				return;
			}
			if (isSet(newKey)) {
				if (deprecated) {
					log.warn("EntryStore property '" + legacyKey + "' is deprecated and ignored because '" + newKey
							+ "' is set.");
				}
				return;
			}
			translated.put(newKey, value);
			if (deprecated) {
				log.warn("EntryStore property '" + legacyKey + "' is deprecated since 6.0 and was applied as '"
						+ newKey + "=" + value + "'; set that key instead.");
			}
		}

		private String legacy(String key) {
			return StringUtils.stripToNull(environment.getProperty(key));
		}

		private boolean isSet(String key) {
			var name = ConfigurationPropertyName.adapt(key, '.');
			return anySource(source -> source.getConfigurationProperty(name) != null);
		}

		private boolean anySource(Predicate<ConfigurationPropertySource> test) {
			return StreamSupport.stream(ConfigurationPropertySources.get(environment).spliterator(), false).anyMatch(test);
		}
	}
}
