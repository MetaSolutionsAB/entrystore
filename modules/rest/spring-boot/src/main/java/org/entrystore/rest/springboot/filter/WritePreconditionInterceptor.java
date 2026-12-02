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

package org.entrystore.rest.springboot.filter;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.entrystore.Context;
import org.entrystore.Entry;
import org.entrystore.PrincipalManager;
import org.entrystore.PrincipalManager.AccessProperty;
import org.entrystore.rest.springboot.model.exception.CustomResponseException;
import org.entrystore.rest.springboot.service.ContextService;
import org.entrystore.rest.springboot.util.HttpUtil;
import org.springframework.http.ETag;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Answers 412 Precondition Failed to a write on an entry, its metadata or its resource when {@code If-Match} or
 * {@code If-Unmodified-Since} names an older version than what is written. entrystore.js sends the entry's
 * modification date on every save, and EntryScape shows its conflict dialog only on 412.
 *
 * <p>{@code If-Match} passes with {@code *} (on cached external metadata only if a cached copy exists) or with a
 * strong tag of the entry's modification date in milliseconds, the date ETag that entry, metadata and file responses
 * carry; on cached external metadata the cache date passes too. Any other tag fails, including the body-hash and
 * reduced ETags of some GETs, which change without the entry. When {@code If-Match} is present,
 * {@code If-Unmodified-Since} is ignored (RFC 9110, section 13.2.2).
 *
 * <p>As in 5.x, an {@code If-Unmodified-Since} within one second of the entry's modification date passes, since HTTP
 * dates carry no milliseconds; otherwise it fails if it is older than the written representation's date at second
 * precision, which is the cache date for cached external metadata and the entry's modification date elsewhere. An
 * unparsable date is ignored.
 *
 * <p>The caller must first be allowed to read what the route writes (the resource for {@code /resource/}, otherwise
 * the metadata), so a 412 reveals nothing a GET would not. A missing entry, absent headers and safe methods are left
 * to the controller. The check runs before the body is read and is not atomic with the write, so two writes that
 * pass it concurrently both apply.
 */
@Component
@RequiredArgsConstructor
public class WritePreconditionInterceptor implements HandlerInterceptor {

	public static final List<String> PATH_PATTERNS = List.of(
			"/*/entry/*", "/*/resource/*", "/*/metadata/*", "/*/cached-external-metadata/*");

	private static final Set<String> WRITE_METHODS = Set.of("PUT", "POST", "DELETE");

	private final ContextService contextService;

	private final PrincipalManager principalManager;

	@Override
	public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
		if (!WRITE_METHODS.contains(request.getMethod())) {
			return true;
		}
		List<String> ifMatch = Collections.list(request.getHeaders(HttpHeaders.IF_MATCH));
		OptionalLong ifUnmodifiedSince = ifMatch.isEmpty() ? ifUnmodifiedSince(request) : OptionalLong.empty();
		if (ifMatch.isEmpty() && ifUnmodifiedSince.isEmpty()) {
			return true;
		}

		@SuppressWarnings("unchecked")
		Map<String, String> pathVariables =
				(Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
		if (pathVariables == null) {
			return true;
		}
		Context context = contextService.getContext(pathVariables.get("context-id"));
		Entry entry = context != null ? context.get(pathVariables.get("entry-id")) : null;
		Date modified = entry != null ? entry.getModifiedDate() : null;
		if (modified == null) {
			return true;
		}

		String pattern = (String) request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
		boolean resourceRoute = pattern != null && pattern.contains("/resource/");
		principalManager.checkAuthenticatedUserAuthorized(entry,
				resourceRoute ? AccessProperty.ReadResource : AccessProperty.ReadMetadata);

		Date representationDate = "cached-external-metadata".equals(pathVariables.get("type"))
				? entry.getExternalMetadataCacheDate()
				: modified;
		if (!ifMatch.isEmpty()) {
			if (!matches(ETag.parse(String.join(",", ifMatch)), modified, representationDate)) {
				throw new CustomResponseException("The entry has been modified since the version in If-Match",
						HttpStatus.PRECONDITION_FAILED);
			}
		} else if (isModifiedSince(ifUnmodifiedSince.getAsLong(), modified, representationDate)) {
			throw new CustomResponseException("The entry has been modified since the If-Unmodified-Since date",
					HttpStatus.PRECONDITION_FAILED);
		}
		return true;
	}

	/**
	 * @return the {@code If-Unmodified-Since} date, or empty when the header is absent or not a date
	 */
	private static OptionalLong ifUnmodifiedSince(HttpServletRequest request) {
		if (request.getHeader(HttpHeaders.IF_UNMODIFIED_SINCE) == null) {
			return OptionalLong.empty();
		}
		try {
			return OptionalLong.of(request.getDateHeader(HttpHeaders.IF_UNMODIFIED_SINCE));
		} catch (IllegalArgumentException e) {
			return OptionalLong.empty();
		}
	}

	/**
	 * Whether a tag is {@code *} and the written representation exists, or strongly equals the date ETag of the entry's
	 * modification date or of the written representation's date.
	 */
	private static boolean matches(List<ETag> tags, Date modified, Date representationDate) {
		List<ETag> current = Stream.of(modified, representationDate)
				.filter(Objects::nonNull)
				.map(date -> ETag.create(HttpUtil.createDateETag(date)))
				.toList();
		return tags.stream().anyMatch(tag -> tag.isWildcard()
				? representationDate != null
				: current.stream().anyMatch(validator -> tag.compare(validator, true)));
	}

	private static boolean isModifiedSince(long ifUnmodifiedSince, Date modified, Date representationDate) {
		if (Math.abs(modified.getTime() - ifUnmodifiedSince) < 1000) {
			return false;
		}
		return representationDate != null && ifUnmodifiedSince < representationDate.getTime() / 1000 * 1000;
	}
}
