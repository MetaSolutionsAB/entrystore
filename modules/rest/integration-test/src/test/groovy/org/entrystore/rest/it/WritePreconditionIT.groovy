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

import groovy.json.JsonOutput
import org.entrystore.rest.it.util.EntryStoreClient
import org.entrystore.rest.it.util.NameSpaceConst

import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

import static java.net.HttpURLConnection.HTTP_NO_CONTENT
import static java.net.HttpURLConnection.HTTP_OK
import static java.net.HttpURLConnection.HTTP_UNAUTHORIZED

/**
 * Writes with the preconditions entrystore.js sends on every save. An {@code If-Unmodified-Since} older than the
 * entry's modification date must answer 412, as in 5.x. An {@code If-Match} must answer 412 for any tag other than
 * the entry's modification date in milliseconds, or the cache date on cached external metadata, also within the
 * second of the latest save, which {@code If-Unmodified-Since} cannot tell apart. A 412 changes nothing.
 */
class WritePreconditionIT extends BaseSpec {

	static final String CONTEXT_ID = 'write-precondition-it'
	static final int HTTP_PRECONDITION_FAILED = 412
	static final Map LINK_ENTRY = [entrytype: 'link', resource: 'https://a.org']
	static final Map STRING_ENTRY = [graphtype: 'string']
	static final Map REFERENCE_ENTRY =
		[entrytype: 'reference', resource: 'https://a.org', 'cached-external-metadata': 'https://a.org/md']
	static final DateTimeFormatter HTTP_DATE =
		DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.ENGLISH).withZone(ZoneOffset.UTC)

	def setupSpec() {
		getOrCreateContext([contextId: CONTEXT_ID])
	}

	def "PUT metadata with an If-Unmodified-Since older than the entry should return 412 and keep the metadata"() {
		given:
		def entryId = createLinkEntry('original title')
		def stale = httpDate(modified(entryId).minus(Duration.ofHours(1)))

		when:
		def connection = putMetadata(entryId, 'overwritten title', ['If-Unmodified-Since': stale])

		then:
		connection.getResponseCode() == HTTP_PRECONDITION_FAILED
		title(entryId) == 'original title'
	}

	def "PUT metadata with an If-Unmodified-Since of the entry's current modification date should succeed"() {
		given:
		def entryId = createLinkEntry('original title')
		def current = httpDate(modified(entryId))

		when:
		def connection = putMetadata(entryId, 'new title', ['If-Unmodified-Since': current])

		then:
		connection.getResponseCode() == HTTP_NO_CONTENT
		title(entryId) == 'new title'
	}

	def "PUT metadata without preconditions should succeed"() {
		given:
		def entryId = createLinkEntry('original title')

		when:
		def connection = putMetadata(entryId, 'new title', [:])

		then:
		connection.getResponseCode() == HTTP_NO_CONTENT
		title(entryId) == 'new title'
	}

	def "PUT metadata with an unparsable If-Unmodified-Since should ignore the header"() {
		given:
		def entryId = createLinkEntry('original title')

		when:
		def connection = putMetadata(entryId, 'new title', ['If-Unmodified-Since': 'not a date'])

		then:
		connection.getResponseCode() == HTTP_NO_CONTENT
		title(entryId) == 'new title'
	}

	def "a second client saving metadata with the date it read before the first client's save should get 412"() {
		given: 'two clients read the same entry'
		def entryId = createLinkEntry('original title')
		def readByBoth = ['If-Unmodified-Since': httpDate(modified(entryId))]
		// HTTP dates have second precision, so the first save must land in a later second
		sleep(1100)

		when: 'both save with the date they read'
		def first = putMetadata(entryId, 'first client', readByBoth)
		def second = putMetadata(entryId, 'second client', readByBoth)

		then: 'the first save wins and the second client is told about the conflict'
		first.getResponseCode() == HTTP_NO_CONTENT
		second.getResponseCode() == HTTP_PRECONDITION_FAILED
		title(entryId) == 'first client'
	}

	def "a second client saving metadata with the version both clients read should get 412"() {
		given: 'two clients read the same entry and send both headers, as entrystore.js does'
		def entryId = createLinkEntry('original title')
		def readByBoth = modified(entryId)
		def headers = ['If-Match': etag(readByBoth), 'If-Unmodified-Since': httpDate(readByBoth)]

		when: 'both save with what they read, each request sent by reading its status'
		def first = putMetadata(entryId, 'first client', headers).getResponseCode()
		def modifiedByFirst = modified(entryId)
		def second = putMetadata(entryId, 'second client', headers).getResponseCode()

		then: 'the first save wins and the second client is told about the conflict'
		first == HTTP_NO_CONTENT
		modifiedByFirst != readByBoth
		second == HTTP_PRECONDITION_FAILED
		title(entryId) == 'first client'
	}

	def "a stale If-Match should get 412 even when If-Unmodified-Since is the second of the latest save"() {
		given: 'a client read the entry in the same second as another client saved it'
		def entryId = createLinkEntry('original title')
		def readVersion = modified(entryId)
		assert putMetadata(entryId, 'other client', [:]).getResponseCode() == HTTP_NO_CONTENT
		def latestSave = modified(entryId)
		def headers = ['If-Match': etag(readVersion), 'If-Unmodified-Since': httpDate(latestSave)]

		when:
		def connection = putMetadata(entryId, 'overwritten title', headers)

		then:
		connection.getResponseCode() == HTTP_PRECONDITION_FAILED
		title(entryId) == 'other client'
	}

	def "#method #route with a stale #header should return 412 and change nothing"() {
		given:
		def entryId = createEntry(CONTEXT_ID, entryParams)
		def modifiedBefore = modified(entryId)
		def path = '/' + CONTEXT_ID + '/' + route + '/' + entryId
		def headers = [(header): staleValue(header, modifiedBefore)]

		when:
		def connection = method == 'DELETE'
			? EntryStoreClient.deleteRequest(path, null, 'admin', null, headers)
			: EntryStoreClient.putRequest(path, body, 'admin', contentType, headers)

		then:
		connection.getResponseCode() == HTTP_PRECONDITION_FAILED
		modified(entryId) == modifiedBefore

		where:
		method   | route      | entryParams  | body                | contentType        | header
		'PUT'    | 'entry'    | LINK_ENTRY   | '{}'                | 'application/json' | 'If-Unmodified-Since'
		'DELETE' | 'entry'    | LINK_ENTRY   | null                | null               | 'If-Unmodified-Since'
		'DELETE' | 'metadata' | LINK_ENTRY   | null                | null               | 'If-Unmodified-Since'
		'PUT'    | 'resource' | STRING_ENTRY | 'new resource text' | 'text/plain'       | 'If-Unmodified-Since'
		'PUT'    | 'entry'    | LINK_ENTRY   | '{}'                | 'application/json' | 'If-Match'
		'DELETE' | 'entry'    | LINK_ENTRY   | null                | null               | 'If-Match'
		'DELETE' | 'metadata' | LINK_ENTRY   | null                | null               | 'If-Match'
		'PUT'    | 'resource' | STRING_ENTRY | 'new resource text' | 'text/plain'       | 'If-Match'
	}

	def "#method #route with the entry's current If-Match should succeed and apply the write"() {
		given:
		def entryId = createEntry(CONTEXT_ID, entryParams)
		def modifiedBefore = modified(entryId)
		def path = '/' + CONTEXT_ID + '/' + route + '/' + entryId
		def headers = ['If-Match': etag(modifiedBefore)]

		when:
		def connection = method == 'DELETE'
			? EntryStoreClient.deleteRequest(path, null, 'admin', null, headers)
			: EntryStoreClient.putRequest(path, body.call(entryId), 'admin', contentType, headers)

		then:
		connection.getResponseCode() == HTTP_NO_CONTENT
		modified(entryId) != modifiedBefore

		where:
		method   | route      | entryParams  | body                                   | contentType
		'PUT'    | 'entry'    | LINK_ENTRY   | { String id -> entryInfoJson(id) }     | 'application/json'
		'PUT'    | 'metadata' | LINK_ENTRY   | { String id -> metadataJson(id, 't') } | 'application/json'
		'DELETE' | 'metadata' | LINK_ENTRY   | null                                   | null
		'PUT'    | 'resource' | STRING_ENTRY | { String id -> 'new resource text' }   | 'text/plain'
	}

	def "PUT resource should answer with the entry's new modification date as ETag"() {
		given:
		def entryId = createEntry(CONTEXT_ID, STRING_ENTRY)

		when:
		def connection = EntryStoreClient.putRequest('/' + CONTEXT_ID + '/resource/' + entryId, 'new resource text',
			'admin', 'text/plain', ['If-Match': etag(modified(entryId))])

		then:
		connection.getResponseCode() == HTTP_NO_CONTENT
		connection.getHeaderField('ETag') == etag(modified(entryId))
	}

	def "PUT metadata with a matching If-Match and an outdated If-Unmodified-Since should succeed"() {
		given:
		def entryId = createLinkEntry('original title')
		def current = modified(entryId)
		def headers = ['If-Match': etag(current), 'If-Unmodified-Since': httpDate(current.minus(Duration.ofHours(1)))]

		when:
		def connection = putMetadata(entryId, 'new title', headers)

		then:
		connection.getResponseCode() == HTTP_NO_CONTENT
		title(entryId) == 'new title'
	}

	def "PUT metadata with the ETag of the entry with includeAll should return 412, as that ETag is a body hash"() {
		given:
		def entryId = createLinkEntry('original title')
		def get = EntryStoreClient.getRequest('/' + CONTEXT_ID + '/entry/' + entryId + '?includeAll')
		assert get.getResponseCode() == HTTP_OK
		def bodyHashETag = get.getHeaderField('ETag')

		when:
		def connection = putMetadata(entryId, 'overwritten title', ['If-Match': bodyHashETag])

		then:
		connection.getResponseCode() == HTTP_PRECONDITION_FAILED
		title(entryId) == 'original title'
	}

	def "PUT metadata with a weak If-Match of the entry's modification date should return 412"() {
		given:
		def entryId = createLinkEntry('original title')

		when:
		def connection = putMetadata(entryId, 'overwritten title', ['If-Match': 'W/' + etag(modified(entryId))])

		then:
		connection.getResponseCode() == HTTP_PRECONDITION_FAILED
		title(entryId) == 'original title'
	}

	def "PUT cached-external-metadata with an If-Unmodified-Since older than the cached metadata should return 412"() {
		given:
		def entryId = createEntry(CONTEXT_ID, REFERENCE_ENTRY)
		assert putCachedMetadata(entryId, 'cached title', [:]).getResponseCode() == HTTP_NO_CONTENT
		def stale = httpDate(modified(entryId).minus(Duration.ofHours(1)))

		when:
		def connection = putCachedMetadata(entryId, 'overwritten title', ['If-Unmodified-Since': stale])

		then:
		connection.getResponseCode() == HTTP_PRECONDITION_FAILED
		title(entryId, 'cached-external-metadata') == 'cached title'
	}

	def "PUT cached-external-metadata with an If-Unmodified-Since of the entry's modification date should succeed"() {
		given:
		def entryId = createEntry(CONTEXT_ID, REFERENCE_ENTRY)
		assert putCachedMetadata(entryId, 'cached title', [:]).getResponseCode() == HTTP_NO_CONTENT
		def current = httpDate(modified(entryId))

		when:
		def connection = putCachedMetadata(entryId, 'new title', ['If-Unmodified-Since': current])

		then:
		connection.getResponseCode() == HTTP_NO_CONTENT
		title(entryId, 'cached-external-metadata') == 'new title'
	}

	def "PUT cached-external-metadata with If-Match of the entry's modification date should succeed"() {
		given:
		def entryId = createEntry(CONTEXT_ID, REFERENCE_ENTRY)
		assert putCachedMetadata(entryId, 'cached title', [:]).getResponseCode() == HTTP_NO_CONTENT

		when:
		def connection = putCachedMetadata(entryId, 'new title', ['If-Match': etag(modified(entryId))])

		then:
		connection.getResponseCode() == HTTP_NO_CONTENT
		title(entryId, 'cached-external-metadata') == 'new title'
	}

	def "PUT cached-external-metadata with If-Match of the cache date from the previous save's ETag should succeed"() {
		given:
		def entryId = createEntry(CONTEXT_ID, REFERENCE_ENTRY)
		def previousSave = putCachedMetadata(entryId, 'cached title', [:])
		assert previousSave.getResponseCode() == HTTP_NO_CONTENT
		def cacheDateETag = previousSave.getHeaderField('ETag')

		when:
		def connection = putCachedMetadata(entryId, 'new title', ['If-Match': cacheDateETag])

		then:
		connection.getResponseCode() == HTTP_NO_CONTENT
		title(entryId, 'cached-external-metadata') == 'new title'
	}

	def "PUT cached-external-metadata with a stale If-Match should return 412"() {
		given:
		def entryId = createEntry(CONTEXT_ID, REFERENCE_ENTRY)
		assert putCachedMetadata(entryId, 'cached title', [:]).getResponseCode() == HTTP_NO_CONTENT
		def stale = etag(modified(entryId).minus(Duration.ofHours(1)))

		when:
		def connection = putCachedMetadata(entryId, 'overwritten title', ['If-Match': stale])

		then:
		connection.getResponseCode() == HTTP_PRECONDITION_FAILED
		title(entryId, 'cached-external-metadata') == 'cached title'
	}

	def "a user with only write access to the metadata should save with the entry's current modification date"() {
		given:
		def entryId = createLinkEntry('original title')
		grantMetadataWrite(entryId, 'user')
		def current = httpDate(modified(entryId))

		when:
		def connection = putMetadata(entryId, 'written by user', ['If-Unmodified-Since': current], 'user')

		then:
		connection.getResponseCode() == HTTP_NO_CONTENT
		title(entryId) == 'written by user'
	}

	def "a user with only write access to the metadata should get 412 for an old If-Unmodified-Since"() {
		given:
		def entryId = createLinkEntry('original title')
		grantMetadataWrite(entryId, 'user')
		def stale = httpDate(modified(entryId).minus(Duration.ofHours(1)))

		when:
		def connection = putMetadata(entryId, 'written by user', ['If-Unmodified-Since': stale], 'user')

		then:
		connection.getResponseCode() == HTTP_PRECONDITION_FAILED
		title(entryId) == 'original title'
	}

	def "a guest without read access sending an old If-Unmodified-Since should get 401, not 412"() {
		given:
		def entryId = createLinkEntry('original title')
		def stale = httpDate(modified(entryId).minus(Duration.ofHours(1)))

		when:
		def connection = putMetadata(entryId, 'guest title', ['If-Unmodified-Since': stale], '')

		then:
		connection.getResponseCode() == HTTP_UNAUTHORIZED
		JSON_PARSER.parseText(connection.errorStream.text)['error'] == 'Not authorized'
		title(entryId) == 'original title'
	}

	def "a guest without read access sending a stale If-Match should get 401, not 412"() {
		given:
		def entryId = createLinkEntry('original title')
		def stale = etag(modified(entryId).minus(Duration.ofHours(1)))

		when:
		def connection = putMetadata(entryId, 'guest title', ['If-Match': stale], '')

		then:
		connection.getResponseCode() == HTTP_UNAUTHORIZED
		JSON_PARSER.parseText(connection.errorStream.text)['error'] == 'Not authorized'
		title(entryId) == 'original title'
	}

	private static String createLinkEntry(String title) {
		def entryId = createEntry(CONTEXT_ID, [entrytype: 'link', resource: 'https://example.org/' + UUID.randomUUID()])
		assert putMetadata(entryId, title, [:]).getResponseCode() == HTTP_NO_CONTENT
		return entryId
	}

	private static HttpURLConnection putMetadata(String entryId, String title, Map<String, String> headers,
			String asUser = 'admin') {
		return EntryStoreClient.putRequest('/' + CONTEXT_ID + '/metadata/' + entryId, metadataJson(entryId, title),
			asUser, 'application/json', headers)
	}

	private static HttpURLConnection putCachedMetadata(String entryId, String title, Map<String, String> headers) {
		return EntryStoreClient.putRequest('/' + CONTEXT_ID + '/cached-external-metadata/' + entryId,
			metadataJson(entryId, title), 'admin', 'application/json', headers)
	}

	/**
	 * Grants the user es:write on the entry's metadata only, which implies reading it.
	 */
	private static void grantMetadataWrite(String entryId, String username) {
		def metadataUri = EntryStoreClient.baseUrl + '/' + CONTEXT_ID + '/metadata/' + entryId
		def userResourceUri = EntryStoreClient.createdEsUsers[username]['resourceUri']
		def acl = [(metadataUri): [(NameSpaceConst.TERM_WRITE): [[type: 'uri', value: userResourceUri]]]]
		def connection = EntryStoreClient.putRequest('/' + CONTEXT_ID + '/entry/' + entryId, JsonOutput.toJson(acl))
		assert connection.getResponseCode() == HTTP_NO_CONTENT
	}

	private static String metadataJson(String entryId, String title) {
		return JsonOutput.toJson(createTitleMetadataBody(resourceUri(entryId), title)['metadata'])
	}

	private static String title(String entryId, String route = 'metadata') {
		def connection = EntryStoreClient.getRequest('/' + CONTEXT_ID + '/' + route + '/' + entryId)
		assert connection.getResponseCode() == HTTP_OK
		def metadata = JSON_PARSER.parseText(connection.inputStream.text)
		return metadata[resourceUri(entryId)][NameSpaceConst.DC_TERM_TITLE][0]['value']
	}

	private static Map entryInfo(String entryId) {
		def connection = EntryStoreClient.getRequest('/' + CONTEXT_ID + '/entry/' + entryId)
		assert connection.getResponseCode() == HTTP_OK
		return JSON_PARSER.parseText(connection.inputStream.text)['info'] as Map
	}

	private static String entryInfoJson(String entryId) {
		return JsonOutput.toJson(entryInfo(entryId))
	}

	/**
	 * @return the entry's modification date from its entry information, which entrystore.js sends back
	 */
	private static OffsetDateTime modified(String entryId) {
		def entryUri = EntryStoreClient.baseUrl + '/' + CONTEXT_ID + '/entry/' + entryId
		return OffsetDateTime.parse(entryInfo(entryId)[entryUri][NameSpaceConst.DC_TERMS + 'modified'][0]['value']
			.toString())
	}

	private static String resourceUri(String entryId) {
		def entryUri = EntryStoreClient.baseUrl + '/' + CONTEXT_ID + '/entry/' + entryId
		return entryInfo(entryId)[entryUri][NameSpaceConst.TERM_RESOURCE][0]['value'].toString()
	}

	/**
	 * @return a value of {@code header} for a version older than {@code read}: one millisecond older for
	 * {@code If-Match}, to show its precision, and an hour older for {@code If-Unmodified-Since}
	 */
	private static String staleValue(String header, OffsetDateTime read) {
		return header == 'If-Match'
			? etag(read.minus(Duration.ofMillis(1)))
			: httpDate(read.minus(Duration.ofHours(1)))
	}

	private static String etag(OffsetDateTime date) {
		return '"' + date.toInstant().toEpochMilli() + '"'
	}

	private static String httpDate(OffsetDateTime date) {
		return HTTP_DATE.format(date)
	}
}
