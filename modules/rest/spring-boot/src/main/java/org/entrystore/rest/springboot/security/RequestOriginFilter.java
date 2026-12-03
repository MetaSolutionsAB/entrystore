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

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.entrystore.repository.RepositoryManager;
import org.entrystore.rest.springboot.configuration.EntryStoreCorsConfigurationSource;
import org.entrystore.rest.springboot.model.api.ErrorResponse;
import org.entrystore.rest.springboot.util.ErrorResponseWriter;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.WebUtils;

import java.io.IOException;

/**
 * Answers 403 to a state-changing request that carries credentials and that a browser sent from another origin
 * than EntryStore's own or one of {@code entrystore.cors.origins.allow-credentials}.
 *
 * <p>A request is checked when its method is not in {@link CsrfRequestMatcher#SAFE_METHODS} and it carries the
 * session cookie or an {@code Authorization} header. It passes when {@code Sec-Fetch-Site} is {@code same-origin}
 * or {@code none}, when {@code Origin} is the origin of {@code entrystore.baseurl.folder} or matches the
 * credentials list, or when it has neither header, as a client that is not a browser. A browser sends
 * {@code Sec-Fetch-Site} only over HTTPS and to localhost; elsewhere {@code Origin} decides.
 *
 * <p>A POST to a SAML assertion consumer path is not checked: the identity provider's page sends it. An endpoint
 * that must accept a POST from another site needs an exemption here.
 *
 * <p>Reads headers and cookies only, never a request parameter. Turned off with
 * {@code entrystore.csrf.origin-check=false}, in which case {@code SecurityConfig} does not register it.
 */
@Slf4j
@Component
public class RequestOriginFilter extends OncePerRequestFilter {

	static final String REJECTED_MESSAGE = "Requests from this origin are not accepted";

	private static final String SEC_FETCH_SITE = "Sec-Fetch-Site";
	private static final int LOGGED_HEADER_LENGTH = 200;

	private final String sessionCookieName;
	private final SsrfValidator.@Nullable Origin ownOrigin;
	private final EntryStoreCorsConfigurationSource corsConfigurationSource;
	private final ErrorResponseWriter errorResponseWriter;
	private final RequestMatcher samlAcsPost = SamlAcsRequestMatcher.postToAnyAcsPath();

	public RequestOriginFilter(@Value("${server.servlet.session.cookie.name:auth_token}") String sessionCookieName,
							   RepositoryManager repositoryManager,
							   EntryStoreCorsConfigurationSource corsConfigurationSource,
							   ErrorResponseWriter errorResponseWriter) {
		this.sessionCookieName = sessionCookieName;
		this.ownOrigin = SsrfValidator.parseOrigin(String.valueOf(repositoryManager.getRepositoryURL()));
		this.corsConfigurationSource = corsConfigurationSource;
		this.errorResponseWriter = errorResponseWriter;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
									FilterChain filterChain) throws ServletException, IOException {
		String fetchSite = request.getHeader(SEC_FETCH_SITE);
		String origin = request.getHeader(HttpHeaders.ORIGIN);
		if (!isChecked(request) || isAccepted(fetchSite, origin)) {
			filterChain.doFilter(request, response);
			return;
		}

		log.warn("Rejecting {} {} from another origin ({}: {}, Origin: {})", request.getMethod(),
				request.getRequestURI(), SEC_FETCH_SITE, loggable(fetchSite), loggable(origin));
		errorResponseWriter.writeErrorResponseAsJson(response, ErrorResponse.builder()
				.status(HttpStatus.FORBIDDEN.value())
				.path(request.getRequestURI())
				.error(REJECTED_MESSAGE)
				.build());
	}

	private boolean isChecked(HttpServletRequest request) {
		if (CsrfRequestMatcher.SAFE_METHODS.contains(request.getMethod())) {
			return false;
		}
		boolean carriesCredentials = WebUtils.getCookie(request, sessionCookieName) != null
				|| request.getHeader(HttpHeaders.AUTHORIZATION) != null;
		return carriesCredentials && !samlAcsPost.matches(request);
	}

	private boolean isAccepted(@Nullable String fetchSite, @Nullable String origin) {
		if (fetchSite == null && origin == null) {
			return true;
		}
		if ("same-origin".equalsIgnoreCase(fetchSite) || "none".equalsIgnoreCase(fetchSite)) {
			return true;
		}
		return origin != null && (isOwnOrigin(origin) || corsConfigurationSource.allowsCredentials(origin));
	}

	private boolean isOwnOrigin(String origin) {
		return ownOrigin != null && ownOrigin.equals(SsrfValidator.parseOrigin(origin));
	}

	/** The headers are the sender's text: no line breaks into the log, and no more than a fixed length. */
	private static @Nullable String loggable(@Nullable String headerValue) {
		if (headerValue == null) {
			return null;
		}
		String singleLine = headerValue.replaceAll("\\p{Cntrl}", "?");
		return singleLine.length() <= LOGGED_HEADER_LENGTH ? singleLine : singleLine.substring(0, LOGGED_HEADER_LENGTH);
	}
}
