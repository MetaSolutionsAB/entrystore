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

package org.entrystore.rest.springboot.util;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.entrystore.rest.springboot.filter.CacheControlFilter;
import org.entrystore.rest.springboot.model.exception.BadRequestException;
import org.entrystore.rest.springboot.model.exception.CustomResponseException;
import org.entrystore.rest.springboot.model.exception.EntityTooLargeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HttpUtilTest {

	@AfterEach
	void clearSecurityContext() {
		SecurityContextHolder.clearContext();
	}

	@Test
	void charsetOf_contentTypeWithCharset_returnsIt() {
		assertEquals(StandardCharsets.ISO_8859_1, HttpUtil.charsetOf("text/turtle; charset=ISO-8859-1"));
	}

	@Test
	void charsetOf_contentTypeWithoutCharset_defaultsToUtf8() {
		assertEquals(StandardCharsets.UTF_8, HttpUtil.charsetOf("text/turtle"));
	}

	@ParameterizedTest(name = "\"{0}\"")
	@ValueSource(strings = {"text/turtle; charset=no-such-charset", "not a media type", ""})
	void charsetOf_unsupportedCharsetOrUnparseableContentType_isAnsweredUnsupportedMediaType(String contentType) {
		CustomResponseException e = assertThrows(CustomResponseException.class, () -> HttpUtil.charsetOf(contentType));

		assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, e.getStatus());
	}

	@Test
	void rejectContentLengthAbove_lengthAboveTheLimit_throwsNamingTheSubject() {
		EntityTooLargeException e = assertThrows(EntityTooLargeException.class,
				() -> HttpUtil.rejectContentLengthAbove(1025, 1024, "Request body"));

		assertEquals("Request body size (of 1025b) exceeds maximum allowed size of: 1024b", e.getMessage());
	}

	@Test
	void rejectContentLengthAbove_lengthAtTheLimit_passes() {
		assertDoesNotThrow(() -> HttpUtil.rejectContentLengthAbove(1024, 1024, "Request body"));
	}

	@Test
	void rejectContentLengthAbove_unknownLength_passes() {
		assertDoesNotThrow(() -> HttpUtil.rejectContentLengthAbove(-1, 1024, "Request body"));
	}

	@Test
	void rejectContentLengthAbove_noLimit_passesAnyLength() {
		assertDoesNotThrow(() -> HttpUtil.rejectContentLengthAbove(Long.MAX_VALUE, -1, "Request body"));
	}

	@Test
	void readAtMost_streamAboveTheLimit_isNotReadPastTheLimit() {
		EndlessStream endlessStream = new EndlessStream();

		EntityTooLargeException e = assertThrows(EntityTooLargeException.class,
				() -> HttpUtil.readAtMost(endlessStream, 1024, "Request body"));

		assertEquals("Request body exceeds maximum allowed size of: 1024b", e.getMessage());
		// One byte past the limit is what tells a body at the limit from one above it.
		assertEquals(1025, endlessStream.bytesRead);
	}

	@Test
	void readAtMost_streamAtTheLimit_isReturnedWhole() throws Exception {
		byte[] body = "a".repeat(1024).getBytes(StandardCharsets.UTF_8);

		assertArrayEquals(body, HttpUtil.readAtMost(new ByteArrayInputStream(body), 1024, "Request body"));
	}

	@Test
	void readWithin_contentLengthAboveTheLimit_isRejectedBeforeTheBodyIsOpened() {
		EntityTooLargeException e = assertThrows(EntityTooLargeException.class, () -> HttpUtil.readWithin(() -> {
			throw new AssertionError("the request body was opened");
		}, 1025, 1024, "Request body"));

		assertEquals("Request body size (of 1025b) exceeds maximum allowed size of: 1024b", e.getMessage());
	}

	@Test
	void readWithin_bodyWithoutContentLengthAboveTheLimit_isNotReadPastTheLimit() {
		EndlessStream endlessStream = new EndlessStream();

		assertThrows(EntityTooLargeException.class,
				() -> HttpUtil.readWithin(() -> endlessStream, -1, 1024, "Request body"));

		assertEquals(1025, endlessStream.bytesRead);
	}

	@Test
	void readWithin_noLimit_readsTheWholeBody() {
		byte[] body = "a".repeat(2048).getBytes(StandardCharsets.UTF_8);

		assertArrayEquals(body, HttpUtil.readWithin(() -> new ByteArrayInputStream(body), -1, -1, "Request body"));
	}

	@Test
	void readWithin_failedRead_isABadRequestKeepingTheCause() {
		IOException failure = new IOException("connection reset");

		BadRequestException e = assertThrows(BadRequestException.class, () -> HttpUtil.readWithin(() -> {
			throw failure;
		}, -1, 1024, "Request body"));

		assertEquals("Failed to read the request body", e.getMessage());
		assertSame(failure, e.getCause());
	}

	@Test
	void sanitizeForLog_replacesCrLf() {
		assertEquals("a??b", HttpUtil.sanitizeForLog("a\r\nb"));
	}

	@Test
	void sanitizeForLog_replacesOtherControlChars() {
		// BEL (U+0007) and ESC (U+001B) are both control characters that must not appear
		// in log output (terminal-escape forgery, log injection).
		assertEquals("a?b?", HttpUtil.sanitizeForLog("ab"));
	}

	@Test
	void sanitizeForLog_preservesPlainAscii() {
		assertEquals("alice@example.com", HttpUtil.sanitizeForLog("alice@example.com"));
	}

	@Test
	void sanitizeForLog_truncatesAt128Chars() {
		String big = "x".repeat(200);
		String out = HttpUtil.sanitizeForLog(big);
		// 128 visible chars + the single-character ellipsis marker
		assertEquals(129, out.length());
		assertTrue(out.endsWith("…"));
	}

	@Test
	void sanitizeForLog_atBoundaryDoesNotTruncate() {
		String exact = "x".repeat(128);
		assertEquals(exact, HttpUtil.sanitizeForLog(exact));
	}

	@Test
	void sanitizeForLog_nullReturnsLiteral() {
		assertEquals("null", HttpUtil.sanitizeForLog(null));
	}

	@Test
	void sanitizeForLog_emptyReturnsEmpty() {
		assertEquals("", HttpUtil.sanitizeForLog(""));
	}

	@Test
	void sanitizeForLog_truncatesBeforeRegexScan() {
		// A multi-MB padded username on the credential-stuffing hot path must not force the
		// regex pass over its full length. Compare two inputs that share the first 128 chars
		// but differ wildly past that boundary — including control characters in the tail —
		// and assert the two sanitized outputs are byte-identical. If truncation happens
		// after the regex pass, the second input's control-character tail would alter the
		// output (and produce a much larger intermediate StringBuilder while it's at it).
		String prefix = "x".repeat(128);
		String plainTail = "y".repeat(200);
		String controlTail = "\r\n".repeat(50); // 200 control chars
		assertEquals(HttpUtil.sanitizeForLog(prefix + plainTail),
				HttpUtil.sanitizeForLog(prefix + controlTail));
	}

	@Test
	void determineMediaType_formatTakesPrecedenceOverContentType() {
		assertEquals("text/turtle", HttpUtil.determineMediaType(
				MediaType.parseMediaType("text/turtle"), "application/json; charset=UTF-8"));
	}

	@Test
	void determineMediaType_formatWithParameters_preservedVerbatim() {
		// Pins the Javadoc contract: the format branch keeps media-type parameters, unlike the
		// content-type branch which strips them.
		assertEquals("text/turtle;charset=UTF-8", HttpUtil.determineMediaType(
				MediaType.parseMediaType("text/turtle;charset=UTF-8"), "application/json"));
	}

	@Test
	void determineMediaType_nullFormat_fallsBackToNormalizedContentType() {
		assertEquals("application/json", HttpUtil.determineMediaType(null, "application/json; charset=UTF-8"));
	}

	@Test
	void determineMediaType_nullFormatAndUnparseableContentType_returnsNull() {
		assertNull(HttpUtil.determineMediaType(null, "not a media type"));
	}

	@Test
	void determineMediaType_nullFormatAndNullContentType_returnsNull() {
		assertNull(HttpUtil.determineMediaType(null, null));
	}

	@Test
	void clearAuthenticatedSession_clearsContextAndInvalidatesSession() {
		SecurityContextHolder.getContext().setAuthentication(
				new UsernamePasswordAuthenticationToken("u", "p", List.of()));
		var request = new MockHttpServletRequest();
		MockHttpSession session = (MockHttpSession) request.getSession(true);

		HttpUtil.clearAuthenticatedSession(request);

		assertNull(SecurityContextHolder.getContext().getAuthentication(),
				"SecurityContext must be cleared");
		assertTrue(session.isInvalid(), "Session must be invalidated");
	}

	@Test
	void clearAuthenticatedSession_withoutSession_clearsContextOnly() {
		SecurityContextHolder.getContext().setAuthentication(
				new UsernamePasswordAuthenticationToken("u", "p", List.of()));
		var request = new MockHttpServletRequest();
		// No prior getSession(true) call — request.getSession(false) inside the method returns null.

		HttpUtil.clearAuthenticatedSession(request);

		assertNull(SecurityContextHolder.getContext().getAuthentication(),
				"SecurityContext must be cleared even when no session exists");
	}

	@Test
	void clearAuthenticatedSession_invalidateThrowsIllegalStateException_caughtAndContextStillCleared() {
		// Models a race where another request or async dispatch already invalidated the session
		// between getSession(false) returning a non-null reference and our call to invalidate().
		// Spring's MockHttpServletRequest hides this race (it returns null from getSession(false)
		// when the underlying MockHttpSession is invalid), so use Mockito to construct the
		// invariant directly: a non-null session whose invalidate() throws. Without the catch,
		// this IllegalStateException would propagate out of the filter and bypass the JSON
		// deny contract.
		SecurityContextHolder.getContext().setAuthentication(
				new UsernamePasswordAuthenticationToken("u", "p", List.of()));
		HttpServletRequest request = mock(HttpServletRequest.class);
		HttpSession session = mock(HttpSession.class);
		when(request.getSession(false)).thenReturn(session);
		doThrow(new IllegalStateException("already invalidated")).when(session).invalidate();

		HttpUtil.clearAuthenticatedSession(request);

		verify(session).invalidate();
		assertNull(SecurityContextHolder.getContext().getAuthentication(),
				"SecurityContext must be cleared even when session.invalidate() throws IllegalStateException");
	}

	/**
	 * ENTRYSTORE-1055. Six controllers now delegate their Last-Modified and ETag headers here, including
	 * two that previously built them by hand, so the helper is the single point where a regression would
	 * silently drop validators from every one of those responses at once.
	 */
	@Test
	void updateResponseWithModificationDateAndETag_setsBothHeadersFromTheDate() {
		ResponseEntity.BodyBuilder builder = ResponseEntity.ok();

		HttpUtil.updateResponseWithModificationDateAndETag(builder, new Date(1686594567000L));

		HttpHeaders headers = builder.build().getHeaders();
		assertEquals(1686594567000L, headers.getLastModified());
		// Strong ETag, epoch millis, quoted — finer-grained than Last-Modified, which is second-resolution.
		assertEquals("\"1686594567000\"", headers.getETag());
	}

	/**
	 * The null branch is the one RelationController gave up its own explicit guard for, so it has to omit
	 * both headers rather than throw or emit a bogus value. Reachable for any entry whose graph carries
	 * no dcterms:modified — legacy content, a restored backup, or a graph written externally.
	 */
	@Test
	void updateResponseWithModificationDateAndETag_nullDate_omitsBothHeadersInsteadOfThrowing() {
		ResponseEntity.BodyBuilder builder = ResponseEntity.ok();

		HttpUtil.updateResponseWithModificationDateAndETag(builder, null);

		HttpHeaders headers = builder.build().getHeaders();
		assertEquals(-1, headers.getLastModified(), "absent Last-Modified reads as -1");
		assertNull(headers.getETag());
	}

	@Test
	void setRevalidationHeaders_anonymousResponse_getsNoCacheAndVariesOnAcceptAndCredentials() {
		var headers = new HttpHeaders();

		HttpUtil.setRevalidationHeaders(headers, new MockHttpServletResponse(), new Date(1_700_000_000_123L), true);

		assertEquals("\"1700000000123\"", headers.getETag());
		assertEquals(1_700_000_000_000L, headers.getLastModified());
		assertEquals(List.of(HttpHeaders.ACCEPT, HttpHeaders.COOKIE, HttpHeaders.AUTHORIZATION), headers.getVary());
		assertEquals("no-cache", headers.getCacheControl());
	}

	@Test
	void setRevalidationHeaders_authenticatedResponse_keepsTheFiltersCacheControl() {
		var headers = new HttpHeaders();
		var response = new MockHttpServletResponse();
		response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControlFilter.CACHE_CONTROL_AUTHENTICATED);

		HttpUtil.setRevalidationHeaders(headers, response, new Date(1_700_000_000_123L), true);

		assertNull(headers.getCacheControl(), "an entity Cache-Control would replace the filter's private one");
	}

	@Test
	void setRevalidationHeaders_notVaryingWithAccept_variesOnCredentialsOnly() {
		var headers = new HttpHeaders();

		HttpUtil.setRevalidationHeaders(headers, new MockHttpServletResponse(), new Date(1_700_000_000_123L), false);

		assertEquals(List.of(HttpHeaders.COOKIE, HttpHeaders.AUTHORIZATION), headers.getVary());
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', value = {
			"no If-Range                     |                                    | true",
			"current strong ETag             | \"1700000000123\"                 | true",
			"stale strong ETag               | \"1600000000000\"                 | false",
			"weak form of the current ETag   | W/\"1700000000123\"               | false",
			"Last-Modified second            | Tue, 14 Nov 2023 22:13:20 GMT      | true",
			"earlier date                    | Tue, 14 Nov 2023 22:13:19 GMT      | false",
			"unparsable value                | yesterday                          | false"})
	void ifRangeMatches(String description, String ifRange, boolean expected) {
		assertEquals(expected, HttpUtil.ifRangeMatches(ifRange, new Date(1_700_000_000_123L)));
	}

	@ParameterizedTest(name = "{0} -> {2}")
	@CsvSource(nullValues = "NULL", value = {
			"bare name,           ignoreAuth,               ''",
			"empty value,         ignoreAuth=,              ''",
			"decoded value,       a=1&ignoreAuth=x%20y,     x y",
			"first of repeated,   ignoreAuth=1&ignoreAuth=2, 1",
			"encoded name,        ignore%41uth=1,           1",
			"other names only,    ignoreAuthX=1&a=2,        NULL",
			"malformed other,     a=%&ignoreAuth=1,         1",
			"malformed value,     ignoreAuth=%zz,           NULL"
	})
	void getQueryParameter_readsTheQueryString(String description, String query, String expected) {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/x");
		request.setQueryString(query);

		assertEquals(expected, HttpUtil.getQueryParameter(request, "ignoreAuth"));
	}

	@ParameterizedTest(name = "{0} -> {2}")
	@CsvSource(nullValues = "NULL", value = {
			"no query string,     NULL,                false",
			"bare name,           query,               true",
			"empty value,         query=,              true",
			"after other names,   infer=false&query=x, true",
			"encoded name,        qu%65ry=x,           true",
			"malformed value,     query=%zz,           true",
			"malformed other,     a=%&query=x,         true",
			"other names only,    infer=false&a=query, false",
			"name prefix,         queryX=1,            false",
			"different case,      Query=1,             false",
			"malformed name,      query%=1,            false"
	})
	void hasQueryParameter_findsTheNameInTheQueryString(String description, String query, boolean expected) {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/x");
		request.setQueryString(query);

		assertEquals(expected, HttpUtil.hasQueryParameter(request, "query"));
	}

	@Test
	void hasQueryParameter_readsARawQueryStringToo() {
		assertTrue(HttpUtil.hasQueryParameter("infer=false&query=%zz", "query"));
		assertFalse(HttpUtil.hasQueryParameter("infer=false", "query"));
		assertFalse(HttpUtil.hasQueryParameter((String) null, "query"));
	}

	@Test
	void hasQueryParameter_ignoresBodyParameters() {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/x");
		request.setQueryString("infer=false");
		request.addParameter("query", "from-body");

		assertFalse(HttpUtil.hasQueryParameter(request, "query"));
	}

	@Test
	void hasQueryParameter_decodesBracketedName() {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/x");
		request.setQueryString("query%5B%5D=x");

		assertTrue(HttpUtil.hasQueryParameter(request, "query[]"));
	}

	@Test
	void getQueryParameter_ignoresBodyParameters() {
		// getParameter would also return body fields, and parse a multipart body to find them.
		MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/x");
		request.addParameter("ignoreAuth", "from-body");

		assertNull(HttpUtil.getQueryParameter(request, "ignoreAuth"));
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', textBlock = """
			image/png                 | true
			IMAGE/PNG                 | true
			image/jpeg                | true
			image/gif                 | true
			image/webp                | true
			image/avif                | true
			image/bmp                 | true
			image/x-icon              | true
			image/vnd.microsoft.icon  | true
			audio/mpeg                | true
			video/mp4                 | true
			application/pdf           | true
			text/plain                | true
			text/plain;charset=UTF-8  | true
			text/html                 | false
			text/html;charset=UTF-8   | false
			image/svg+xml             | false
			application/xhtml+xml     | false
			text/xml                  | false
			application/xml           | false
			application/json          | true
			application/json;charset=UTF-8 | true
			application/ld+json       | false
			text/json                 | false
			text/csv                  | false
			application/javascript    | false
			application/octet-stream  | false
			video/x+xml               | false
			audio/svg+xml             | false
			""")
	void isDisplayedInline_onlyForTheListedMediaTypes(String mediaType, boolean expected) {
		assertEquals(expected, HttpUtil.isDisplayedInline(MediaType.parseMediaType(mediaType)));
	}
}
