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
import org.awaitility.core.ConditionEvaluationLogger
import org.entrystore.rest.it.util.EntryStoreClient
import org.entrystore.rest.it.util.NameSpaceConst
import spock.lang.Unroll

import java.util.concurrent.TimeUnit

import static java.net.HttpURLConnection.HTTP_BAD_REQUEST
import static java.net.HttpURLConnection.HTTP_ENTITY_TOO_LARGE
import static java.net.HttpURLConnection.HTTP_NOT_ACCEPTABLE
import static java.net.HttpURLConnection.HTTP_NO_CONTENT
import static java.net.HttpURLConnection.HTTP_OK
import static java.net.HttpURLConnection.HTTP_UNSUPPORTED_TYPE
import static org.awaitility.Awaitility.await

class SparqlIT extends BaseSpec {

	private static final String VALID_QUERY = 'SELECT * WHERE { ?s ?p ?o } LIMIT 1'
	private static final String EX_PREFIX = 'PREFIX ex: <http://example.org/ns#> '
	private static final String ENCODED_VALID_QUERY = URLEncoder.encode(VALID_QUERY, 'UTF-8')

	private static final String CONTEXT_ID = 'sparql-it-ctx'
	private static final String CONTEXT_ID_2 = 'sparql-it-ctx-2'
	private static final String PUBLIC_TITLE = 'sparql-it-public-marker'
	private static final String PRIVATE_TITLE = 'sparql-it-private-marker'
	private static final String CTX2_PUBLIC_TITLE = 'sparql-it-ctx2-public-marker'

	private static String publicEntryId

	def setupSpec() {
		getOrCreateContext([contextId: CONTEXT_ID])
		getOrCreateContext([contextId: CONTEXT_ID_2])

		def guestUri = EntryStoreClient.baseUrl + '/_principals/resource/_guest'
		// Create the private entry first so the segregation assertion below cannot pass spuriously
		// before its target has been seen by the submitter. PublicRepository.updateEntries skips
		// entries without guest-read on every cycle they are processed, so once the public entry
		// is queryable the private entry has been considered (and rejected) at least once,
		// regardless of whether the three entries shipped in one or several batches.
		createSegregationTestEntry(CONTEXT_ID, PRIVATE_TITLE, null)
		publicEntryId = createSegregationTestEntry(CONTEXT_ID, PUBLIC_TITLE, guestUri)
		createSegregationTestEntry(CONTEXT_ID_2, CTX2_PUBLIC_TITLE, guestUri)

		// Wait until the public entries become queryable. PublicRepository.EntrySubmitter is signalled
		// directly by enqueue()/remove() (wait/notify on queueSignal), so the latency from createEntry
		// returning to the entry being queryable is dominated by RDF4J writes — sub-second in steady
		// state. 5 s is a tight-but-honest ceiling that catches real regressions while leaving margin
		// for cold-JVM warmup and GC pauses on a contended CI runner.
		await()
			.conditionEvaluationListener(new ConditionEvaluationLogger(log::info))
			.atMost(5, TimeUnit.SECONDS)
			.pollInterval(500, TimeUnit.MILLISECONDS)
			.until { sparqlContainsTitle(PUBLIC_TITLE) && sparqlContainsTitle(CTX2_PUBLIC_TITLE) }
	}

	private static String createSegregationTestEntry(String contextId, String title, String guestUriOrNull) {
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def newMetadataIri = EntryStoreClient.baseUrl + '/' + contextId + '/metadata/_newId'

		def params = [entrytype: 'link', resource: 'https://example.org/' + title]
		def body = createTitleMetadataBody(newResourceIri, title)
		if (guestUriOrNull != null) {
			// Grant guest ReadMetadata so the entry is indexed with public:true in Solr
			body.info = [(newMetadataIri): [(NameSpaceConst.TERM_READ): [[type: 'uri', value: guestUriOrNull]]]]
		}
		return createEntry(contextId, params, body)
	}

	private static boolean sparqlContainsTitle(String title) {
		// Escape SPARQL string-literal metacharacters so a title containing " or \ produces a valid query
		// (rather than a 400 that the helper would silently report as "absent")
		def escaped = title.replace('\\', '\\\\').replace('"', '\\"')
		def query = 'SELECT ?s WHERE { ?s <' + NameSpaceConst.DC_TERM_TITLE + '> "' + escaped + '" } LIMIT 1'
		def conn = EntryStoreClient.getRequest(
			'/sparql' + convertMapToQueryParams([query: query, format: 'application/sparql-results+json']), '')
		def status = conn.getResponseCode()
		// Fail fast on any non-200 — the helper-issued query is statically valid, so a 4xx (parser
		// regression, routing change) or 5xx (server fault) is a real test failure, not a "still
		// indexing" signal. Without this, such regressions surface only as 180 s Awaitility timeouts
		// with the generic "condition was not fulfilled" message.
		if (status >= 400) {
			def errBody = (conn.errorStream != null) ? conn.errorStream.text : ''
			throw new AssertionError("Unexpected ${status} from /sparql while waiting for indexing of '${title}': ${errBody}")
		} else if (status != HTTP_OK) {
			log.info('sparqlContainsTitle({}) saw status {}', title, status)
			return false
		}
		def json = JSON_PARSER.parseText(conn.inputStream.text)
		return !(json['results']['bindings'] as List).isEmpty()
	}

	def "GET /sparql without query param should return Bad-Request 400"() {
		when:
		def conn = EntryStoreClient.getRequest('/sparql', '')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
	}

	def "GET /sparql with malformed query should return Bad-Request 400"() {
		given:
		def queryParams = [query: 'this is not sparql {{{']

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
		def err = JSON_PARSER.parseText(conn.errorStream.text)
		err['error'] == 'Malformed SPARQL query'
	}

	def "GET /sparql as guest with default Accept should return binary tuple result"() {
		given:
		def queryParams = [query: VALID_QUERY]

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '', '')

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains('application/x-binary-rdf-results-table')
	}

	def "GET /sparql with format=application/sparql-results+json should return SPARQL JSON"() {
		given:
		def queryParams = [query: VALID_QUERY, format: 'application/sparql-results+json']

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains('application/sparql-results+json')
		def json = JSON_PARSER.parseText(conn.inputStream.text)
		json['head'] != null
		json['results'] != null
	}

	def "GET /sparql with format=text/csv should return CSV"() {
		given:
		def queryParams = [query: VALID_QUERY, format: 'text/csv']

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains('text/csv')
		conn.inputStream.text.startsWith('s,p,o')
	}

	@Unroll
	def "GET /sparql with Accept '#acceptHeader' should respond with Content-Type '#expectedContentType'"() {
		given:
		def queryParams = [query: VALID_QUERY]

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '', acceptHeader)

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains(expectedContentType)

		where:
		acceptHeader                       | expectedContentType
		'application/sparql-results+xml'   | 'application/sparql-results+xml'
		'application/sparql-results+json'  | 'application/sparql-results+json'
		'application/json'                 | 'application/sparql-results+json'
		'application/xml'                  | 'application/sparql-results+xml'
		'text/csv'                         | 'text/csv'
		'*/*'                              | 'application/x-binary-rdf-results-table'
	}

	def "GET /sparql with malformed Accept header should return Bad-Request 400"() {
		given:
		def queryParams = [query: VALID_QUERY]

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '', '!@#$%')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
	}

	@Unroll
	def "GET #path with Accept #acceptHeader should return #expectedContentType results"() {
		given:
		def queryParams = [query: 'SELECT ?title WHERE { VALUES ?title { "Nobelpriset – Ö"@sv } }']

		when:
		def conn = EntryStoreClient.getRequest(path + convertMapToQueryParams(queryParams), '', acceptHeader)

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains(expectedContentType)
		conn.getContentType().contains('charset=UTF-8')
		conn.inputStream.getText('UTF-8') == expectedBody

		where:
		path                        | acceptHeader                     | expectedContentType
		'/sparql'                   | 'application/sparql-results+csv' | 'text/csv'
		'/' + CONTEXT_ID + '/sparql' | 'application/sparql-results+csv' | 'text/csv'
		'/sparql'                   | 'text/tab-separated-values'      | 'text/tab-separated-values'
		'/' + CONTEXT_ID + '/sparql' | 'text/tab-separated-values'      | 'text/tab-separated-values'

		expectedBody = expectedContentType == 'text/csv' ? 'title\r\nNobelpriset – Ö\r\n' : '?title\n"Nobelpriset – Ö"@sv\n'
	}

	def "GET /sparql with Accept of only unsupported types should return Not-Acceptable 406"() {
		given:
		def queryParams = [query: VALID_QUERY]

		when:
		def conn = EntryStoreClient.getRequest(
			'/sparql' + convertMapToQueryParams(queryParams), '', 'text/html, application/rdf+xml')

		then:
		conn.getResponseCode() == HTTP_NOT_ACCEPTABLE
	}

	def "GET /sparql with SERVICE clause should return Bad-Request 400"() {
		given:
		def query = 'SELECT ?s WHERE { SERVICE <http://example.org/sparql> { ?s ?p ?o } }'
		def queryParams = [query: query]

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
		def err = JSON_PARSER.parseText(conn.errorStream.text)
		err['error'].toString().contains('SERVICE')
	}

	def "GET /{contextId}/sparql with SERVICE clause should also return Bad-Request 400"() {
		given:
		def query = 'SELECT ?s WHERE { SERVICE <http://example.org/sparql> { ?s ?p ?o } }'
		def queryParams = [query: query]

		when:
		def conn = EntryStoreClient.getRequest(
			'/' + CONTEXT_ID + '/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
		def err = JSON_PARSER.parseText(conn.errorStream.text)
		err['error'].toString().contains('SERVICE')
	}

	def "GET /sparql with more than 50 triple patterns should return Bad-Request 400"() {
		given:
		def patterns = (0..50).collect { '?s ex:p' + it + ' ?o' + it + ' .' }.join(' ')
		def queryParams = [query: EX_PREFIX + 'SELECT * WHERE { ' + patterns + ' }']

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(conn.errorStream.text)['error'] == 'SPARQL query has more than 50 triple patterns'
	}

	def "GET /sparql with more than 4 transitive property paths should return Bad-Request 400"() {
		given:
		def paths = (0..4).collect { '?n' + it + ' ex:p+ ?n' + (it + 1) + ' .' }.join(' ')
		def queryParams = [query: EX_PREFIX + 'SELECT * WHERE { ' + paths + ' }']

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(conn.errorStream.text)['error'] ==
			'SPARQL query has more than 4 transitive property paths'
	}

	def "GET /sparql joining patterns that share no variable should return Bad-Request 400"() {
		given:
		def queryParams = [query: 'SELECT * WHERE { ?a ?b ?c . ?d ?e ?f }']

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(conn.errorStream.text)['error'] == 'SPARQL query joins patterns that share no variable'
	}

	def "GET /{contextId}/sparql joining patterns that share no variable should also return Bad-Request 400"() {
		given:
		def queryParams = [query: 'SELECT * WHERE { ?a ?b ?c . ?d ?e ?f }']

		when:
		def conn = EntryStoreClient.getRequest(
			'/' + CONTEXT_ID + '/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(conn.errorStream.text)['error'] == 'SPARQL query joins patterns that share no variable'
	}

	def "GET /sparql joining VALUES and patterns with constant subjects without a shared variable should return 200"() {
		given:
		def query = EX_PREFIX + 'SELECT * WHERE { VALUES ?x { 1 } ex:a ex:p ?y . ex:b ex:q ?z }'
		def queryParams = [query: query, format: 'application/sparql-results+json']

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_OK
	}

	def "GET /sparql with more intermediate solutions than max-intermediate-solutions should return Bad-Request 400"() {
		given:
		// 125,000 solutions, over the 100,000 of entrystore-it.properties; ORDER BY collects them before writing
		def values = (1..50).join(' ')
		def query = 'SELECT * WHERE { VALUES ?a { ' + values + ' } VALUES ?b { ' + values + ' } VALUES ?c { ' +
			values + ' } } ORDER BY ?a ?b ?c'
		def queryParams = [query: query]

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(conn.errorStream.text)['error'] ==
			'SPARQL query exceeds the maximum number of intermediate solutions'
	}

	def "POST /sparql form-encoded with output=xml should return SPARQL XML"() {
		given:
		def body = createFormBody([query: VALID_QUERY, output: 'xml'])

		when:
		def conn = EntryStoreClient.postRequest('/sparql', body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains('application/sparql-results+xml')
		conn.inputStream.text.startsWith('<?xml')
	}

	def "POST /sparql form-encoded with output=json should return SPARQL JSON"() {
		given:
		def body = createFormBody([query: VALID_QUERY, output: 'json'])

		when:
		def conn = EntryStoreClient.postRequest('/sparql', body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains('application/sparql-results+json')
	}

	def "POST /sparql form-encoded with output=csv should return CSV"() {
		given:
		def body = createFormBody([query: VALID_QUERY, output: 'csv'])

		when:
		def conn = EntryStoreClient.postRequest('/sparql', body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains('text/csv')
	}

	def "POST /sparql form-encoded with output=tsv should return SPARQL TSV"() {
		given:
		def query = 'SELECT ?title WHERE { VALUES ?title { "Nobelpriset – Ö"@sv } }'
		def body = createFormBody([query: query, output: 'tsv'])

		when:
		def conn = EntryStoreClient.postRequest('/sparql', body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains('text/tab-separated-values')
		conn.getContentType().contains('charset=UTF-8')
		conn.inputStream.getText('UTF-8') == '?title\n"Nobelpriset – Ö"@sv\n'
	}

	def "POST /sparql form-encoded without output should default to SPARQL JSON"() {
		given:
		def body = createFormBody([query: VALID_QUERY])

		when:
		def conn = EntryStoreClient.postRequest('/sparql', body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains('application/sparql-results+json')
	}

	@Unroll
	def "POST /sparql form-encoded with unknown output='#unknownOutput' should return Bad-Request 400"() {
		given:
		def body = createFormBody([query: VALID_QUERY, output: unknownOutput])

		when:
		def conn = EntryStoreClient.postRequest('/sparql', body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST

		where:
		unknownOutput | _
		'jsom'        | _
		'turtle'      | _
		''            | _
	}

	def "POST /sparql form-encoded without query field should return Bad-Request 400"() {
		given:
		def body = createFormBody([output: 'json'])

		when:
		def conn = EntryStoreClient.postRequest('/sparql', body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
	}

	def "POST /sparql with body equal to 32KB cap should succeed"() {
		given:
		// HttpUtil.isLargerThan compares with `>`, so size = MAX_POST_REQUEST_SIZE is admitted.
		// Pad VALID_QUERY with a SPARQL line comment up to the cap. Alphanumeric padding inside
		// the comment survives URL-encoding 1-to-1, so the wire length is predictable; the
		// comment runs to end-of-line and does not affect parsing.
		def overhead = createFormBody([query: VALID_QUERY + ' # ']).length()
		def body = createFormBody([query: VALID_QUERY + ' # ' + 'a' * (32 * 1024 - overhead)])
		assert body.length() == 32 * 1024

		when:
		def conn = EntryStoreClient.postRequest('/sparql', body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_OK
	}

	def "POST /sparql with body 32KB + 1 should return Payload-Too-Large 413"() {
		given:
		// One byte over the cap is the tightest regression guard: a silent change that raises
		// MAX_POST_REQUEST_SIZE would let this slip through.
		def overhead = createFormBody([query: VALID_QUERY + ' # ']).length()
		def body = createFormBody([query: VALID_QUERY + ' # ' + 'a' * (32 * 1024 - overhead + 1)])
		assert body.length() == 32 * 1024 + 1

		when:
		def conn = EntryStoreClient.postRequest('/sparql', body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_ENTITY_TOO_LARGE
	}

	def "POST /sparql with non-form Content-Type should return Unsupported-Media-Type 415"() {
		given:
		// Pins the form-only contract so a future change adding application/sparql-query support
		// (which would bypass the size check and the `output` parameter mapping) is caught here.
		def body = VALID_QUERY

		when:
		def conn = EntryStoreClient.postRequest('/sparql', body, '', 'application/sparql-query')

		then:
		conn.getResponseCode() == HTTP_UNSUPPORTED_TYPE
	}

	@Unroll
	def "POST #path with #urlQuery in the URL query string should return Bad-Request 400"() {
		given:
		// query and output are read from the form body only; @RequestParam would otherwise also bind them
		// (or their name[] alias) from the URL.
		def body = createFormBody(formFields)

		when:
		def conn = EntryStoreClient.postRequest(path + urlQuery, body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(conn.errorStream.text)['error'].toString().contains('form body')

		where:
		path                         | urlQuery                                 | formFields
		'/sparql'                    | '?query=' + ENCODED_VALID_QUERY          | [:]
		'/sparql'                    | '?infer=false&query'                     | [query: VALID_QUERY]
		'/sparql'                    | '?query='                                | [query: VALID_QUERY]
		'/sparql'                    | '?qu%65ry=' + ENCODED_VALID_QUERY        | [:]
		'/sparql'                    | '?query%5B%5D=' + ENCODED_VALID_QUERY    | [:]
		'/sparql'                    | '?output=xml'                            | [query: VALID_QUERY]
		'/sparql'                    | '?output%5B%5D=xml'                      | [query: VALID_QUERY]
		'/' + CONTEXT_ID + '/sparql' | '?query=' + ENCODED_VALID_QUERY          | [:]
		'/' + CONTEXT_ID + '/sparql' | '?query%5B%5D=' + ENCODED_VALID_QUERY    | [:]
		'/' + CONTEXT_ID + '/sparql' | '?output=json'                           | [query: VALID_QUERY]
	}

	def "POST /sparql form-encoded with an unrelated URL parameter should ignore it and return the results"() {
		given:
		// RDF4J protocol clients send ?infer=false with the query in the body; 5.x ignored URL parameters.
		def query = 'SELECT ?title WHERE { VALUES ?title { "sparql-it-infer" } }'
		def body = createFormBody([query: query, output: 'json'])

		when:
		def conn = EntryStoreClient.postRequest('/sparql?infer=false', body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains('application/sparql-results+json')
		def json = JSON_PARSER.parseText(conn.inputStream.text)
		(json['results']['bindings'] as List).collect { it['title']['value'] } == ['sparql-it-infer']
	}

	def "POST /{contextId}/sparql form-encoded with an unrelated URL parameter should ignore it and return the results"() {
		given:
		def query = 'SELECT ?title WHERE { ?s <' + NameSpaceConst.DC_TERM_TITLE + '> ?title } LIMIT 100'
		def body = createFormBody([query: query, output: 'json'])

		when:
		def conn = EntryStoreClient.postRequest(
			'/' + CONTEXT_ID + '/sparql?infer=false', body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_OK
		def json = JSON_PARSER.parseText(conn.inputStream.text)
		def titles = (json['results']['bindings'] as List).collect { it['title']['value'] }
		titles.contains(PUBLIC_TITLE)
		!titles.contains(CTX2_PUBLIC_TITLE)
	}

	def "GET /{contextId}/sparql with valid query should return 200"() {
		given:
		def queryParams = [query: VALID_QUERY, format: 'application/sparql-results+json']

		when:
		def conn = EntryStoreClient.getRequest('/' + CONTEXT_ID + '/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains('application/sparql-results+json')
		def json = JSON_PARSER.parseText(conn.inputStream.text)
		json['head'] != null
		json['results'] != null
	}

	def "GET /{unknownContextId}/sparql must not disclose context existence"() {
		// CWE-204: a 404 here would let an anonymous client enumerate context IDs by observing
		// the status difference between missing and existing-but-private contexts. Both must
		// produce 200 with empty bindings.
		given:
		def queryParams = [query: VALID_QUERY, format: 'application/sparql-results+json']

		when:
		def conn = EntryStoreClient.getRequest('/no-such-ctx-' + System.currentTimeMillis() + '/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_OK
		def json = JSON_PARSER.parseText(conn.inputStream.text)
		(json['results']['bindings'] as List).isEmpty()
	}

	@Unroll
	def "GET /#reservedName/sparql with reserved endpoint name as context-id returns empty result"() {
		// Reserved names cannot become real contexts (ContextService rejects them at creation),
		// so the named-graph filter resolves to a synthesised URI that has no triples in the
		// public repo. The post-M7 contract is uniform 200/empty for missing/reserved/private.
		given:
		def queryParams = [query: VALID_QUERY, format: 'application/sparql-results+json']

		when:
		def conn = EntryStoreClient.getRequest('/' + reservedName + '/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_OK
		def json = JSON_PARSER.parseText(conn.inputStream.text)
		(json['results']['bindings'] as List).isEmpty()

		where:
		reservedName | _
		'sparql'     | _
		'search'     | _
		'validator'  | _
		'lookup'     | _
	}

	@Unroll
	def "GET /#systemContext/sparql as guest must not leak principal/context data"() {
		given:
		// _principals and _contexts are real contexts holding user/group/ACL data. resolveNamedGraphUri
		// scopes the query to that context's named graph, AND PublicRepository.updateEntries refuses to
		// mirror entries that lack guest-read — so the named graph for these system contexts is empty
		// in the public repo and the scoped query has nothing to return.
		def queryParams = [query: VALID_QUERY, format: 'application/sparql-results+json']

		when:
		def conn = EntryStoreClient.getRequest('/' + systemContext + '/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_OK
		def json = JSON_PARSER.parseText(conn.inputStream.text)
		(json['results']['bindings'] as List).isEmpty()

		where:
		systemContext | _
		'_principals' | _
		'_contexts'   | _
	}

	def "GET /sparql with conflicting format and Accept should honour format"() {
		given:
		def queryParams = [query: VALID_QUERY, format: 'text/csv']

		when:
		def conn = EntryStoreClient.getRequest(
			'/sparql' + convertMapToQueryParams(queryParams), '', 'application/sparql-results+json')

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains('text/csv')
	}

	def "GET /sparql segregates public-readable entries from private ones"() {
		expect:
		// PublicRepository.updateEntries skips entries that lack guest-read in their ACL, so by the
		// time PUBLIC_TITLE is queryable the private entry has been seen and rejected on at least
		// one submitter cycle. The fact that setupSpec created the private entry first only ensures
		// the rejection happens *before* this assertion runs, not that all three entries shipped in
		// the same batch.
		sparqlContainsTitle(PUBLIC_TITLE)
		!sparqlContainsTitle(PRIVATE_TITLE)
	}

	def "GET /sparql returns a public statement once, not once per graph that stores it"() {
		given:
		def query = 'SELECT ?s WHERE { ?s <' + NameSpaceConst.DC_TERM_TITLE + '> "' + PUBLIC_TITLE + '" }'
		def queryParams = [query: query, format: 'application/sparql-results+json']

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_OK
		(JSON_PARSER.parseText(conn.inputStream.text)['results']['bindings'] as List).size() == 1
	}

	def "GET /sparql returns each solution of a three-pattern join once"() {
		given:
		// Each pattern matches the entry's single title; without the rewrite each matched once per graph copy.
		def title = '<' + NameSpaceConst.DC_TERM_TITLE + '>'
		def query = 'SELECT ?s ?t WHERE { ?s ' + title + ' "' + PUBLIC_TITLE + '" . ?s ' + title + ' ?t . ?s ' +
			title + ' ?t2 }'
		def queryParams = [query: query, format: 'application/sparql-results+json']

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_OK
		def bindings = JSON_PARSER.parseText(conn.inputStream.text)['results']['bindings'] as List
		bindings.size() == 1
		bindings[0]['t']['value'] == PUBLIC_TITLE
	}

	def "GET /sparql binds GRAPH ?g only to context graphs by default"() {
		given:
		def query = 'SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s <' + NameSpaceConst.DC_TERM_TITLE + '> "' +
			PUBLIC_TITLE + '" } }'
		def queryParams = [query: query, format: 'application/sparql-results+json']

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_OK
		def bindings = JSON_PARSER.parseText(conn.inputStream.text)['results']['bindings'] as List
		bindings.collect { it['g']['value'] } == [EntryStoreClient.baseUrl + '/' + CONTEXT_ID]
	}

	def "GET /sparql matches nothing in an entry's metadata graph by default"() {
		given:
		def metadataGraph = EntryStoreClient.baseUrl + '/' + CONTEXT_ID + '/metadata/' + publicEntryId
		def query = 'SELECT ?s ?p ?o WHERE { GRAPH <' + metadataGraph + '> { ?s ?p ?o } }'
		def queryParams = [query: query, format: 'application/sparql-results+json']

		when:
		def conn = EntryStoreClient.getRequest('/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_OK
		(JSON_PARSER.parseText(conn.inputStream.text)['results']['bindings'] as List).isEmpty()
	}

	def "GET /sparql keeps a statement after one of two entries of the context stating it is deleted"() {
		given:
		def guestUri = EntryStoreClient.baseUrl + '/_principals/resource/_guest'
		def sharedTitle = 'sparql-it-shared-statement'
		def first = createEntryStatingSharedTitle('sparql-it-shared-first', sharedTitle, guestUri)
		createEntryStatingSharedTitle('sparql-it-shared-second', sharedTitle, guestUri)
		await().atMost(5, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS).until {
			sparqlContainsTitle('sparql-it-shared-first') && sparqlContainsTitle('sparql-it-shared-second')
		}

		when:
		def deleted = EntryStoreClient.deleteRequest('/' + CONTEXT_ID + '/entry/' + first)

		then:
		deleted.getResponseCode() == HTTP_NO_CONTENT
		// The other statements of the deleted entry are gone once the removal reached the public repository.
		await().atMost(5, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS).until {
			!sparqlContainsTitle('sparql-it-shared-first')
		}
		sparqlContainsTitle(sharedTitle)
	}

	def "GET /sparql finds a public graph entry's resource statement in its context graph, not in its resource graph"() {
		given:
		def resourceTitle = 'sparql-it-graph-resource'
		def entryId = createPublicGraphEntry(resourceTitle)
		def resourceGraph = EntryStoreClient.baseUrl + '/' + CONTEXT_ID + '/resource/' + entryId

		when:
		await().atMost(5, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS).until {
			sparqlContainsTitle(resourceTitle)
		}

		then:
		sparqlBindings('SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s <' + NameSpaceConst.DC_TERM_TITLE + '> "' +
			resourceTitle + '" } }').collect { it['g']['value'] } == [EntryStoreClient.baseUrl + '/' + CONTEXT_ID]
		sparqlBindings('SELECT ?s ?p ?o WHERE { GRAPH <' + resourceGraph + '> { ?s ?p ?o } }').isEmpty()
	}

	def "GET /sparql finds the statements of a public graph entry's replaced resource instead of the old ones"() {
		given:
		def entryId = createPublicGraphEntry('sparql-it-graph-before')
		await().atMost(5, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS).until {
			sparqlContainsTitle('sparql-it-graph-before')
		}

		when:
		def put = EntryStoreClient.putRequest('/' + CONTEXT_ID + '/resource/' + entryId,
			JsonOutput.toJson(graphResource('sparql-it-graph-after')), 'admin', 'application/rdf+json')

		then:
		put.getResponseCode() < 300
		await().atMost(5, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS).until {
			sparqlContainsTitle('sparql-it-graph-after')
		}
		!sparqlContainsTitle('sparql-it-graph-before')
	}

	/** A graph entry whose metadata and resource the guest can read, with {@code resourceTitle} in its resource. */
	private static String createPublicGraphEntry(String resourceTitle) {
		def guestUri = EntryStoreClient.baseUrl + '/_principals/resource/_guest'
		def newResourceIri = EntryStoreClient.baseUrl + '/' + CONTEXT_ID + '/resource/_newId'
		def newMetadataIri = EntryStoreClient.baseUrl + '/' + CONTEXT_ID + '/metadata/_newId'
		def body = createTitleMetadataBody(newResourceIri, resourceTitle + '-metadata')
		body.resource = graphResource(resourceTitle)
		body.info = [
			(newMetadataIri): [(NameSpaceConst.TERM_READ): [[type: 'uri', value: guestUri]]],
			(newResourceIri): [(NameSpaceConst.TERM_READ): [[type: 'uri', value: guestUri]]]
		]
		return createEntry(CONTEXT_ID, [graphtype: 'graph'], body)
	}

	private static Map graphResource(String title) {
		return ['https://example.org/sparql-it-graph-subject':
			[(NameSpaceConst.DC_TERM_TITLE): [[type: 'literal', value: title]]]]
	}

	private static List sparqlBindings(String query) {
		def conn = EntryStoreClient.getRequest(
			'/sparql' + convertMapToQueryParams([query: query, format: 'application/sparql-results+json']), '')
		assert conn.getResponseCode() == HTTP_OK
		return JSON_PARSER.parseText(conn.inputStream.text)['results']['bindings'] as List
	}

	/** Its own title about its resource, and the shared title about a subject that both entries describe. */
	private static String createEntryStatingSharedTitle(String ownTitle, String sharedTitle, String guestUri) {
		def newResourceIri = EntryStoreClient.baseUrl + '/' + CONTEXT_ID + '/resource/_newId'
		def newMetadataIri = EntryStoreClient.baseUrl + '/' + CONTEXT_ID + '/metadata/_newId'
		def body = createTitleMetadataBody(newResourceIri, ownTitle)
		body.metadata['https://example.org/sparql-it-shared-subject'] =
			[(NameSpaceConst.DC_TERM_TITLE): [[type: 'literal', value: sharedTitle]]]
		body.info = [(newMetadataIri): [(NameSpaceConst.TERM_READ): [[type: 'uri', value: guestUri]]]]
		return createEntry(CONTEXT_ID, [entrytype: 'link', resource: 'https://example.org/' + ownTitle], body)
	}

	@Unroll
	def "GET /#requestedContext/sparql exposes only that context's triples"() {
		given:
		// CONTEXT_ID owns PUBLIC_TITLE; CONTEXT_ID_2 owns CTX2_PUBLIC_TITLE. Both directions of the
		// named-graph filter must hold: each context-scoped endpoint surfaces its own marker and
		// excludes the other's. Asserting only one direction would let a regression that empties
		// every context-scoped query (e.g. wrong IRI in SimpleDataset) pass the negative half.
		def query = 'SELECT ?title WHERE { ?s <' + NameSpaceConst.DC_TERM_TITLE + '> ?title } LIMIT 100'
		def queryParams = [query: query, format: 'application/sparql-results+json']

		when:
		def conn = EntryStoreClient.getRequest(
			'/' + requestedContext + '/sparql' + convertMapToQueryParams(queryParams), '')

		then:
		conn.getResponseCode() == HTTP_OK
		def json = JSON_PARSER.parseText(conn.inputStream.text)
		def titles = (json['results']['bindings'] as List).collect { it['title']['value'] }
		titles.contains(expectedTitle)
		!titles.contains(forbiddenTitle)

		where:
		requestedContext | expectedTitle      | forbiddenTitle
		CONTEXT_ID       | PUBLIC_TITLE       | CTX2_PUBLIC_TITLE
		CONTEXT_ID_2     | CTX2_PUBLIC_TITLE  | PUBLIC_TITLE
	}

	def "POST /{contextId}/sparql form-encoded should run the query against that context's named graph"() {
		given:
		def query = 'SELECT ?title WHERE { ?s <' + NameSpaceConst.DC_TERM_TITLE + '> ?title } LIMIT 100'
		def body = createFormBody([query: query, output: 'json'])

		when:
		def conn = EntryStoreClient.postRequest(
			'/' + CONTEXT_ID + '/sparql', body, '', 'application/x-www-form-urlencoded')

		then:
		conn.getResponseCode() == HTTP_OK
		conn.getContentType().contains('application/sparql-results+json')
		def json = JSON_PARSER.parseText(conn.inputStream.text)
		def titles = (json['results']['bindings'] as List).collect { it['title']['value'] }
		titles.contains(PUBLIC_TITLE)
		!titles.contains(CTX2_PUBLIC_TITLE)
	}
}
