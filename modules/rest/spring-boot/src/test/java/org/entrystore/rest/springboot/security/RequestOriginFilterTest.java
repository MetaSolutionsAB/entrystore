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

package org.entrystore.rest.springboot.security;

import jakarta.servlet.http.Cookie;
import org.entrystore.repository.RepositoryManager;
import org.entrystore.rest.springboot.configuration.CorsProperties;
import org.entrystore.rest.springboot.configuration.EntryStoreCorsConfigurationSource;
import org.entrystore.rest.springboot.util.ErrorResponseWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import java.net.MalformedURLException;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RequestOriginFilterTest {

	private static final String BASE_URL = "https://store.example.org/store/";
	private static final String OTHER_ORIGIN = "https://elsewhere.example.net";
	private static final String ABSENT = "-";

	// OTHER_ORIGIN is on the plain list only; the credentials list has one exact origin and one pattern.
	private static final CorsProperties CORS = new CorsProperties(true, OTHER_ORIGIN,
			"https://app.example.org,*.trusted.example.org", "", -1);

	private final RequestOriginFilter filter = filter(BASE_URL, CORS);

	@ParameterizedTest(name = "Sec-Fetch-Site {0}, Origin {1} -> passes: {2}")
	@CsvSource({
			"same-origin, -,                               true",
			"same-origin, https://elsewhere.example.net,   true",
			"none,        -,                               true",
			"-,           -,                               true",
			"-,           https://store.example.org,       true",
			"same-site,   https://store.example.org,       true",
			"cross-site,  https://app.example.org,         true",
			"-,           https://app.example.org,         true",
			"same-site,   https://a.trusted.example.org,   true",
			"cross-site,  -,                               false",
			"same-site,   -,                               false",
			"cross-site,  https://elsewhere.example.net,   false",
			"same-site,   https://elsewhere.example.net,   false",
			"-,           https://elsewhere.example.net,   false",
			"-,           null,                            false",
			"cross-site,  null,                            false",
			"-,           not a url,                       false",
			"-,           https://store.example.org.evil.net, false",
			"-,           http://store.example.org,        false",
	})
	void postWithSessionCookie(String fetchSite, String origin, boolean passes) throws Exception {
		MockHttpServletRequest request = postWithSessionCookie();
		if (!ABSENT.equals(fetchSite)) {
			request.addHeader("Sec-Fetch-Site", fetchSite);
		}
		if (!ABSENT.equals(origin)) {
			request.addHeader("Origin", origin);
		}

		assertEquals(passes, passes(filter, request));
	}

	@ParameterizedTest(name = "{0} from another origin is rejected")
	@ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
	void everyUnsafeMethodIsChecked(String method) throws Exception {
		var request = new MockHttpServletRequest(method, "/1/entry/2");
		request.setCookies(new Cookie("auth_token", "session-id"));
		request.addHeader("Origin", OTHER_ORIGIN);

		assertFalse(passes(filter, request));
	}

	@ParameterizedTest(name = "{0} from another origin passes")
	@ValueSource(strings = {"GET", "HEAD", "OPTIONS", "TRACE"})
	void safeMethodsAreNotChecked(String method) throws Exception {
		var request = new MockHttpServletRequest(method, "/1/entry/2");
		request.setCookies(new Cookie("auth_token", "session-id"));
		request.addHeader("Origin", OTHER_ORIGIN);
		request.addHeader("Sec-Fetch-Site", "cross-site");

		assertTrue(passes(filter, request));
	}

	@Test
	void postWithoutCredentials_fromAnotherOrigin_passes() throws Exception {
		var request = new MockHttpServletRequest("POST", "/sparql");
		request.addHeader("Origin", OTHER_ORIGIN);
		request.addHeader("Sec-Fetch-Site", "cross-site");

		assertTrue(passes(filter, request));
	}

	@Test
	void postWithAuthorizationHeaderOnly_fromAnotherOrigin_isRejected() throws Exception {
		var request = new MockHttpServletRequest("POST", "/1");
		request.addHeader("Authorization", "Basic YWRtaW46YWRtaW5wYXNz");
		request.addHeader("Origin", OTHER_ORIGIN);

		assertFalse(passes(filter, request));
	}

	@ParameterizedTest(name = "POST {0} from the identity provider passes")
	@ValueSource(strings = {"/login/saml2/sso/keycloak", "/login/saml2/sso", "/auth/saml"})
	void samlResponsePost_fromAnotherOrigin_passes(String path) throws Exception {
		var request = new MockHttpServletRequest("POST", path);
		request.setCookies(new Cookie("auth_token", "session-id"));
		request.addHeader("Origin", "https://idp.example.net");
		request.addHeader("Sec-Fetch-Site", "cross-site");

		assertTrue(passes(filter, request));
	}

	@Test
	void loginPost_fromAnotherOrigin_isRejected() throws Exception {
		var request = new MockHttpServletRequest("POST", "/auth/cookie");
		request.setCookies(new Cookie("auth_token", "session-id"));
		request.addHeader("Origin", OTHER_ORIGIN);

		assertFalse(passes(filter, request));
	}

	@Test
	void baseUrlWithExplicitDefaultPort_equalsOriginWithoutPort() throws Exception {
		RequestOriginFilter explicitPort = filter("https://store.example.org:443/store/", CORS);
		MockHttpServletRequest request = postWithSessionCookie();
		request.addHeader("Origin", "https://STORE.example.org");

		assertTrue(passes(explicitPort, request));
	}

	@Test
	void corsOff_acceptsOnlyTheOwnOrigin() throws Exception {
		RequestOriginFilter corsOff = filter(BASE_URL, new CorsProperties(false, "*", "https://app.example.org", "", -1));
		MockHttpServletRequest fromListedOrigin = postWithSessionCookie();
		fromListedOrigin.addHeader("Origin", "https://app.example.org");
		MockHttpServletRequest fromOwnOrigin = postWithSessionCookie();
		fromOwnOrigin.addHeader("Origin", "https://store.example.org");

		assertFalse(passes(corsOff, fromListedOrigin));
		assertTrue(passes(corsOff, fromOwnOrigin));
	}

	@Test
	void rejection_answers403AsJson_andLeavesTheSessionCookieAlone() throws Exception {
		MockHttpServletRequest request = postWithSessionCookie();
		request.addHeader("Origin", OTHER_ORIGIN);
		var response = new MockHttpServletResponse();
		var chain = new MockFilterChain();

		filter.doFilter(request, response, chain);

		assertNull(chain.getRequest(), "a rejected request must not reach the rest of the chain");
		assertEquals(403, response.getStatus());
		assertEquals("application/json", response.getContentType());
		var body = JsonMapper.builder().build().readTree(response.getContentAsString());
		assertEquals(403, body.get("status").asInt());
		assertEquals(RequestOriginFilter.REJECTED_MESSAGE, body.get("error").asString());
		assertEquals("/_principals/groups", body.get("path").asString());
		assertNull(response.getHeader("Set-Cookie"));
	}

	private static MockHttpServletRequest postWithSessionCookie() {
		var request = new MockHttpServletRequest("POST", "/_principals/groups");
		request.setCookies(new Cookie("auth_token", "session-id"));
		return request;
	}

	private static boolean passes(RequestOriginFilter filter, MockHttpServletRequest request) throws Exception {
		var response = new MockHttpServletResponse();
		var chain = new MockFilterChain();
		filter.doFilter(request, response, chain);
		boolean reachedChain = chain.getRequest() != null;
		if (!reachedChain) {
			assertEquals(403, response.getStatus());
		}
		return reachedChain;
	}

	private static RequestOriginFilter filter(String baseUrl, CorsProperties cors) {
		try {
			RepositoryManager repositoryManager = mock(RepositoryManager.class);
			when(repositoryManager.getRepositoryURL()).thenReturn(URI.create(baseUrl).toURL());
			return new RequestOriginFilter("auth_token", repositoryManager,
					new EntryStoreCorsConfigurationSource(cors), new ErrorResponseWriter(JsonMapper.builder().build()));
		} catch (MalformedURLException e) {
			throw new IllegalArgumentException(e);
		}
	}
}
