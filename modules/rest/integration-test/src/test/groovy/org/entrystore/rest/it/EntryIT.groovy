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
import groovy.xml.XmlParser
import org.entrystore.repository.util.NS
import org.entrystore.rest.it.util.EntryStoreClient
import org.entrystore.rest.it.util.NameSpaceConst
import org.springframework.http.HttpMethod

import java.text.SimpleDateFormat
import java.time.Year
import java.util.concurrent.TimeUnit

import static java.net.HttpURLConnection.HTTP_BAD_REQUEST
import static java.net.HttpURLConnection.HTTP_CONFLICT
import static java.net.HttpURLConnection.HTTP_CREATED
import static java.net.HttpURLConnection.HTTP_FORBIDDEN
import static java.net.HttpURLConnection.HTTP_NOT_ACCEPTABLE
import static java.net.HttpURLConnection.HTTP_NOT_FOUND
import static java.net.HttpURLConnection.HTTP_NO_CONTENT
import static java.net.HttpURLConnection.HTTP_OK
import static java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import static java.nio.charset.StandardCharsets.ISO_8859_1
import static org.awaitility.Awaitility.await

class EntryIT extends BaseSpec {

	def static contextId = '10'
	def resourceUrl = 'https://bbc.co.uk'
	def encodedUrl = 'http://example.com/test%20ing'

	// Its own context, as several specs assert an exact entry count in contextId.
	static final String RDF_FORMAT_CONTEXT_ID = 'entryRdfFormatContext'

	// Its own context, for the same reason.
	static final String BODY_CHECK_CONTEXT_ID = 'entryBodyCheckContext'

	def setupSpec() {
		getOrCreateContext([contextId: contextId])
	}

	def getOrCreateRdfFormatEntry() {
		getOrCreateContext([contextId: RDF_FORMAT_CONTEXT_ID])
		def newResourceIri = EntryStoreClient.baseUrl + '/' + RDF_FORMAT_CONTEXT_ID + '/resource/_newId'
		return getOrCreateEntry(RDF_FORMAT_CONTEXT_ID, [id: 'rdfFormatEntry'],
			createTitleMetadataBody(newResourceIri, 'rdfFormat title'))
	}

	/**
	 * ENTRYSTORE-1055. The 201 from this endpoint carries Last-Modified and ETag, but no test asserted
	 * them — the suite's other ETag assertions all cover read endpoints. When ContextController moved to
	 * HttpUtil's helper the change was covered by nothing, and before that the only thing enforcing the
	 * headers was an NPE on a null modification date, which the helper deliberately replaced with a log
	 * line. Without this, a create response could lose its validators and a client issuing a conditional
	 * PUT straight afterwards would silently lose optimistic-concurrency protection.
	 */
	def "POST /{context-id} should return 201 with Last-Modified and ETag headers"() {
		given:
		// Its own context: several tests in this spec assert an exact entry count in contextId, so
		// creating an entry there would break them depending on declaration order.
		def headerContextId = '11'
		getOrCreateContext([contextId: headerContextId])
		def beforeRequest = new Date()
		def params = [entrytype: 'link', resource: resourceUrl]

		when:
		def connection = EntryStoreClient.postRequest('/' + headerContextId + convertMapToQueryParams(params), '{}')

		then:
		connection.getResponseCode() == HTTP_CREATED

		def lastModified = connection.getHeaderField('Last-Modified')
		lastModified != null
		def httpDateFormat = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
		httpDateFormat.parse(lastModified).time >= beforeRequest.time - 1000

		def etag = connection.getHeaderField('ETag')
		etag != null
		etag ==~ /"\d+"/
	}

	def "POST /{context-id}?entrytype=link without metadata, should create a new link entry with empty metadata"() {
		given:
		def params = [entrytype: 'link', resource: resourceUrl]

		when:
		def entryId = createEntry(contextId, params)

		then:
		entryId.length() > 0

		// fetch entries under the context
		def contextConn = EntryStoreClient.getRequest('/' + contextId)
		contextConn.getResponseCode() == HTTP_OK
		contextConn.getContentType().contains('application/json')
		def contextRespJson = JSON_PARSER.parseText(contextConn.inputStream.text).collect()
		contextRespJson.size() == 1
		contextRespJson[0] != null
		!contextRespJson[0].toString().isEmpty()
		def contextEntryId = contextRespJson[0]
		contextEntryId == entryId

		// fetch created entry
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')
		def storedMetadataUrl = entryMetadata[0]['value'].toString()

		// fetch entry metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		// metadata should be empty
		(entryMetaRespJson as Map).keySet().size() == 0
	}

	def "POST /{context-id}?entrytype=link with metadata in the body, should create a new link entry with local metadata"() {
		given:
		def params = [entrytype: 'link', resource: resourceUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'Cool entry')

		when:
		def entryId = createEntry(contextId, params, body)

		then:
		entryId.length() > 0

		// fetch created entry
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')
		def storedMetadataUrl = entryMetadata[0]['value'].toString()

		// fetch entry metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		(entryMetaRespJson as Map).keySet().size() == 1
		def metaResourceUrl = (entryMetaRespJson as Map).keySet()[0].toString()
		entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def dcTitles = entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles.size() == 1
		dcTitles[0]['type'] == 'literal'
		dcTitles[0]['value'] == 'Cool entry'
	}

	def "POST /{context-id}?entrytype=link should create a new link entry with encoded resource link"() {
		given:
		def params = [entrytype: 'link', resource: encodedUrl]

		when:
		def entryId = createEntry(contextId, params)

		then:
		entryId.length() > 0
		// fetch created entry
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null
		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK
		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == encodedUrl
	}

	def "POST /{context-id}?entrytype=reference should create a new reference entry with encoded resource and metadata links"() {
		given:
		def params = [entrytype: 'reference', resource: encodedUrl, 'cached-external-metadata': encodedUrl]

		when:
		def entryId = createEntry(contextId, params)

		then:
		entryId.length() > 0
		// fetch created entry
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null
		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_REFERENCE
		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == encodedUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] == null

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA] != null
		def entryExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA].collect()
		entryExtMetadata.size() == 1
		entryExtMetadata[0]['type'] == 'uri'
		entryExtMetadata[0]['value'] == encodedUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA] != null
		def entryCachedExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA].collect()
		entryCachedExtMetadata.size() == 1
		entryCachedExtMetadata[0]['type'] == 'uri'
		entryCachedExtMetadata[0]['value'] != null
		entryCachedExtMetadata[0]['value'].toString().contains('/store/' + contextId + '/cached-external-metadata/')
		def storedExternalMetadataUrl = entryCachedExtMetadata[0]['value'].toString()

		// fetch external metadata
		def entryExternalMetaConn = EntryStoreClient.getRequest(storedExternalMetadataUrl)
		entryExternalMetaConn.getResponseCode() == HTTP_OK
		entryExternalMetaConn.getContentType().contains('application/json')
		def entryExternalMetaRespJson = JSON_PARSER.parseText(entryExternalMetaConn.inputStream.text)
		(entryExternalMetaRespJson as Map).keySet().size() == 0
	}

	def "POST /{context-id}?entrytype=linkreference should create a new reference entry with encoded resource and metadata links"() {
		given:
		def params = [entrytype: 'linkreference', resource: encodedUrl, 'cached-external-metadata': encodedUrl]

		when:
		def entryId = createEntry(contextId, params)

		then:
		entryId.length() > 0
		// fetch created entry
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null
		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK_REFERENCE
		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == encodedUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')
		def storedMetadataUrl = entryMetadata[0]['value'].toString()

		// fetch local metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		(entryMetaRespJson as Map).keySet().size() == 0

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA] != null
		def entryExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA].collect()
		entryExtMetadata.size() == 1
		entryExtMetadata[0]['type'] == 'uri'
		entryExtMetadata[0]['value'] == encodedUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA] != null
		def entryCachedExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA].collect()
		entryCachedExtMetadata.size() == 1
		entryCachedExtMetadata[0]['type'] == 'uri'
		entryCachedExtMetadata[0]['value'] != null
		entryCachedExtMetadata[0]['value'].toString().contains('/store/' + contextId + '/cached-external-metadata/')
		def storedExternalMetadataUrl = entryCachedExtMetadata[0]['value'].toString()

		// fetch external metadata
		def entryExternalMetaConn = EntryStoreClient.getRequest(storedExternalMetadataUrl)
		entryExternalMetaConn.getResponseCode() == HTTP_OK
		entryExternalMetaConn.getContentType().contains('application/json')
		def entryExternalMetaRespJson = JSON_PARSER.parseText(entryExternalMetaConn.inputStream.text)
		(entryExternalMetaRespJson as Map).keySet().size() == 0
	}

	def "POST /{context-id}?entrytype=linkreference without metadata, should create a new link-reference entry with empty local metadata"() {
		given:
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [entrytype: 'linkreference', resource: resourceUrl, 'cached-external-metadata': metadataUrl]

		when:
		def entryId = createEntry(contextId, params)

		then:
		entryId.length() > 0

		// fetch created entry
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK_REFERENCE

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')
		def storedMetadataUrl = entryMetadata[0]['value'].toString()

		// fetch local metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		(entryMetaRespJson as Map).keySet().size() == 0

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA] != null
		def entryExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA].collect()
		entryExtMetadata.size() == 1
		entryExtMetadata[0]['type'] == 'uri'
		entryExtMetadata[0]['value'] == metadataUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA] != null
		def entryCachedExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA].collect()
		entryCachedExtMetadata.size() == 1
		entryCachedExtMetadata[0]['type'] == 'uri'
		entryCachedExtMetadata[0]['value'] != null
		entryCachedExtMetadata[0]['value'].toString().contains('/store/' + contextId + '/cached-external-metadata/')
		def storedExternalMetadataUrl = entryCachedExtMetadata[0]['value'].toString()

		// fetch external metadata
		def entryExternalMetaConn = EntryStoreClient.getRequest(storedExternalMetadataUrl)
		entryExternalMetaConn.getResponseCode() == HTTP_OK
		entryExternalMetaConn.getContentType().contains('application/json')
		def entryExternalMetaRespJson = JSON_PARSER.parseText(entryExternalMetaConn.inputStream.text)
		(entryExternalMetaRespJson as Map).keySet().size() == 0
	}

	def "POST /{context-id}?entrytype=linkreference with metadata, should create a new link-reference entry with local metadata"() {
		given:
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [entrytype: 'linkreference', resource: resourceUrl, 'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'Cool entry 2')

		when:
		def entryId = createEntry(contextId, params, body)

		then:
		entryId.length() > 0

		// fetch created entry
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK_REFERENCE

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')
		def storedMetadataUrl = entryMetadata[0]['value'].toString()

		// fetch local metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		(entryMetaRespJson as Map).keySet().size() == 1
		def metaResourceUrl = (entryMetaRespJson as Map).keySet()[0].toString()
		entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def dcTitles = entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles.size() == 1
		dcTitles[0]['type'] == 'literal'
		dcTitles[0]['value'] == 'Cool entry 2'

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA] != null
		def entryExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA].collect()
		entryExtMetadata.size() == 1
		entryExtMetadata[0]['type'] == 'uri'
		entryExtMetadata[0]['value'] == metadataUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA] != null
		def entryCachedExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA].collect()
		entryCachedExtMetadata.size() == 1
		entryCachedExtMetadata[0]['type'] == 'uri'
		entryCachedExtMetadata[0]['value'] != null
		entryCachedExtMetadata[0]['value'].toString().contains('/store/' + contextId + '/cached-external-metadata/')
		def storedExternalMetadataUrl = entryCachedExtMetadata[0]['value'].toString()

		// fetch external metadata
		def entryExternalMetaConn = EntryStoreClient.getRequest(storedExternalMetadataUrl)
		entryExternalMetaConn.getResponseCode() == HTTP_OK
		entryExternalMetaConn.getContentType().contains('application/json')
		def entryExternalMetaRespJson = JSON_PARSER.parseText(entryExternalMetaConn.inputStream.text)
		(entryExternalMetaRespJson as Map).keySet().size() == 0
	}

	def "POST /{context-id}?entrytype=reference without metadata, should create a new reference entry without local metadata"() {
		given:
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [entrytype: 'reference', resource: resourceUrl, 'cached-external-metadata': metadataUrl]

		when:
		def entryId = createEntry(contextId, params)

		then:
		entryId.length() > 0

		// fetch created entry
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_REFERENCE

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] == null

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA] != null
		def entryExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA].collect()
		entryExtMetadata.size() == 1
		entryExtMetadata[0]['type'] == 'uri'
		entryExtMetadata[0]['value'] == metadataUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA] != null
		def entryCachedExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA].collect()
		entryCachedExtMetadata.size() == 1
		entryCachedExtMetadata[0]['type'] == 'uri'
		entryCachedExtMetadata[0]['value'] != null
		entryCachedExtMetadata[0]['value'].toString().contains('/store/' + contextId + '/cached-external-metadata/')
		def storedExternalMetadataUrl = entryCachedExtMetadata[0]['value'].toString()

		// fetch external metadata
		def entryExternalMetaConn = EntryStoreClient.getRequest(storedExternalMetadataUrl)
		entryExternalMetaConn.getResponseCode() == HTTP_OK
		entryExternalMetaConn.getContentType().contains('application/json')
		def entryExternalMetaRespJson = JSON_PARSER.parseText(entryExternalMetaConn.inputStream.text)
		(entryExternalMetaRespJson as Map).keySet().size() == 0
	}

	def "POST /{context-id}?entrytype=reference with malformed JSON in cached-external-metadata field should create the entry with empty cached metadata"() {
		given:
		// A syntactically unparseable 'cached-external-metadata' value makes
		// EntryService.setCachedMetadataGraph's `new org.json.JSONObject(...)` throw
		// org.json.JSONException, which is caught-and-logged — the reference entry is still created,
		// with an empty cached external metadata graph. Guards against a future revert of the catch
		// to jakarta.json.JsonException (never thrown there), which would turn this request into a
		// 500 (ENTRYSTORE-1068).
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [entrytype: 'reference', resource: resourceUrl, 'cached-external-metadata': metadataUrl]
		def body = JsonOutput.toJson(['cached-external-metadata': '{not-json'])

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), body)

		then: 'the entry is created (201), not rejected with a 500'
		connection.getResponseCode() == HTTP_CREATED
		connection.getContentType().contains('application/json')
		def entryId = JSON_PARSER.parseText(connection.inputStream.text)['entryId'].toString()
		entryId.length() > 0

		and: 'the malformed cached metadata was silently dropped — the cached external metadata graph is empty'
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId + '?includeAll')
		entryConn.getResponseCode() == HTTP_OK
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['cached-external-metadata'] != null
		entryRespJson['cached-external-metadata'] as Map == [:]
	}

	def "POST /{context-id}?entrytype=reference with metadata, should create a new reference entry *without* local metadata"() {
		given:
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [entrytype: 'reference', resource: resourceUrl, 'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'Cool entry 3')

		when:
		def entryId = createEntry(contextId, params, body)

		then:
		entryId.length() > 0

		// fetch created entry
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_REFERENCE

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] == null

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA] != null
		def entryExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA].collect()
		entryExtMetadata.size() == 1
		entryExtMetadata[0]['type'] == 'uri'
		entryExtMetadata[0]['value'] == metadataUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA] != null
		def entryCachedExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA].collect()
		entryCachedExtMetadata.size() == 1
		entryCachedExtMetadata[0]['type'] == 'uri'
		entryCachedExtMetadata[0]['value'] != null
		entryCachedExtMetadata[0]['value'].toString().contains('/store/' + contextId + '/cached-external-metadata/')
		def storedExternalMetadataUrl = entryCachedExtMetadata[0]['value'].toString()

		// fetch external metadata
		def entryExternalMetaConn = EntryStoreClient.getRequest(storedExternalMetadataUrl)
		entryExternalMetaConn.getResponseCode() == HTTP_OK
		entryExternalMetaConn.getContentType().contains('application/json')
		def entryExternalMetaRespJson = JSON_PARSER.parseText(entryExternalMetaConn.inputStream.text)
		(entryExternalMetaRespJson as Map).keySet().size() == 0
	}

	def "POST /{context-id}?entrytype=link&id=x should create a new link entry with specific id"() {
		given:
		def requestedEntryId = 'myEntryId'
		def params = [entrytype: 'link', resource: resourceUrl, id: requestedEntryId]

		when:
		def entryId = createEntry(contextId, params)

		then:
		entryId.length() > 0
		entryId == requestedEntryId

		// fetch created entry
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl
	}

	def "POST /{context-id}?entrytype=link&id=x should not create a new entry if entry with such id already exists"() {
		given:
		def entryId = 'myEntryId'
		def params = [entrytype: 'link', resource: resourceUrl, id: entryId]
		getOrCreateEntry(contextId, params)

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params))

		then:
		connection.getResponseCode() == HTTP_CONFLICT
		connection.getContentType().contains('application/json')
		def responseJson = JSON_PARSER.parseText(connection.errorStream.text)
		responseJson['error'] != null
		responseJson['error'].toString().contains('Entry with provided ID already exists')
		responseJson['status'] != null
		responseJson['timestamp'] != null
	}

	def "POST /{context-id}?entrytype=linkreference&id=x with its own metadata as external metadata should respond with Bad Request"() {
		given:
		def requestedEntryId = 'selfReferencingLinkReference'
		def ownMetadataUrl = EntryStoreClient.baseUrl + '/' + contextId + '/metadata/' + requestedEntryId
		def params = [entrytype: 'linkreference', resource: resourceUrl, 'cached-external-metadata': ownMetadataUrl, id: requestedEntryId]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params))

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		def responseJson = JSON_PARSER.parseText(connection.errorStream.text)
		responseJson['error'].toString().contains('must not refer to entry')
		EntryStoreClient.getRequest('/' + contextId + '/entry/' + requestedEntryId).getResponseCode() == HTTP_NOT_FOUND
	}

	def "POST /{context-id}?entrytype=linkreference&id=x with the repository base URL as external metadata should respond with Bad Request"() {
		given:
		def requestedEntryId = 'baseUrlLinkReference'
		def params = [entrytype: 'linkreference', resource: resourceUrl, 'cached-external-metadata': EntryStoreClient.baseUrl + '/', id: requestedEntryId]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params))

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(connection.errorStream.text)['error'].toString().contains('does not denote an entry')
		EntryStoreClient.getRequest('/' + contextId + '/entry/' + requestedEntryId).getResponseCode() == HTTP_NOT_FOUND
	}

	def "POST /{context-id}?entrytype=linkreference with the repository base URL followed by query parameters as external metadata should create the entry with empty cached external metadata"() {
		given:
		// Accepted in 5.x as well: such a URI does not denote an entry, so its metadata is an empty graph
		def searchUrl = EntryStoreClient.baseUrl + '/search?type=solr&query=title:x'
		def params = [entrytype: 'linkreference', resource: resourceUrl, 'cached-external-metadata': searchUrl]

		when:
		def entryId = createEntry(contextId, params)

		then:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_OK
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		def entryExtMetadata = JSON_PARSER.parseText(entryConn.inputStream.text)['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA].collect()
		entryExtMetadata.size() == 1
		entryExtMetadata[0]['value'] == searchUrl
		def cachedMetadataConn = EntryStoreClient.getRequest('/' + contextId + '/cached-external-metadata/' + entryId)
		cachedMetadataConn.getResponseCode() == HTTP_OK
		(JSON_PARSER.parseText(cachedMetadataConn.inputStream.text) as Map).isEmpty()
	}

	def "POST /{context-id}?entrytype=linkreference&id=x with an entry graph that sets its own metadata as external metadata should respond with Bad Request and create nothing"() {
		given:
		def requestedEntryId = 'selfReferencingEntryGraph'
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + requestedEntryId
		def ownMetadataUrl = EntryStoreClient.baseUrl + '/' + contextId + '/metadata/' + requestedEntryId
		def params = [entrytype: 'linkreference', resource: resourceUrl, 'cached-external-metadata': 'https://bbc.co.uk/metadata', id: requestedEntryId]
		def body = [info: [(entryUri): [(NameSpaceConst.TERM_EXTERNAL_METADATA): [[type: 'uri', value: ownMetadataUrl]]]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), JsonOutput.toJson(body))

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(connection.errorStream.text)['error'].toString().contains('must not refer to entry')
		EntryStoreClient.getRequest('/' + contextId + '/entry/' + requestedEntryId).getResponseCode() == HTTP_NOT_FOUND
	}

	def "POST /{context-id}?entrytype=linkreference&id=x with an entry graph that sets its own metadata as external metadata via _newId should respond with Bad Request and create nothing"() {
		given:
		def requestedEntryId = 'selfReferencingEntryGraphViaNewId'
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/_newId'
		def ownMetadataUrl = EntryStoreClient.baseUrl + '/' + contextId + '/metadata/_newId'
		def params = [entrytype: 'linkreference', resource: resourceUrl, 'cached-external-metadata': 'https://bbc.co.uk/metadata', id: requestedEntryId]
		def body = [info: [(entryUri): [(NameSpaceConst.TERM_EXTERNAL_METADATA): [[type: 'uri', value: ownMetadataUrl]]]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), JsonOutput.toJson(body))

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(connection.errorStream.text)['error'].toString().contains('must not refer to entry')
		EntryStoreClient.getRequest('/' + contextId + '/entry/' + requestedEntryId).getResponseCode() == HTTP_NOT_FOUND
	}

	def "POST /{context-id}?entrytype=linkreference with an entry graph that sets its own metadata as external metadata via _newId should respond with Bad Request and create nothing"() {
		given:
		// The entry would be added to this list if it were created, which shows whether it was
		def listId = createEntry(contextId, [graphtype: 'list'])
		def listUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + listId
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/_newId'
		def ownMetadataUrl = EntryStoreClient.baseUrl + '/' + contextId + '/metadata/_newId'
		def params = [entrytype: 'linkreference', resource: resourceUrl, 'cached-external-metadata': 'https://bbc.co.uk/metadata', list: listUri]
		def body = [info: [(entryUri): [(NameSpaceConst.TERM_EXTERNAL_METADATA): [[type: 'uri', value: ownMetadataUrl]]]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), JsonOutput.toJson(body))

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(connection.errorStream.text)['error'].toString().contains('must not refer to entry')
		def listConn = EntryStoreClient.getRequest('/' + contextId + '/resource/' + listId)
		listConn.getResponseCode() == HTTP_OK
		JSON_PARSER.parseText(listConn.inputStream.text) == []
	}

	def "PUT /{context-id}/entry/{entry-id} changing the external metadata of a linkreference to its own metadata should respond with Bad Request"() {
		given:
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [entrytype: 'linkreference', resource: resourceUrl, 'cached-external-metadata': metadataUrl]
		def entryId = createEntry(contextId, params)
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		def ownMetadataUrl = EntryStoreClient.baseUrl + '/' + contextId + '/metadata/' + entryId
		def putBody = """
@prefix es: <http://entrystore.org/terms/> .

<${entryUri}> a es:LinkReference;
  es:resource <${resourceUrl}>;
  es:externalMetadata <${ownMetadataUrl}> .
"""

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + contextId + '/entry/' + entryId, putBody, 'admin', 'text/turtle')

		then:
		editEntryConn.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(editEntryConn.errorStream.text)['error'].toString().contains('must not refer to entry')

		def getEntryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		getEntryConn.getResponseCode() == HTTP_OK
		def entryRespJson = JSON_PARSER.parseText(getEntryConn.inputStream.text)
		def externalMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA].collect()
		externalMetadata.size() == 1
		externalMetadata[0]['value'] == metadataUrl
	}

	def "PUT /{context-id}/entry/{entry-id} changing the resource and external metadata of a linkreference should apply both"() {
		given:
		def params = [entrytype: 'linkreference', resource: resourceUrl, 'cached-external-metadata': 'https://bbc.co.uk/metadata']
		def entryId = createEntry(contextId, params)
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		def newResourceUrl = 'https://bbc.co.uk/v2'
		def newMetadataUrl = 'https://bbc.co.uk/v2/metadata'
		def putBody = """
@prefix es: <http://entrystore.org/terms/> .

<${entryUri}> a es:LinkReference;
  es:resource <${newResourceUrl}>;
  es:externalMetadata <${newMetadataUrl}> .
"""

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + contextId + '/entry/' + entryId, putBody, 'admin', 'text/turtle')

		then:
		editEntryConn.getResponseCode() == HTTP_NO_CONTENT

		def getEntryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		getEntryConn.getResponseCode() == HTTP_OK
		def entryInfo = JSON_PARSER.parseText(getEntryConn.inputStream.text)['info'][entryUri]
		entryInfo[NameSpaceConst.TERM_RESOURCE].collect { it['value'] } == [newResourceUrl]
		entryInfo[NameSpaceConst.TERM_EXTERNAL_METADATA].collect { it['value'] } == [newMetadataUrl]
	}

	def "PUT /{context-id}/entry/{entry-id} setting external metadata for a link should respond with Bad Request and leave the entry unchanged"() {
		given:
		def entryId = createEntry(contextId, [entrytype: 'link', resource: resourceUrl])
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		def putBody = """
@prefix es: <http://entrystore.org/terms/> .

<${entryUri}> a es:Link;
  es:resource <https://bbc.co.uk/v2>;
  es:externalMetadata <https://bbc.co.uk/metadata> .
"""

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + contextId + '/entry/' + entryId, putBody, 'admin', 'text/turtle')

		then:
		editEntryConn.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(editEntryConn.errorStream.text)['error'].toString().contains('has no external metadata URI')

		def getEntryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		getEntryConn.getResponseCode() == HTTP_OK
		def entryInfo = JSON_PARSER.parseText(getEntryConn.inputStream.text)['info'][entryUri]
		entryInfo[NameSpaceConst.TERM_RESOURCE].collect { it['value'] } == [resourceUrl]
		entryInfo[NameSpaceConst.TERM_EXTERNAL_METADATA] == null
	}

	def "POST /{context-id}?entrytype=link&id=x with an entry graph that sets external metadata should respond with Bad Request and create nothing"() {
		given:
		def requestedEntryId = 'linkWithExternalMetadata'
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + requestedEntryId
		def params = [entrytype: 'link', resource: resourceUrl, id: requestedEntryId]
		def body = [info: [(entryUri): [(NameSpaceConst.TERM_EXTERNAL_METADATA): [[type: 'uri', value: 'https://bbc.co.uk/metadata']]]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), JsonOutput.toJson(body))

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(connection.errorStream.text)['error'].toString().contains('has no external metadata URI')
		EntryStoreClient.getRequest('/' + contextId + '/entry/' + requestedEntryId).getResponseCode() == HTTP_NOT_FOUND
	}

	def "POST /{context-id}?entrytype=link&id=x with an invalid IRI in the metadata should respond with Bad Request and create nothing"() {
		given:
		def requestedEntryId = 'linkWithInvalidIriInMetadata'
		def resourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def params = [entrytype: 'link', resource: resourceUrl, id: requestedEntryId]
		def body = [metadata: [(resourceIri): [(NameSpaceConst.DC_TERM_SUBJECT): [[type: 'uri', value: 'http://example.com/invalid uri']]]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), JsonOutput.toJson(body))

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(connection.errorStream.text)['error'].toString().contains('Cannot create an entry with provided JSON/RDF')
		EntryStoreClient.getRequest('/' + contextId + '/entry/' + requestedEntryId).getResponseCode() == HTTP_NOT_FOUND
	}

	def "POST /{context-id}?entrytype=linkreference&id=x with an invalid IRI in the metadata should respond with Bad Request and create nothing"() {
		given:
		def requestedEntryId = 'linkReferenceWithInvalidIriInMetadata'
		def resourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def params = [entrytype: 'linkreference', resource: resourceUrl, 'cached-external-metadata': 'https://bbc.co.uk/metadata', id: requestedEntryId]
		def body = [metadata: [(resourceIri): [(NameSpaceConst.DC_TERM_SUBJECT): [[type: 'uri', value: 'http://example.com/invalid uri']]]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), JsonOutput.toJson(body))

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(connection.errorStream.text)['error'].toString().contains('Cannot create an entry with provided JSON/RDF')
		EntryStoreClient.getRequest('/' + contextId + '/entry/' + requestedEntryId).getResponseCode() == HTTP_NOT_FOUND
	}

	def "POST /{context-id}?entrytype=link&list=y as USER with write ACL with metadata that is invalid only with the generated entry ID should respond with Bad Request and leave neither the entry nor the list child"() {
		given:
		// %_newId passes the check before creation (stand-in 10) but not with a one-digit generated ID, so the
		// entry is created and removed again, by a user who writes to the context without owning it
		def writerContextId = 'rollback-writer-ctx'
		getOrCreateContext([contextId: writerContextId])
		def userResourceUri = EntryStoreClient.createdEsUsers['user']['resourceUri']
		def contextEntryUri = EntryStoreClient.baseUrl + '/_contexts/entry/' + writerContextId
		def aclBody = JsonOutput.toJson([(contextEntryUri): [(NameSpaceConst.TERM_WRITE): [[type: 'uri', value: userResourceUri]]]])
		assert EntryStoreClient.putRequest('/_contexts/entry/' + writerContextId, aclBody, 'admin').getResponseCode() == HTTP_NO_CONTENT
		def listId = createEntry(writerContextId, [graphtype: 'list'])
		def listUri = EntryStoreClient.baseUrl + '/' + writerContextId + '/entry/' + listId
		def generatedEntryId = (listId as long) + 1
		assert generatedEntryId < 10
		def params = [entrytype: 'link', resource: resourceUrl, list: listUri]
		def body = [metadata: [(resourceUrl): [(NameSpaceConst.DC_TERM_SUBJECT): [[type: 'uri', value: 'http://example.com/%_newId/']]]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + writerContextId + convertMapToQueryParams(params), JsonOutput.toJson(body), 'user')

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(connection.errorStream.text)['error'].toString().contains('Cannot create an entry with provided JSON/RDF')
		EntryStoreClient.getRequest('/' + writerContextId + '/entry/' + generatedEntryId).getResponseCode() == HTTP_NOT_FOUND
		def listConn = EntryStoreClient.getRequest('/' + writerContextId + '/resource/' + listId)
		listConn.getResponseCode() == HTTP_OK
		JSON_PARSER.parseText(listConn.inputStream.text) == []

		and: 'the entry was created and removed again, not rejected before creation'
		createEntry(writerContextId, [entrytype: 'link', resource: resourceUrl]) as long == generatedEntryId + 1
	}

	def "POST /{context-id}?list={list of another context} as USER with write access to that list only should respond with Forbidden and leave the list unchanged"() {
		given:
		// ENTRYSTORE-1112: a list just created is in the in-memory cache, which let it lend its write access to a
		// context the user cannot write
		def targetContextId = 'foreign-list-target'
		def listContextId = 'foreign-list-owner'
		getOrCreateContext([contextId: targetContextId])
		getOrCreateContext([contextId: listContextId])
		def listId = createEntry(listContextId, [graphtype: 'list'])
		def listResourceUri = EntryStoreClient.baseUrl + '/' + listContextId + '/resource/' + listId
		def userResourceUri = EntryStoreClient.createdEsUsers['user']['resourceUri']
		def aclBody = JsonOutput.toJson([(listResourceUri): [
				(NameSpaceConst.TERM_WRITE): [[type: 'uri', value: userResourceUri]]
		]])
		def aclConn = EntryStoreClient.putRequest('/' + listContextId + '/entry/' + listId, aclBody, 'admin')
		assert aclConn.getResponseCode() == HTTP_NO_CONTENT
		def params = [entrytype: 'link', resource: resourceUrl, list: listResourceUri]
		// the grant is real: the list takes an entry of its own context from the user
		def ownContextConn = EntryStoreClient.postRequest('/' + listContextId + convertMapToQueryParams(params), '',
			'user')
		assert ownContextConn.getResponseCode() == HTTP_CREATED

		when:
		def connection = EntryStoreClient.postRequest('/' + targetContextId + convertMapToQueryParams(params), '',
			'user')

		then:
		connection.getResponseCode() == HTTP_FORBIDDEN
		def listConn = EntryStoreClient.getRequest('/' + listContextId + '/resource/' + listId)
		listConn.getResponseCode() == HTTP_OK
		(JSON_PARSER.parseText(listConn.inputStream.text) as List).size() == 1
	}

	def "POST /{context-id}?list={list of another context} as owner should respond with Bad Request and leave the list unchanged"() {
		given:
		def targetContextId = 'foreign-list-target'
		def listContextId = 'foreign-list-owner'
		getOrCreateContext([contextId: targetContextId])
		getOrCreateContext([contextId: listContextId])
		def listId = createEntry(listContextId, [graphtype: 'list'])
		def listResourceUri = EntryStoreClient.baseUrl + '/' + listContextId + '/resource/' + listId
		def previousEntryId = createEntry(targetContextId, [entrytype: 'link', resource: resourceUrl]) as long
		def params = [entrytype: 'link', resource: resourceUrl, list: listResourceUri]

		when:
		def connection = EntryStoreClient.postRequest('/' + targetContextId + convertMapToQueryParams(params), '')

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(connection.errorStream.text)['error'].toString().contains('No entry found for list URI')
		def listConn = EntryStoreClient.getRequest('/' + listContextId + '/resource/' + listId)
		listConn.getResponseCode() == HTTP_OK
		JSON_PARSER.parseText(listConn.inputStream.text) == []

		and: 'no entry was created in the context'
		createEntry(targetContextId, [entrytype: 'link', resource: resourceUrl]) as long == previousEntryId + 1
	}

	def "POST /{context-id}?template={entry of another context} should not copy the template's metadata"() {
		given:
		// ENTRYSTORE-1112: a template just created is in the in-memory cache, which let another context's metadata
		// be copied into the new entry
		def targetContextId = 'foreign-list-target'
		def templateContextId = 'foreign-list-owner'
		getOrCreateContext([contextId: targetContextId])
		getOrCreateContext([contextId: templateContextId])
		def templateCreator = 'Cross-context template creator'
		def templateBody = [metadata: [(EntryStoreClient.baseUrl + '/' + templateContextId + '/resource/_newId'): [
				(NameSpaceConst.DC_TERM_CREATOR): [[type: 'literal', value: templateCreator]]
		]]]
		def templateEntryId = createEntry(templateContextId, [entrytype: 'link', resource: resourceUrl], templateBody)
		def params = [entrytype: 'link', resource: resourceUrl,
					  template : EntryStoreClient.baseUrl + '/' + templateContextId + '/entry/' + templateEntryId]
		def body = [metadata: [(EntryStoreClient.baseUrl + '/' + targetContextId + '/resource/_newId'): [
				(NameSpaceConst.DC_TERM_TITLE): [[type: 'literal', value: 'Own title']]
		]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + targetContextId + convertMapToQueryParams(params),
			JsonOutput.toJson(body))

		then:
		connection.getResponseCode() == HTTP_CREATED
		def entryId = JSON_PARSER.parseText(connection.inputStream.text)['entryId']
		def metadataConn = EntryStoreClient.getRequest('/' + targetContextId + '/metadata/' + entryId)
		metadataConn.getResponseCode() == HTTP_OK
		def metadata = metadataConn.inputStream.text
		metadata.contains('Own title')
		!metadata.contains(templateCreator)
	}

	def "POST /{context-id}?entrytype=link with an invalid IRI in the metadata should respond with Bad Request and not take an entry ID"() {
		given:
		def params = [entrytype: 'link', resource: resourceUrl]
		def previousEntryId = createEntry(contextId, params) as long
		def resourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = [metadata: [(resourceIri): [(NameSpaceConst.DC_TERM_SUBJECT): [[type: 'uri', value: 'http://example.com/invalid uri']]]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), JsonOutput.toJson(body))

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(connection.errorStream.text)['error'].toString().contains('Cannot create an entry with provided JSON/RDF')
		createEntry(contextId, params) as long == previousEntryId + 1
	}

	def "POST /{context-id} for a local entry with an invalid IRI in the metadata should respond with Bad Request and not take an entry ID"() {
		given:
		def previousEntryId = createEntry(contextId, [:]) as long
		def resourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = [metadata: [(resourceIri): [(NameSpaceConst.DC_TERM_SUBJECT): [[type: 'uri', value: 'http://example.com/invalid uri']]]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId, JsonOutput.toJson(body))

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(connection.errorStream.text)['error'].toString().contains('Cannot create an entry with provided JSON/RDF')
		createEntry(contextId, [:]) as long == previousEntryId + 1
	}

	def "POST /{context-id}?entrytype=reference with an invalid IRI in the metadata should create the entry, as a reference has no local metadata"() {
		given:
		def resourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def params = [entrytype: 'reference', resource: resourceUrl, 'cached-external-metadata': 'https://bbc.co.uk/metadata']
		def body = [metadata: [(resourceIri): [(NameSpaceConst.DC_TERM_SUBJECT): [[type: 'uri', value: 'http://example.com/invalid uri']]]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), JsonOutput.toJson(body))

		then:
		connection.getResponseCode() == HTTP_CREATED
	}

	def "POST /{context-id}?entrytype=link&id=x with metadata that is valid only with the requested entry ID should create the entry"() {
		given:
		def requestedEntryId = 'a'
		def params = [entrytype: 'link', resource: resourceUrl, id: requestedEntryId]
		def body = [metadata: [(resourceUrl): [(NameSpaceConst.DC_TERM_SUBJECT): [[type: 'uri', value: 'http://[::fff_newId]/']]]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), JsonOutput.toJson(body))

		then:
		connection.getResponseCode() == HTTP_CREATED
		def metadataConn = EntryStoreClient.getRequest('/' + contextId + '/metadata/' + requestedEntryId)
		metadataConn.getResponseCode() == HTTP_OK
		JSON_PARSER.parseText(metadataConn.inputStream.text)[resourceUrl][NameSpaceConst.DC_TERM_SUBJECT][0]['value'] == 'http://[::fffa]/'
	}

	def "POST /{context-id}?entrytype=reference&id=x with an invalid IRI in the cached external metadata should respond with Bad Request and create nothing"() {
		given:
		def requestedEntryId = 'referenceWithInvalidIriInCachedMetadata'
		def params = [entrytype: 'reference', resource: resourceUrl, 'cached-external-metadata': 'https://bbc.co.uk/metadata', id: requestedEntryId]
		def body = ['cached-external-metadata': [(resourceUrl): [(NameSpaceConst.DC_TERM_SUBJECT): [[type: 'uri', value: 'http://example.com/invalid uri']]]]]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), JsonOutput.toJson(body))

		then:
		connection.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(connection.errorStream.text)['error'].toString().contains('Cannot create an entry with provided JSON/RDF')
		EntryStoreClient.getRequest('/' + contextId + '/entry/' + requestedEntryId).getResponseCode() == HTTP_NOT_FOUND
	}

	def "PUT /{context-id}/entry/{entry-id} changing the resource of a reference to a local entry with metadata should apply it and leave the referenced metadata unchanged"() {
		given:
		def targetResourceUrl = 'https://bbc.co.uk/local-target'
		def title = [(NameSpaceConst.DC_TERM_TITLE): [[type: 'literal', value: 'Local target']]]
		def targetId = createEntry(contextId, [entrytype: 'link', resource: targetResourceUrl], [metadata: [(targetResourceUrl): title]])
		def targetMetadataUrl = EntryStoreClient.baseUrl + '/' + contextId + '/metadata/' + targetId
		def entryId = createEntry(contextId, [entrytype: 'reference', resource: targetResourceUrl, 'cached-external-metadata': targetMetadataUrl])
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		def newResourceUrl = 'https://bbc.co.uk/local-target/v2'
		def putBody = """
@prefix es: <http://entrystore.org/terms/> .

<${entryUri}> a es:Reference;
  es:resource <${newResourceUrl}>;
  es:externalMetadata <${targetMetadataUrl}> .
"""

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + contextId + '/entry/' + entryId, putBody, 'admin', 'text/turtle')

		then:
		editEntryConn.getResponseCode() == HTTP_NO_CONTENT

		def getEntryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		getEntryConn.getResponseCode() == HTTP_OK
		def entryInfo = JSON_PARSER.parseText(getEntryConn.inputStream.text)['info'][entryUri]
		entryInfo[NameSpaceConst.TERM_RESOURCE].collect { it['value'] } == [newResourceUrl]

		def targetMetadataConn = EntryStoreClient.getRequest(targetMetadataUrl)
		targetMetadataConn.getResponseCode() == HTTP_OK
		JSON_PARSER.parseText(targetMetadataConn.inputStream.text) == [(targetResourceUrl): title]
	}

	def "POST /{context-id}?entrytype=link should not create a new entry if context does not exist"() {
		given:
		def params = [entrytype: 'link', resource: resourceUrl]

		when:
		def connection = EntryStoreClient.postRequest('/some-non-existing-context-id' + convertMapToQueryParams(params))

		then:
		connection.getResponseCode() == HTTP_NOT_FOUND
		connection.getContentType().contains('application/json')
		def responseJson = JSON_PARSER.parseText(connection.errorStream.text)
		responseJson['error'] != null
		responseJson['error'].toString().contains('Context with id \'some-non-existing-context-id\' does not exist')
		responseJson['status'] != null
		responseJson['timestamp'] != null
	}

	def "POST /{context-id}?entrytype=link as guest should respond with Unauthorized 401"() {
		given:
		getOrCreateContext([contextId: contextId])
		def params = [entrytype: 'link', resource: resourceUrl]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), '', '')

		then:
		connection.getResponseCode() == HTTP_UNAUTHORIZED
		JSON_PARSER.parseText(connection.errorStream.text)['error'] == 'Not authorized'
	}

	def "POST /{context-id}?entrytype=link as non-admin user should respond with Forbidden"() {
		given:
		getOrCreateContext([contextId: contextId])
		def params = [entrytype: 'link', resource: resourceUrl]

		when:
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), '', 'user')

		then:
		connection.getResponseCode() == HTTP_FORBIDDEN
	}

	def "POST /{context-id}?entrytype=link as authenticated USER with write ACL should create the entry"() {
		given:
		// Pins the positive side of @PreAuthorize("hasAnyRole('USER','ADMIN')") on ContextController.createEntry:
		// a non-admin authenticated user with write access must be able to create entries.
		// Tightening the @PreAuthorize to hasRole('ADMIN') would lock out every regular user and fail this test.
		def preauthContextId = 'preauth-positive-ctx'
		getOrCreateContext([contextId: preauthContextId])
		// Grant es:write on the context entry to the standard 'user' fixture (non-admin USER role).
		def userResourceUri = EntryStoreClient.createdEsUsers['user']['resourceUri']
		def contextEntryUri = EntryStoreClient.baseUrl + '/_contexts/entry/' + preauthContextId
		def aclBody = JsonOutput.toJson([(contextEntryUri): [
				(NameSpaceConst.TERM_WRITE): [[type: 'uri', value: userResourceUri]]
		]])
		def aclConn = EntryStoreClient.putRequest('/_contexts/entry/' + preauthContextId, aclBody, 'admin')
		assert aclConn.getResponseCode() == HTTP_NO_CONTENT
		def params = [entrytype: 'link', resource: resourceUrl]

		when:
		def connection = EntryStoreClient.postRequest('/' + preauthContextId + convertMapToQueryParams(params),
				'', 'user')

		then:
		connection.getResponseCode() == HTTP_CREATED
		connection.getContentType().contains('application/json')
		def responseJson = JSON_PARSER.parseText(connection.inputStream.text)
		responseJson['entryId'] != null
		def createdEntryId = responseJson['entryId'].toString()
		createdEntryId.length() > 0

		// Round-trip: confirm the entry was actually persisted, not just that a 201 was returned.
		// Without this a regression returning a hallucinated 201 (e.g. a controller refactor that
		// short-circuits before delegating to the service) would still pass the test.
		def getConn = EntryStoreClient.getRequest('/' + preauthContextId + '/entry/' + createdEntryId, 'user')
		getConn.getResponseCode() == HTTP_OK
		def getJson = JSON_PARSER.parseText(getConn.inputStream.text)
		getJson['entryId'] == createdEntryId
		// Also pin that the POSTed `resource` parameter was preserved — a refactor that silently
		// drops it would still return 201 with a valid entryId and pass the entryId check alone.
		def entryUri = EntryStoreClient.baseUrl + '/' + preauthContextId + '/entry/' + createdEntryId
		def entryResources = getJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['value'] == resourceUrl
	}

	def "POST /{context-id}?entrytype=link&template=templateEntry with metadata in the body, should create a new link entry with local metadata combined with MD from template entry"() {
		given:
		def templateEntryParams = [entrytype: 'link', resource: resourceUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def templateEntryBody = [metadata: [(newResourceIri): [
			(NameSpaceConst.DC_TERM_TITLE)  : [[
												   type : 'literal',
												   value: 'Template Entry Title'
											   ]],
			(NameSpaceConst.RDF_TYPE)       : [[
												   type : 'uri',
												   value: NameSpaceConst.NS_DCAT_DATASET
											   ]],
			(NameSpaceConst.DC_TERM_CREATOR): [[
												   type : 'literal',
												   value: 'Template Entry Creator'
											   ]]
		]]]
		def templateEntryId = createEntry(contextId, templateEntryParams, templateEntryBody)
		assert templateEntryId.length() > 0

		def params = [entrytype: 'link',
					  resource : resourceUrl,
					  template : EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + templateEntryId]
		def body = [metadata: [(newResourceIri): [
			(NameSpaceConst.DC_TERM_TITLE)    : [[
													 type : 'literal',
													 value: 'New Entry Title' // should not get overridden
												 ]],
			(NameSpaceConst.RDF_TYPE)         : [[
													 type : 'uri',
													 value: NameSpaceConst.TERM_NAMED_RESOURCE  // should get overridden
												 ]],
			(NameSpaceConst.DC_TERM_PUBLISHER): [[
													 type : 'literal',
													 value: 'New Entry Publisher' // should not get overridden
												 ]]
		]]]

		when:
		def entryId = createEntry(contextId, params, body)

		then:
		entryId.length() > 0

		// fetch created entry
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')
		def storedMetadataUrl = entryMetadata[0]['value'].toString()

		// fetch entry metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		def metadataKeys = (entryMetaRespJson as Map).keySet()
		metadataKeys.size() == 2

		def templateEntryResourceUri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/' + templateEntryId
		(entryMetaRespJson[templateEntryResourceUri] as Map).keySet().size() == 2 // only 2 metadata should be copied from Other entry - without dc:title
		entryMetaRespJson[templateEntryResourceUri][NameSpaceConst.DC_TERM_TITLE] == null
		entryMetaRespJson[templateEntryResourceUri][NameSpaceConst.DC_TERM_CREATOR] != null
		def dcCreators = entryMetaRespJson[templateEntryResourceUri][NameSpaceConst.DC_TERM_CREATOR].collect()
		dcCreators.size() == 1
		dcCreators[0]['type'] == 'literal'
		dcCreators[0]['value'] == 'Template Entry Creator'
		entryMetaRespJson[templateEntryResourceUri][NameSpaceConst.RDF_TYPE] != null
		def rdfTypes = entryMetaRespJson[templateEntryResourceUri][NameSpaceConst.RDF_TYPE].collect()
		rdfTypes.size() == 1
		rdfTypes[0]['type'] == 'uri'
		rdfTypes[0]['value'] == NameSpaceConst.NS_DCAT_DATASET

		def newEntryResourceUri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/' + entryId
		(entryMetaRespJson[newEntryResourceUri] as Map).keySet().size() == 3 // All 3 metadata should be copied from New entry
		entryMetaRespJson[newEntryResourceUri][NameSpaceConst.DC_TERM_TITLE] != null
		def dcTitles = entryMetaRespJson[newEntryResourceUri][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles.size() == 1
		dcTitles[0]['type'] == 'literal'
		dcTitles[0]['value'] == 'New Entry Title'
		entryMetaRespJson[newEntryResourceUri][NameSpaceConst.DC_TERM_CREATOR] == null
		entryMetaRespJson[newEntryResourceUri][NameSpaceConst.DC_TERM_PUBLISHER] != null
		def dcPublishers = entryMetaRespJson[newEntryResourceUri][NameSpaceConst.DC_TERM_PUBLISHER].collect()
		dcPublishers.size() == 1
		dcPublishers[0]['type'] == 'literal'
		dcPublishers[0]['value'] == 'New Entry Publisher'
		entryMetaRespJson[newEntryResourceUri][NameSpaceConst.RDF_TYPE] != null
		def rdf2Types = entryMetaRespJson[newEntryResourceUri][NameSpaceConst.RDF_TYPE].collect()
		rdf2Types.size() == 1
		rdf2Types[0]['type'] == 'uri'
		rdf2Types[0]['value'] == NameSpaceConst.TERM_NAMED_RESOURCE
	}

	def "GET /{context-id}/entry/{entry-id} as guest in application/json format, should return information about the entry in json format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, '', 'application/json')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		// verify includeAll extra keys are not present
		entryRespJson['metadata'] == null
		entryRespJson['rights'] == null
		entryRespJson['relations'] == null
	}

	def "GET /{context-id}/entry/{entry-id}?includeAll as guest in application/json format, should not return extra information about the entry in json format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId + '?includeAll', '', 'application/json')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		// verify the extra keys does not contain any data
		entryRespJson['metadata'] == null
		entryRespJson['rights'] != null
		entryRespJson['rights'].collect().size() == 0
		entryRespJson['relations'] != null
		entryRespJson['relations'].collect().size() == 0
	}

	def "GET /{context-id}/entry/{entry-id}?includeAll as admin for a link entry, should return extra information about the entry"() {
		given:
		def params = [entrytype: 'link', resource: resourceUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'Cool entry 20')
		def entryId = createEntry(contextId, params, body)
		assert entryId.length() > 0

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId + '?includeAll')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')
		def storedMetadataUrl = entryMetadata[0]['value'].toString()

		entryRespJson['metadata'] != null
		(entryRespJson['metadata'] as Map).keySet().size() == 1
		def entryMDResourceUrl = (entryRespJson['metadata'] as Map).keySet()[0].toString()
		entryRespJson['metadata'][entryMDResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def entryMDdcTitles = entryRespJson['metadata'][entryMDResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		entryMDdcTitles.size() == 1
		entryMDdcTitles[0]['type'] == 'literal'
		entryMDdcTitles[0]['value'] == 'Cool entry 20'

		entryRespJson['rights'] != null
		entryRespJson['rights'].collect().contains('administer')
		entryRespJson['relations'] != null
		entryRespJson['relations'].collect().size() == 0

		// fetch entry metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		(entryMetaRespJson as Map).keySet().size() == 1
		def metaResourceUrl = (entryMetaRespJson as Map).keySet()[0].toString()
		entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def dcTitles = entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles.size() == 1
		dcTitles[0]['type'] == 'literal'
		dcTitles[0]['value'] == 'Cool entry 20'
	}

	def "GET /{context-id}/entry/{entry-id}?includeAll for a linkreference entry, should return extra information about the entry"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId + '?includeAll')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK_REFERENCE

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')
		def storedMetadataUrl = entryMetadata[0]['value'].toString()

		entryRespJson['metadata'] != null
		(entryRespJson['metadata'] as Map).keySet().size() == 1
		def entryMDResourceUrl = (entryRespJson['metadata'] as Map).keySet()[0].toString()
		entryRespJson['metadata'][entryMDResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def entryMDdcTitles = entryRespJson['metadata'][entryMDResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		entryMDdcTitles.size() == 1
		entryMDdcTitles[0]['type'] == 'literal'
		entryMDdcTitles[0]['value'] == 'local metadata title'

		entryRespJson['cached-external-metadata'] != null
		entryRespJson['cached-external-metadata'] as Map == [:]

		entryRespJson['rights'] != null
		entryRespJson['rights'].collect() == ['administer']
		entryRespJson['relations'] != null
		entryRespJson['relations'] as Map == [:]

		// fetch entry metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		(entryMetaRespJson as Map).keySet().size() == 1
		def metaResourceUrl = (entryMetaRespJson as Map).keySet()[0].toString()
		entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def dcTitles = entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles.size() == 1
		dcTitles[0]['type'] == 'literal'
		dcTitles[0]['value'] == 'local metadata title'

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA] != null
		def entryExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA].collect()
		entryExtMetadata.size() == 1
		entryExtMetadata[0]['type'] == 'uri'
		entryExtMetadata[0]['value'] == metadataUrl

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA] != null
		def entryCachedExtMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA].collect()
		entryCachedExtMetadata.size() == 1
		entryCachedExtMetadata[0]['type'] == 'uri'
		entryCachedExtMetadata[0]['value'] != null
		entryCachedExtMetadata[0]['value'].toString().contains('/store/' + contextId + '/cached-external-metadata/')
		def storedExternalMetadataUrl = entryCachedExtMetadata[0]['value'].toString()

		// fetch external metadata
		def entryExternalMetaConn = EntryStoreClient.getRequest(storedExternalMetadataUrl)
		entryExternalMetaConn.getResponseCode() == HTTP_OK
		entryExternalMetaConn.getContentType().contains('application/json')
		def entryExternalMetaRespJson = JSON_PARSER.parseText(entryExternalMetaConn.inputStream.text)
		(entryExternalMetaRespJson as Map).keySet().size() == 0
	}

	def "GET /{context-id}/entry/{entry-id} in rdf+json format, should return information about the entry in rdf+json format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, 'admin', 'application/rdf+json')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/rdf+json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		(entryRespJson as Map).keySet().size() == 1
		def entryUri = (entryRespJson as Map).keySet()[0].toString()

		entryRespJson[entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson[entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/' + entryId)
		def storedMetadataUrl = entryMetadata[0]['value'].toString()

		entryRespJson[entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson[entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK_REFERENCE

		entryRespJson[entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson[entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl

		entryRespJson[entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA] != null
		def entryExtMetadata = entryRespJson[entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA].collect()
		entryExtMetadata.size() == 1
		entryExtMetadata[0]['type'] == 'uri'
		entryExtMetadata[0]['value'] == metadataUrl

		entryRespJson[entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA] != null
		def entryCachedExtMetadata = entryRespJson[entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA].collect()
		entryCachedExtMetadata.size() == 1
		entryCachedExtMetadata[0]['type'] == 'uri'
		entryCachedExtMetadata[0]['value'] != null
		entryCachedExtMetadata[0]['value'].toString().contains('/store/' + contextId + '/cached-external-metadata/')
		def storedExternalMetadataUrl = entryCachedExtMetadata[0]['value'].toString()

		// fetch external metadata
		def entryExternalMetaConn = EntryStoreClient.getRequest(storedExternalMetadataUrl)
		entryExternalMetaConn.getResponseCode() == HTTP_OK
		entryExternalMetaConn.getContentType().contains('application/json')
		def entryExternalMetaRespJson = JSON_PARSER.parseText(entryExternalMetaConn.inputStream.text)
		(entryExternalMetaRespJson as Map).keySet().size() == 0

		// fetch entry metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		(entryMetaRespJson as Map).keySet().size() == 1
		def metaResourceUrl = (entryMetaRespJson as Map).keySet()[0].toString()
		entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def dcTitles = entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles.size() == 1
		dcTitles[0]['type'] == 'literal'
		dcTitles[0]['value'] == 'local metadata title'
	}

	def "GET /{context-id}/entry/{entry-id} in ld+json format for a linkreference entry, should return information about the entry in ld+json format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, 'admin', 'application/ld+json')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/ld+json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		(entryRespJson as Map).keySet().size() == 3
		entryRespJson['@id'] == 'store:' + contextId + '/entry/' + entryId

		entryRespJson['@context'] != null
		def context = entryRespJson['@context'] as Map<String, String>
		context.size() == 5
		context['es'] == NameSpaceConst.ES_TERMS
		context['rdf'] == NameSpaceConst.RDF
		context['xsd'] == NameSpaceConst.XSD
		context['dcterms'] == NameSpaceConst.DC_TERMS
		context['store'] == EntryStoreClient.baseUrl + '/'

		entryRespJson['@graph'] != null
		entryRespJson['@graph'].collect().size() == 1
		def graph = entryRespJson['@graph'].collect()[0]
		graph['@id'] == 'store:' + contextId + '/entry/' + entryId

		graph['@type'] == 'es:LinkReference'
		NS.expand(graph['@type'] as String).toString() == NameSpaceConst.TERM_LINK_REFERENCE

		graph['es:resource'] != null
		graph['es:resource']['@id'] == resourceUrl

		graph['es:metadata'] != null
		graph['es:metadata']['@id'] == 'store:' + contextId + '/metadata/' + entryId
		def storedMetadataUrl = NS.expand(graph['es:metadata']['@id'] as String).toString()

		graph['es:externalMetadata'] != null
		graph['es:externalMetadata']['@id'] == metadataUrl

		graph['es:cachedExternalMetadata'] != null
		graph['es:cachedExternalMetadata']['@id'] == 'store:' + contextId + '/cached-external-metadata/' + entryId
		def cachedExternalMetadataUrl = NS.expand(graph['es:cachedExternalMetadata']['@id'] as String).toString()

		// fetch external metadata
		def entryExternalMetaConn = EntryStoreClient.getRequest(cachedExternalMetadataUrl)
		entryExternalMetaConn.getResponseCode() == HTTP_OK
		entryExternalMetaConn.getContentType().contains('application/json')
		def entryExternalMetaRespJson = JSON_PARSER.parseText(entryExternalMetaConn.inputStream.text)
		(entryExternalMetaRespJson as Map).keySet().size() == 0

		// fetch entry metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		(entryMetaRespJson as Map).keySet().size() == 1
		def metaResourceUrl = (entryMetaRespJson as Map).keySet()[0].toString()
		entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def dcTitles = entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles.size() == 1
		dcTitles[0]['type'] == 'literal'
		dcTitles[0]['value'] == 'local metadata title'
	}

	def "GET /{context-id}/entry/{entry-id}?rdfFormat=application/ld+json&includeAll for a linkreference entry, should return information about the entry in json format, with graphs in ld+json format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		// TODO: no coverage for rdfFormat without an explicit Accept header — getRequest(path, user, null)
		// still sends HttpURLConnection's default Accept, so add a case pinning which of the two wins.
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId + '?rdfFormat=application/ld+json&includeAll')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		(entryRespJson as Map).size() == 6
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		entryRespJson['cached-external-metadata'] != null
		entryRespJson['cached-external-metadata'] as Map == [:]
		entryRespJson['rights'] != null
		entryRespJson['rights'].collect() == ['administer']
		entryRespJson['relations'] != null
		entryRespJson['relations'] as Map == [:]
		entryRespJson['metadata'] != null

		(entryRespJson['metadata'] as Map).keySet().size() == 3
		entryRespJson['metadata']['@id'] == 'store:' + contextId + '/metadata/' + entryId
		entryRespJson['metadata']['@graph'] != null
		entryRespJson['metadata']['@graph'].collect().size() == 1
		def metadataGraph = entryRespJson['metadata']['@graph'].collect()[0]
		metadataGraph['@id'] == 'store:' + contextId + '/resource/' + entryId
		metadataGraph['dcterms:title'] == 'local metadata title'
		entryRespJson['metadata']['@context'] != null
		(entryRespJson['metadata']['@context'] as Map).size() == 3
		entryRespJson['metadata']['@context']['xsd'] == NameSpaceConst.XSD
		entryRespJson['metadata']['@context']['dcterms'] == NameSpaceConst.DC_TERMS
		entryRespJson['metadata']['@context']['store'] == EntryStoreClient.baseUrl + '/'

		(entryRespJson['info'] as Map).keySet().size() == 3
		entryRespJson['info']['@id'] == 'store:' + contextId + '/entry/' + entryId
		entryRespJson['info']['@graph'] != null
		entryRespJson['info']['@graph'].collect().size() == 1
		def infoGraph = entryRespJson['info']['@graph'].collect()[0]
		infoGraph['@id'] == 'store:' + contextId + '/entry/' + entryId
		infoGraph['@type'] == 'es:LinkReference'
		NS.expand(infoGraph['@type'] as String).toString() == NameSpaceConst.TERM_LINK_REFERENCE

		infoGraph['es:resource'] != null
		infoGraph['es:resource']['@id'] == resourceUrl

		infoGraph['es:metadata'] != null
		infoGraph['es:metadata']['@id'] == 'store:' + contextId + '/metadata/' + entryId
		def storedMetadataUrl = NS.expand(infoGraph['es:metadata']['@id'] as String).toString()

		infoGraph['es:externalMetadata'] != null
		infoGraph['es:externalMetadata']['@id'] == metadataUrl

		infoGraph['es:cachedExternalMetadata'] != null
		infoGraph['es:cachedExternalMetadata']['@id'] == 'store:' + contextId + '/cached-external-metadata/' + entryId
		def cachedExternalMetadataUrl = NS.expand(infoGraph['es:cachedExternalMetadata']['@id'] as String).toString()

		// fetch external metadata
		def entryExternalMetaConn = EntryStoreClient.getRequest(cachedExternalMetadataUrl)
		entryExternalMetaConn.getResponseCode() == HTTP_OK
		entryExternalMetaConn.getContentType().contains('application/json')
		def entryExternalMetaRespJson = JSON_PARSER.parseText(entryExternalMetaConn.inputStream.text)
		(entryExternalMetaRespJson as Map).keySet().size() == 0

		// fetch entry metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		(entryMetaRespJson as Map).keySet().size() == 1
		def metaResourceUrl = (entryMetaRespJson as Map).keySet()[0].toString()
		entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def dcTitles = entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles.size() == 1
		dcTitles[0]['type'] == 'literal'
		dcTitles[0]['value'] == 'local metadata title'
	}

	def "GET /{context-id}/entry/{entry-id}?rdfFormat=application/rdf+json with an unencoded '+' should return info and metadata in RDF/JSON"() {
		given:
		def entryId = getOrCreateRdfFormatEntry()

		when:
		def entryConn = EntryStoreClient.getRequest('/' + RDF_FORMAT_CONTEXT_ID + '/entry/' + entryId +
			'?includeAll&rdfFormat=application/rdf+json')

		then:
		entryConn.getResponseCode() == HTTP_OK
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		def base = EntryStoreClient.baseUrl + '/' + RDF_FORMAT_CONTEXT_ID
		entryRespJson['info'][base + '/entry/' + entryId] != null
		def dcTitles = entryRespJson['metadata'][base + '/resource/' + entryId][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles == [[type: 'literal', value: 'rdfFormat title']]
	}

	def "GET /{context-id}/entry/{entry-id}?rdfFormat=text/turtle should return info and metadata in RDF/JSON"() {
		given:
		def entryId = getOrCreateRdfFormatEntry()

		when:
		def entryConn = EntryStoreClient.getRequest('/' + RDF_FORMAT_CONTEXT_ID + '/entry/' + entryId +
			'?includeAll&rdfFormat=text/turtle')

		then:
		entryConn.getResponseCode() == HTTP_OK
		def entryRespJson = JSON_PARSER.parseText(entryConn.inputStream.text)
		def base = EntryStoreClient.baseUrl + '/' + RDF_FORMAT_CONTEXT_ID
		entryRespJson['info'][base + '/entry/' + entryId] != null
		def dcTitles = entryRespJson['metadata'][base + '/resource/' + entryId][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles == [[type: 'literal', value: 'rdfFormat title']]
	}

	def "GET /{context-id}/entry/{entry-id} in rdf+xml format for a linkreference entry, should return information about the entry in RDF+XML format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, 'admin', 'application/rdf+xml')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/rdf+xml')
		def entryRespXml = new XmlParser(false, false).parseText(entryConn.inputStream.text)
		entryRespXml['es:LinkReference'].size() == 1
		def entryLinkRefXml = entryRespXml['es:LinkReference'][0] as Node
		// es:LinkReference has one attribute and 9 children
		entryLinkRefXml.attributes().size() == 1
		entryLinkRefXml['@rdf:about'] == EntryStoreClient.origin + '/store/10/entry/' + entryId
		entryLinkRefXml.value().size() == 9

		//   es:resource child should have: 1 attr, 0 children
		entryLinkRefXml['es:resource'].size() == 1
		def entryResourceXml = entryLinkRefXml['es:resource'][0] as Node
		entryResourceXml.attributes().size() == 1
		entryResourceXml['@rdf:resource'] == resourceUrl
		entryResourceXml.value().size() == 0

		//   dcterms:created child should have: 1 attr, 1 val
		entryLinkRefXml['dcterms:created'].size() == 1
		def entryCreatedXml = entryLinkRefXml['dcterms:created'][0] as Node
		entryCreatedXml.attributes().size() == 1
		entryCreatedXml['@rdf:datatype'] == 'http://www.w3.org/2001/XMLSchema#dateTime'
		entryCreatedXml.text().length() > 10
		entryCreatedXml.text().contains(Year.now().getValue().toString())

		//   es:metadata child should have: 1 attr, no val
		entryLinkRefXml['es:metadata'].size() == 1
		def entryMetadataXml = entryLinkRefXml['es:metadata'][0] as Node
		entryMetadataXml.attributes().size() == 1
		def storedMetadataUrl = entryMetadataXml['@rdf:resource'].toString()
		storedMetadataUrl.contains('/store/' + contextId + '/metadata/')
		entryMetadataXml.text() == ''

		//   es:externalMetadata child should have: 1 attr, no val
		entryLinkRefXml['es:externalMetadata'].size() == 1
		def entryExternalMetadataXml = entryLinkRefXml['es:externalMetadata'][0] as Node
		entryExternalMetadataXml.attributes().size() == 1
		entryExternalMetadataXml['@rdf:resource'] == metadataUrl
		entryExternalMetadataXml.text() == ''

		//   es:cachedExternalMetadata child should have: 1 attr, no val
		entryLinkRefXml['es:cachedExternalMetadata'].size() == 1
		def entryCachedExternalMetadataXml = entryLinkRefXml['es:cachedExternalMetadata'][0] as Node
		entryCachedExternalMetadataXml.attributes().size() == 1
		def storedExternalMetadataUrl = entryCachedExternalMetadataXml['@rdf:resource'].toString()
		storedExternalMetadataUrl.contains('/store/' + contextId + '/cached-external-metadata/')
		entryCachedExternalMetadataXml.text() == ''

		// fetch entry metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		(entryMetaRespJson as Map).keySet().size() == 1
		def metaResourceUrl = (entryMetaRespJson as Map).keySet()[0].toString()
		entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def dcTitles = entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles.size() == 1
		dcTitles[0]['type'] == 'literal'
		dcTitles[0]['value'] == 'local metadata title'

		// fetch external metadata
		def entryExternalMetaConn = EntryStoreClient.getRequest(storedExternalMetadataUrl)
		entryExternalMetaConn.getResponseCode() == HTTP_OK
		entryExternalMetaConn.getContentType().contains('application/json')
		def entryExternalMetaRespJson = JSON_PARSER.parseText(entryExternalMetaConn.inputStream.text)
		(entryExternalMetaRespJson as Map).keySet().size() == 0
	}

	def "GET /{context-id}/entry/{entry-id} without specifying accept format, should return information about the entry in RDF+XML format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, 'admin', null)

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/rdf+xml')
		def entryRespXml = new XmlParser(false, false).parseText(entryConn.inputStream.text)
		entryRespXml['es:LinkReference'].size() == 1
		def entryLinkRefXml = entryRespXml['es:LinkReference'][0] as Node
		// es:LinkReference has one attribute and 9 children
		entryLinkRefXml.attributes().size() == 1
		entryLinkRefXml['@rdf:about'] == EntryStoreClient.origin + '/store/10/entry/' + entryId
		entryLinkRefXml.value().size() == 9

		//   es:resource child should have: 1 attr, 0 children
		entryLinkRefXml['es:resource'].size() == 1
		def entryResourceXml = entryLinkRefXml['es:resource'][0] as Node
		entryResourceXml.attributes().size() == 1
		entryResourceXml['@rdf:resource'] == resourceUrl
		entryResourceXml.value().size() == 0

		//   dcterms:created child should have: 1 attr, 1 val
		entryLinkRefXml['dcterms:created'].size() == 1
		def entryCreatedXml = entryLinkRefXml['dcterms:created'][0] as Node
		entryCreatedXml.attributes().size() == 1
		entryCreatedXml['@rdf:datatype'] == 'http://www.w3.org/2001/XMLSchema#dateTime'
		entryCreatedXml.text().length() > 10
		entryCreatedXml.text().contains(Year.now().getValue().toString())

		//   es:metadata child should have: 1 attr, no val
		entryLinkRefXml['es:metadata'].size() == 1
		def entryMetadataXml = entryLinkRefXml['es:metadata'][0] as Node
		entryMetadataXml.attributes().size() == 1
		def storedMetadataUrl = entryMetadataXml['@rdf:resource'].toString()
		storedMetadataUrl.contains('/store/' + contextId + '/metadata/')
		entryMetadataXml.text() == ''

		//   es:externalMetadata child should have: 1 attr, no val
		entryLinkRefXml['es:externalMetadata'].size() == 1
		def entryExternalMetadataXml = entryLinkRefXml['es:externalMetadata'][0] as Node
		entryExternalMetadataXml.attributes().size() == 1
		entryExternalMetadataXml['@rdf:resource'] == metadataUrl
		entryExternalMetadataXml.text() == ''

		//   es:cachedExternalMetadata child should have: 1 attr, no val
		entryLinkRefXml['es:cachedExternalMetadata'].size() == 1
		def entryCachedExternalMetadataXml = entryLinkRefXml['es:cachedExternalMetadata'][0] as Node
		entryCachedExternalMetadataXml.attributes().size() == 1
		def storedExternalMetadataUrl = entryCachedExternalMetadataXml['@rdf:resource'].toString()
		storedExternalMetadataUrl.contains('/store/' + contextId + '/cached-external-metadata/')
		entryCachedExternalMetadataXml.text() == ''

		// fetch entry metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		(entryMetaRespJson as Map).keySet().size() == 1
		def metaResourceUrl = (entryMetaRespJson as Map).keySet()[0].toString()
		entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def dcTitles = entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles.size() == 1
		dcTitles[0]['type'] == 'literal'
		dcTitles[0]['value'] == 'local metadata title'

		// fetch external metadata
		def entryExternalMetaConn = EntryStoreClient.getRequest(storedExternalMetadataUrl)
		entryExternalMetaConn.getResponseCode() == HTTP_OK
		entryExternalMetaConn.getContentType().contains('application/json')
		def entryExternalMetaRespJson = JSON_PARSER.parseText(entryExternalMetaConn.inputStream.text)
		(entryExternalMetaRespJson as Map).keySet().size() == 0
	}

	// Verified with Hannes - if accept contains something that we don't understand we respond with 406
	def "GET /{context-id}/entry/{entry-id} in unsupported format, should respond with 406 - Not Acceptable"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, 'admin', 'application/rdf+soup')

		then:
		entryConn.getResponseCode() == HTTP_NOT_ACCEPTABLE
	}

	def "GET /{context-id}/entry/{entry-id} in text/n3 format for a linkreference entry, should return information about the entry in text/n3 format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, 'admin', 'text/n3')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('text/n3')
		def response = entryConn.inputStream.text
		response.contains('/' + contextId + '/entry/' + entryId + '> a es:LinkReference;')
		response.contains('es:resource <' + resourceUrl + '>;')
		response.contains('es:metadata <' + EntryStoreClient.baseUrl + '/' + contextId + '/metadata/' + entryId + '>;')
		response.contains('es:externalMetadata <' + metadataUrl + '>;')
		response.contains('es:cachedExternalMetadata <' + EntryStoreClient.baseUrl + '/' + contextId + '/cached-external-metadata/' + entryId + '>;')
	}

	def "GET /{context-id}/entry/{entry-id} with Accept text/rdf+n3 should return N3 with Content-Type text/n3"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, 'admin', 'text/rdf+n3')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('text/n3')
		def response = entryConn.inputStream.text
		response.contains('/' + contextId + '/entry/' + entryId + '> a es:LinkReference;')
		response.contains('es:resource <' + resourceUrl + '>;')
	}

	def "GET /{context-id}/entry/{entry-id} in text/turtle format for a linkreference entry, should return information about the entry in text/turtle format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, 'admin', 'text/turtle')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('text/turtle')
		def response = entryConn.inputStream.text
		response.contains('/' + contextId + '/entry/' + entryId + '> a es:LinkReference;')
		response.contains('es:resource <' + resourceUrl + '>;')
		response.contains('es:metadata <' + EntryStoreClient.baseUrl + '/' + contextId + '/metadata/' + entryId + '>;')
		response.contains('es:externalMetadata <' + metadataUrl + '>;')
		response.contains('es:cachedExternalMetadata <' + EntryStoreClient.baseUrl + '/' + contextId + '/cached-external-metadata/' + entryId + '>;')
	}

	def "GET /{context-id}/entry/{entry-id} in application/trix format for a linkreference entry, should return information about the entry in application/trix format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)
		def expectedEntryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, 'admin', 'application/trix')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/trix')
		def responseXml = new XmlParser(false, false).parseText(entryConn.inputStream.text)
		responseXml['@xmlns'] == 'http://www.w3.org/2004/03/trix/trix-1/'
		responseXml['graph'].size() == 1
		def respGraphXml = responseXml['graph'][0] as Node
		// top level graph has no attributes and 11 children (1 uri + 10 triples)
		respGraphXml.attributes().size() == 0
		respGraphXml.value().size() == 11

		//   1 uri child should have: 0 attr, 1 children
		respGraphXml['uri'].size() == 1
		def graphUriXml = respGraphXml['uri'][0] as Node
		graphUriXml.attributes().size() == 0
		graphUriXml.value().size() == 1
		graphUriXml.value() == [expectedEntryUri]

		//   10 triple children, all with 0 attributes and 3 values
		def entryTriples = respGraphXml['triple'] as NodeList
		entryTriples.size() == 10
		entryTriples.every { it.name() == 'triple' && it.attributes().size() == 0 }
		entryTriples.any { tripleHasUrisEqualTo(it, [expectedEntryUri, NameSpaceConst.RDF_TYPE, NameSpaceConst.TERM_LINK_REFERENCE]) }
		entryTriples.any { tripleHasUrisEqualTo(it, [expectedEntryUri, NameSpaceConst.TERM_RESOURCE, resourceUrl]) }
		entryTriples.any { tripleHasUrisEqualTo(it, [expectedEntryUri, NameSpaceConst.TERM_METADATA, EntryStoreClient.baseUrl + '/' + contextId + '/metadata/' + entryId]) }
		entryTriples.any { tripleHasUrisEqualTo(it, [expectedEntryUri, NameSpaceConst.TERM_EXTERNAL_METADATA, metadataUrl]) }
		entryTriples.any { tripleHasUrisEqualTo(it, [expectedEntryUri, NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA, EntryStoreClient.baseUrl + '/' + contextId + '/cached-external-metadata/' + entryId]) }
	}

	def tripleHasUrisEqualTo(Node triple, List<String> expectedValues) {
		def uris = triple['uri'] as NodeList
		if (uris.size() != 3)
			return false
		return uris[0].value() == [expectedValues[0]] &&
			uris[1].value() == [expectedValues[1]] &&
			uris[2].value() == [expectedValues[2]]
	}

	def "GET /{context-id}/entry/{entry-id} in application/n-triples format for a linkreference entry, should return information about the entry in application/n-triples format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)
		def expectedEntryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, 'admin', 'application/n-triples')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/n-triples')
		def responseArray = entryConn.inputStream.text.split('\n').collect { it.split(' ') }
		// expect 10 triples
		responseArray.size() == 10
		// expect a triple with rdf-type of LinkReference
		responseArray.any { tripleArrayEqualTo(it, [expectedEntryUri, NameSpaceConst.RDF_TYPE, NameSpaceConst.TERM_LINK_REFERENCE]) }
		responseArray.any { tripleArrayEqualTo(it, [expectedEntryUri, NameSpaceConst.TERM_RESOURCE, resourceUrl]) }
		responseArray.any { tripleArrayEqualTo(it, [expectedEntryUri, NameSpaceConst.TERM_METADATA, EntryStoreClient.baseUrl + '/' + contextId + '/metadata/' + entryId]) }
		responseArray.any { tripleArrayEqualTo(it, [expectedEntryUri, NameSpaceConst.TERM_EXTERNAL_METADATA, metadataUrl]) }
		responseArray.any { tripleArrayEqualTo(it, [expectedEntryUri, NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA, EntryStoreClient.baseUrl + '/' + contextId + '/cached-external-metadata/' + entryId]) }
	}

	def wrapInAngleBrackets(String input) {
		return '<' + input + '>'
	}

	def tripleArrayEqualTo(String[] triple, List<String> expectedValues) {
		if (triple.size() < 3)
			return false
		return triple[0] == wrapInAngleBrackets(expectedValues[0]) &&
			triple[1] == wrapInAngleBrackets(expectedValues[1]) &&
			triple[2] == wrapInAngleBrackets(expectedValues[2])
	}

	def "GET /{context-id}/entry/{entry-id} in application/trig format for a linkreference entry, should return information about the entry in application/trig format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, 'admin', 'application/trig')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/trig')
		def response = entryConn.inputStream.text
		response.contains('/' + contextId + '/entry/' + entryId + '> a es:LinkReference;')
		response.contains('es:resource <' + resourceUrl + '>;')
		response.contains('es:metadata <' + EntryStoreClient.baseUrl + '/' + contextId + '/metadata/' + entryId + '>;')
		response.contains('es:externalMetadata <' + metadataUrl + '>;')
		response.contains('es:cachedExternalMetadata <' + EntryStoreClient.baseUrl + '/' + contextId + '/cached-external-metadata/' + entryId + '>;')
	}

	def "GET /{context-id}/entry/{entry-id} as guest in application/trig format, should return information about the entry in application/trig format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, '', 'application/trig')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/trig')
		def response = entryConn.inputStream.text
		response.contains('/' + contextId + '/entry/' + entryId + '>')
		response.contains(' a es:LinkReference')
		response.contains('es:resource <' + resourceUrl + '>')
		response.contains('es:metadata <' + EntryStoreClient.baseUrl + '/' + contextId + '/metadata/' + entryId + '>')
		response.contains('es:externalMetadata <' + metadataUrl + '>')
		response.contains('es:cachedExternalMetadata <' + EntryStoreClient.baseUrl + '/' + contextId + '/cached-external-metadata/' + entryId + '>')
		// the caller may read nothing of the entry, so it gets the reduced info graph
		!response.contains('dcterms:creator')
	}

	def "GET /{context-id}/entry/{entry-id} as non-admin user in application/trig format, should return information about the entry in application/trig format"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId, 'user', 'application/trig')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/trig')
		def response = entryConn.inputStream.text
		response.contains('/' + contextId + '/entry/' + entryId + '>')
		response.contains(' a es:LinkReference')
		response.contains('es:resource <' + resourceUrl + '>')
		response.contains('es:metadata <' + EntryStoreClient.baseUrl + '/' + contextId + '/metadata/' + entryId + '>')
		response.contains('es:externalMetadata <' + metadataUrl + '>')
		response.contains('es:cachedExternalMetadata <' + EntryStoreClient.baseUrl + '/' + contextId + '/cached-external-metadata/' + entryId + '>')
		// the caller may read nothing of the entry, so it gets the reduced info graph
		!response.contains('dcterms:creator')
	}

	def "GET /_contexts/entry/{entry-id} as guest in application/trig format, should return information about the entry in application/trig format"() {
		when:
		def entryConn = EntryStoreClient.getRequest('/_contexts/entry/' + contextId, '', 'application/trig')

		then:
		entryConn.getResponseCode() == HTTP_OK
		entryConn.getContentType().contains('application/trig')
		def response = entryConn.inputStream.text
		response.contains('/_contexts/entry/' + contextId + '>')
		response.contains('store:' + contextId + ' a es:Context')
		// the last statement of a subject ends with '.', and which one that is depends on the statement order
		response.contains('es:metadata <' + EntryStoreClient.baseUrl + '/_contexts/metadata/' + contextId + '>')
		// the guest may not read the context entry, so it gets the reduced info graph
		!response.contains('dcterms:creator')
	}

	def "PUT /{context-id}/entry/{entry-id} with body in rdf/json format, should edit the information about the entry"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		def putBody = [(EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId): [
			(NameSpaceConst.TERM_RESOURCE): [[
												 type : 'uri',
												 value: resourceUrl + 'v2'
											 ]]
		]]

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + contextId + '/entry/' + entryId,
			JsonOutput.toJson(putBody), 'admin', 'application/json')

		then:
		editEntryConn.getResponseCode() == HTTP_NO_CONTENT

		def getEntryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId + '?includeAll')
		getEntryConn.getResponseCode() == HTTP_OK
		getEntryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(getEntryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK_REFERENCE

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl + 'v2'

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')

		entryRespJson['metadata'] != null
		(entryRespJson['metadata'] as Map).keySet().size() == 1
		def entryMDResourceUrl = (entryRespJson['metadata'] as Map).keySet()[0].toString()
		entryRespJson['metadata'][entryMDResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def entryMDdcTitles = entryRespJson['metadata'][entryMDResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		entryMDdcTitles.size() == 1
		entryMDdcTitles[0]['type'] == 'literal'
		entryMDdcTitles[0]['value'] == 'local metadata title'

		entryRespJson['cached-external-metadata'] != null
		entryRespJson['cached-external-metadata'] as Map == [:]

		entryRespJson['rights'] != null
		entryRespJson['rights'].collect() == ['administer']
		entryRespJson['relations'] != null
		entryRespJson['relations'] as Map == [:]
	}

	def "PUT /{context-id}/entry/{entry-id} renaming the resource of a #kind should return Bad-Request 400 and change nothing"() {
		given:
		def (String entryPath, String entryUri, String resourceUri) = entryRefusingRename(kind)
		def putBody = [(entryUri): [(NameSpaceConst.TERM_RESOURCE): [[type: 'uri', value: resourceUri + '-renamed']]]]

		when:
		def editEntryConn = EntryStoreClient.putRequest(entryPath, JsonOutput.toJson(putBody), 'admin',
			'application/json')

		then:
		editEntryConn.getResponseCode() == HTTP_BAD_REQUEST
		JSON_PARSER.parseText(editEntryConn.errorStream.text)['error'].toString().contains(message)

		def getEntryConn = EntryStoreClient.getRequest(entryPath)
		getEntryConn.getResponseCode() == HTTP_OK
		def info = JSON_PARSER.parseText(getEntryConn.inputStream.text)['info']
		info[entryUri][NameSpaceConst.TERM_RESOURCE][0]['value'] == resourceUri

		where:
		kind         | message
		'local list' | 'resource URI of a local entry of graph type List cannot be changed'
		'context'    | 'resource URI of a Context cannot be changed'
		'user'       | 'resource URI of a User cannot be changed'
		'group'      | 'resource URI of a Group cannot be changed'
	}

	/** @return the entry path, entry URI and resource URI of an entry whose resource URI cannot be changed */
	private List<String> entryRefusingRename(String kind) {
		def base = EntryStoreClient.baseUrl
		switch (kind) {
			case 'local list':
				def listId = getOrCreateEntry(contextId, [id: 'localListForRename', graphtype: 'list'])
				return ['/' + contextId + '/entry/' + listId, base + '/' + contextId + '/entry/' + listId,
						base + '/' + contextId + '/resource/' + listId]
			case 'context':
				return ['/_contexts/entry/' + contextId, base + '/_contexts/entry/' + contextId, base + '/' + contextId]
			case 'user':
				def userId = EntryStoreClient.createdEsUsers['user']['entryId']
				return ['/_principals/entry/' + userId, base + '/_principals/entry/' + userId,
						base + '/_principals/resource/' + userId]
			case 'group':
				def groupId = createEntry('_principals', [graphtype: 'group'],
					[resource: [name: 'group-refusing-rename']])
				return ['/_principals/entry/' + groupId, base + '/_principals/entry/' + groupId,
						base + '/_principals/resource/' + groupId]
		}
		throw new IllegalArgumentException(kind)
	}

	/**
	 * The entry graph entrystore.js's EntryInfo.setResourceURI PUTs: es:resource replaced and the statements about
	 * the old resource URI moved to the new one; everything else, e.g. es:externalMetadata, is echoed unchanged.
	 */
	private static Map renamedEntryInfo(Map info, String entryUri, String newResourceUri) {
		def oldResourceUri = info[entryUri][NameSpaceConst.TERM_RESOURCE][0]['value']
		def renamed = new LinkedHashMap(info)
		renamed[entryUri] = new LinkedHashMap(info[entryUri] as Map)
		renamed[entryUri][NameSpaceConst.TERM_RESOURCE] = [[type: 'uri', value: newResourceUri]]
		def aboutResource = renamed.remove(oldResourceUri)
		if (aboutResource != null) {
			renamed[newResourceUri] = aboutResource
		}
		return renamed
	}

	private static Map entryInfo(String contextAlias, String entryId) {
		def conn = EntryStoreClient.getRequest('/' + contextAlias + '/entry/' + entryId)
		assert conn.getResponseCode() == HTTP_OK
		return JSON_PARSER.parseText(conn.inputStream.text)['info'] as Map
	}

	private static int solrHitsForResource(String resourceUri) {
		def query = convertMapToQueryParams([type: 'solr', query: 'resource:"' + resourceUri + '"'])
		def conn = EntryStoreClient.getRequest('/search' + query)
		assert conn.getResponseCode() == HTTP_OK
		return JSON_PARSER.parseText(conn.inputStream.text)['results'] as int
	}

	def "PUT /{context-id}/entry/{entry-id} renaming a local named entry as EntryScape does should move its resource URI, metadata, ACL and index entry"() {
		given:
		def renameContextId = 'resourceRename'
		getOrCreateContext([contextId: renameContextId])
		def entryId = 'namedConcept'
		def entryUri = EntryStoreClient.baseUrl + '/' + renameContextId + '/entry/' + entryId
		def oldResourceUri = EntryStoreClient.baseUrl + '/' + renameContextId + '/resource/' + entryId
		def newResourceUri = 'http://example.com/terminology/concept-renamed'
		def guestUri = EntryStoreClient.baseUrl + '/_principals/resource/_guest'
		// entrystore.js's newNamedEntry(): a local entry of graph type None and resource type NamedResource
		getOrCreateEntry(renameContextId, [id: entryId, informationresource: 'false'], [
			metadata: [(oldResourceUri): [
				(NameSpaceConst.DC_TERM_TITLE): [[type: 'literal', value: 'Renamed concept']]]],
			info    : [(oldResourceUri): [(NameSpaceConst.TERM_READ): [[type: 'uri', value: guestUri]]]]])
		def putBody = renamedEntryInfo(entryInfo(renameContextId, entryId), entryUri, newResourceUri)

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + renameContextId + '/entry/' + entryId,
			JsonOutput.toJson(putBody), 'admin', 'application/json')

		then:
		editEntryConn.getResponseCode() == HTTP_NO_CONTENT

		def info = entryInfo(renameContextId, entryId)
		info[entryUri][NameSpaceConst.TERM_RESOURCE].collect { it['value'] } == [newResourceUri]
		info[newResourceUri][NameSpaceConst.RDF_TYPE].collect { it['value'] } == [NameSpaceConst.TERM_NAMED_RESOURCE]
		info[newResourceUri][NameSpaceConst.TERM_READ].collect { it['value'] } == [guestUri]
		info[oldResourceUri] == null

		def metadataConn = EntryStoreClient.getRequest('/' + renameContextId + '/metadata/' + entryId)
		metadataConn.getResponseCode() == HTTP_OK
		(JSON_PARSER.parseText(metadataConn.inputStream.text) as Map).keySet() == [newResourceUri] as Set

		EntryStoreClient.getRequest('/' + renameContextId + '/lookup' + convertMapToQueryParams([uri: newResourceUri]))
			.getResponseCode() == HTTP_OK
		EntryStoreClient.getRequest('/' + renameContextId + '/lookup' + convertMapToQueryParams([uri: oldResourceUri]))
			.getResponseCode() == HTTP_NOT_FOUND

		// commitWithin means the searcher can lag behind the drained post queue
		waitForSolrProcessing()
		await().pollInterval(200, TimeUnit.MILLISECONDS).atMost(15, TimeUnit.SECONDS)
			.until { solrHitsForResource(newResourceUri) == 1 }
		solrHitsForResource(oldResourceUri) == 0
	}

	def "PUT /{context-id}/entry/{entry-id} renaming a local file entry should keep its file downloadable by those its ACL names"() {
		given:
		def renameContextId = 'resourceRename'
		getOrCreateContext([contextId: renameContextId])
		def entryId = 'renamedFile'
		def entryUri = EntryStoreClient.baseUrl + '/' + renameContextId + '/entry/' + entryId
		def oldResourceUri = EntryStoreClient.baseUrl + '/' + renameContextId + '/resource/' + entryId
		def newResourceUri = 'http://example.com/files/renamed.bin'
		def guestUri = EntryStoreClient.baseUrl + '/_principals/resource/_guest'
		getOrCreateEntry(renameContextId, [id: entryId], [
			info: [(oldResourceUri): [(NameSpaceConst.TERM_READ): [[type: 'uri', value: guestUri]]]]])
		def file = createTempBinaryFile('renamed', '.bin', 'file content kept across the rename'.bytes)
		assert EntryStoreClient.putRequestFile('/' + renameContextId + '/resource/' + entryId, file, 'admin',
			'application/octet-stream').getResponseCode() == HTTP_CREATED
		def putBody = renamedEntryInfo(entryInfo(renameContextId, entryId), entryUri, newResourceUri)

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + renameContextId + '/entry/' + entryId,
			JsonOutput.toJson(putBody), 'admin', 'application/json')

		then:
		editEntryConn.getResponseCode() == HTTP_NO_CONTENT
		def info = entryInfo(renameContextId, entryId)
		info[entryUri][NameSpaceConst.TERM_RESOURCE].collect { it['value'] } == [newResourceUri]

		// the resource-level ACL moved with the URI
		def resourceConn = EntryStoreClient.getRequest('/' + renameContextId + '/resource/' + entryId, '')
		resourceConn.getResponseCode() == HTTP_OK
		resourceConn.getInputStream().readAllBytes() == file.getBytes()
	}

	def "PUT /{context-id}/entry/{entry-id} without the file size of a file entry should keep the size"() {
		given:
		def fileContextId = 'resourceRename'
		getOrCreateContext([contextId: fileContextId])
		def entryId = 'sizedFile'
		def resourceUri = EntryStoreClient.baseUrl + '/' + fileContextId + '/resource/' + entryId
		def extent = NameSpaceConst.DC_TERMS + 'extent'
		getOrCreateEntry(fileContextId, [id: entryId], [:])
		def file = createTempBinaryFile('sized', '.bin', 'file content whose size is kept'.bytes)
		assert EntryStoreClient.putRequestFile('/' + fileContextId + '/resource/' + entryId, file, 'admin',
			'application/octet-stream').getResponseCode() == HTTP_CREATED
		def putBody = entryInfo(fileContextId, entryId)
		assert putBody[resourceUri].remove(extent) != null

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + fileContextId + '/entry/' + entryId,
			JsonOutput.toJson(putBody), 'admin', 'application/json')

		then:
		editEntryConn.getResponseCode() == HTTP_NO_CONTENT
		entryInfo(fileContextId, entryId)[resourceUri][extent].collect { it['value'] as long } == [file.length()]
	}

	def "PUT /{context-id}/entry/{entry-id} renaming a linkreference whose external metadata URI is its resource URI should keep the external metadata URI"() {
		given:
		def renameContextId = 'resourceRename'
		getOrCreateContext([contextId: renameContextId])
		// EntryScape's external SKOS import: newLinkRef(uri, uri)
		def conceptUri = 'http://example.com/external-terminology/concept'
		def entryId = createEntry(renameContextId,
			[entrytype: 'linkreference', resource: conceptUri, 'cached-external-metadata': conceptUri])
		def entryUri = EntryStoreClient.baseUrl + '/' + renameContextId + '/entry/' + entryId
		def newResourceUri = conceptUri + '-renamed'
		def putBody = renamedEntryInfo(entryInfo(renameContextId, entryId), entryUri, newResourceUri)

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + renameContextId + '/entry/' + entryId,
			JsonOutput.toJson(putBody), 'admin', 'application/json')

		then:
		editEntryConn.getResponseCode() == HTTP_NO_CONTENT
		def info = entryInfo(renameContextId, entryId)
		info[entryUri][NameSpaceConst.TERM_RESOURCE].collect { it['value'] } == [newResourceUri]
		info[entryUri][NameSpaceConst.TERM_EXTERNAL_METADATA].collect { it['value'] } == [conceptUri]
	}

	def "PUT /{context-id}/entry/{entry-id} renaming a link's resource should carry its ACL to the new resource URI"() {
		given:
		def entryId = 'linkForRename'
		getOrCreateEntry(contextId, [id: entryId, entrytype: 'link', resource: resourceUrl])
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		def guestUri = EntryStoreClient.baseUrl + '/_principals/resource/_guest'
		def renamedResource = resourceUrl + '/renamed-' + entryId
		// what a client PUTs back: es:resource changed, the ACL still keyed on the old resource URI
		def putBody = [
			(entryUri)   : [(NameSpaceConst.TERM_RESOURCE): [[type: 'uri', value: renamedResource]]],
			(resourceUrl): [(NameSpaceConst.TERM_READ): [[type: 'uri', value: guestUri]]]
		]

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + contextId + '/entry/' + entryId,
			JsonOutput.toJson(putBody), 'admin', 'application/json')

		then:
		editEntryConn.getResponseCode() == HTTP_NO_CONTENT

		def getEntryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId + '?includeAll')
		getEntryConn.getResponseCode() == HTTP_OK
		def info = JSON_PARSER.parseText(getEntryConn.inputStream.text)['info']
		info[entryUri][NameSpaceConst.TERM_RESOURCE][0]['value'] == renamedResource
		info[renamedResource][NameSpaceConst.TERM_READ][0]['value'] == guestUri
		info[resourceUrl] == null
	}

	def "PUT /{context-id}/entry/{entry-id} with malformed JSON body should return Bad-Request 400"() {
		given:
		def entryId = 'entryForGetTests'
		getOrCreateEntry(contextId, [id: entryId, entrytype: 'linkreference', resource: resourceUrl])

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + contextId + '/entry/' + entryId,
			'{not json', 'admin', 'application/json')

		then:
		editEntryConn.getResponseCode() == HTTP_BAD_REQUEST
	}

	def "PUT /{context-id}/entry/{entry-id} in text/turtle format, should edit the information about the entry"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		def putBody = """
@prefix es: <http://entrystore.org/terms/> .

<${EntryStoreClient.origin}/store/10/entry/entryForGetTests> a es:LinkReference;
  es:resource <https://bbc.co.uk/v2> .
"""

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + contextId + '/entry/' + entryId, putBody, 'admin', 'text/turtle')

		then:
		editEntryConn.getResponseCode() == HTTP_NO_CONTENT

		def getEntryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId + '?includeAll')
		getEntryConn.getResponseCode() == HTTP_OK
		getEntryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(getEntryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK_REFERENCE

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl + '/v2'

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')

		entryRespJson['metadata'] != null
		(entryRespJson['metadata'] as Map).keySet().size() == 1
		def entryMDResourceUrl = (entryRespJson['metadata'] as Map).keySet()[0].toString()
		entryRespJson['metadata'][entryMDResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def entryMDdcTitles = entryRespJson['metadata'][entryMDResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		entryMDdcTitles.size() == 1
		entryMDdcTitles[0]['type'] == 'literal'
		entryMDdcTitles[0]['value'] == 'local metadata title'

		entryRespJson['cached-external-metadata'] != null
		entryRespJson['cached-external-metadata'] as Map == [:]

		entryRespJson['rights'] != null
		entryRespJson['rights'].collect() == ['administer']
		entryRespJson['relations'] != null
		entryRespJson['relations'] as Map == [:]
	}

	// Jetty answers Expect: 100-continue with 100 only once the application reads the body.
	def "PUT /{context-id}/entry/{entry-id} with Expect: 100-continue from an administrator of the entry is answered 100 Continue"() {
		given:
		def entryId = getOrCreateBodyCheckEntry('expectContinueEntryId')

		expect:
		EntryStoreClient.firstStatusOfPutExpectingContinue('/' + BODY_CHECK_CONTEXT_ID + '/entry/' + entryId, 'admin',
			1024, 'text/turtle') == 100
	}

	def "PUT /{context-id}/entry/{entry-id} with Expect: 100-continue from a guest is answered 401 instead of 100 Continue"() {
		given:
		def entryId = getOrCreateBodyCheckEntry('expectContinueEntryId')

		expect:
		EntryStoreClient.firstStatusOfPutExpectingContinue('/' + BODY_CHECK_CONTEXT_ID + '/entry/' + entryId, '',
			1024, 'text/turtle') == HTTP_UNAUTHORIZED
	}

	def "PUT /{context-id}/entry/{entry-id} with Expect: 100-continue from a user without administer access is answered 403 instead of 100 Continue"() {
		given:
		def entryId = getOrCreateBodyCheckEntry('expectContinueEntryId')

		expect:
		EntryStoreClient.firstStatusOfPutExpectingContinue('/' + BODY_CHECK_CONTEXT_ID + '/entry/' + entryId, 'user',
			1024, 'text/turtle') == HTTP_FORBIDDEN
	}

	def "PUT /{context-id}/entry/{entry-id} with an empty body should return Bad-Request 400 and keep the entry information"() {
		given:
		def entryId = getOrCreateBodyCheckEntry('emptyBodyEntryId')
		def infoBefore = entryInfo(BODY_CHECK_CONTEXT_ID, entryId)

		when:
		def conn = EntryStoreClient.putRequest('/' + BODY_CHECK_CONTEXT_ID + '/entry/' + entryId, '', 'admin',
			'text/turtle')

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
		entryInfo(BODY_CHECK_CONTEXT_ID, entryId) == infoBefore
	}

	def "PUT /{context-id}/entry/{entry-id} in the charset named by Content-Type should be stored as sent"() {
		given:
		def entryId = getOrCreateBodyCheckEntry('charsetEntryId')
		def entryUri = EntryStoreClient.baseUrl + '/' + BODY_CHECK_CONTEXT_ID + '/entry/' + entryId
		def turtle = '<' + entryUri + '> <' + NameSpaceConst.DC_TERM_TITLE + '> "Café" .'

		when:
		def conn = EntryStoreClient.sendRequestAsStream(HttpMethod.PUT,
			'/' + BODY_CHECK_CONTEXT_ID + '/entry/' + entryId, new ByteArrayInputStream(turtle.getBytes(ISO_8859_1)),
			'admin', 'text/turtle; charset=ISO-8859-1')

		then:
		conn.getResponseCode() == HTTP_NO_CONTENT
		entryInfo(BODY_CHECK_CONTEXT_ID, entryId)[entryUri][NameSpaceConst.DC_TERM_TITLE]*.value == ['Café']
	}

	private String getOrCreateBodyCheckEntry(String entryId) {
		getOrCreateContext([contextId: BODY_CHECK_CONTEXT_ID])
		return getOrCreateEntry(BODY_CHECK_CONTEXT_ID, [id: entryId])
	}

	def "PUT /{context-id}/entry/{entry-id} as guest, should not edit the entry"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl + '/v2',
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		def putBody = """
@prefix es: <http://entrystore.org/terms/> .

<${EntryStoreClient.origin}/store/10/entry/entryForGetTests> a es:LinkReference;
  es:resource <https://bbc.co.uk/v3> .
"""

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + contextId + '/entry/' + entryId, putBody, '', 'text/turtle')

		then:
		editEntryConn.getResponseCode() == HTTP_UNAUTHORIZED
		JSON_PARSER.parseText(editEntryConn.errorStream.text)['error'] == 'Not authorized'

		def getEntryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId + '?includeAll')
		getEntryConn.getResponseCode() == HTTP_OK
		getEntryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(getEntryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK_REFERENCE

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl + '/v2'

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')

		entryRespJson['metadata'] != null
		(entryRespJson['metadata'] as Map).keySet().size() == 1
		def entryMDResourceUrl = (entryRespJson['metadata'] as Map).keySet()[0].toString()
		entryRespJson['metadata'][entryMDResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def entryMDdcTitles = entryRespJson['metadata'][entryMDResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		entryMDdcTitles.size() == 1
		entryMDdcTitles[0]['type'] == 'literal'
		entryMDdcTitles[0]['value'] == 'local metadata title'

		entryRespJson['cached-external-metadata'] != null
		entryRespJson['cached-external-metadata'] as Map == [:]

		entryRespJson['rights'] != null
		entryRespJson['rights'].collect() == ['administer']
		entryRespJson['relations'] != null
		entryRespJson['relations'] as Map == [:]
	}

	def "PUT /{context-id}/entry/{entry-id} as non-admin user should respond with Forbidden and not edit the entry"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl + '/v2',
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		def putBody = """
@prefix es: <http://entrystore.org/terms/> .

<${EntryStoreClient.origin}/store/10/entry/entryForGetTests> a es:LinkReference;
  es:resource <https://bbc.co.uk/v3> .
"""

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + contextId + '/entry/' + entryId, putBody, 'user', 'text/turtle')

		then:
		editEntryConn.getResponseCode() == HTTP_FORBIDDEN

		def getEntryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId + '?includeAll')
		getEntryConn.getResponseCode() == HTTP_OK
		getEntryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(getEntryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK_REFERENCE

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE] != null
		def entryResources = entryRespJson['info'][entryUri][NameSpaceConst.TERM_RESOURCE].collect()
		entryResources.size() == 1
		entryResources[0]['type'] == 'uri'
		entryResources[0]['value'] == resourceUrl + '/v2'

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')

		entryRespJson['metadata'] != null
		(entryRespJson['metadata'] as Map).keySet().size() == 1
		def entryMDResourceUrl = (entryRespJson['metadata'] as Map).keySet()[0].toString()
		entryRespJson['metadata'][entryMDResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def entryMDdcTitles = entryRespJson['metadata'][entryMDResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		entryMDdcTitles.size() == 1
		entryMDdcTitles[0]['type'] == 'literal'
		entryMDdcTitles[0]['value'] == 'local metadata title'

		entryRespJson['cached-external-metadata'] != null
		entryRespJson['cached-external-metadata'] as Map == [:]

		entryRespJson['rights'] != null
		entryRespJson['rights'].collect() == ['administer']
		entryRespJson['relations'] != null
		entryRespJson['relations'] as Map == [:]
	}

	def "DELETE /{context-id}/entry/{entry-id} as guest should not delete the entry"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.deleteRequest('/' + contextId + '/entry/' + entryId, '[]', '')

		then:
		entryConn.getResponseCode() == HTTP_UNAUTHORIZED
		entryConn.getContentType().contains('application/json')
		JSON_PARSER.parseText(entryConn.errorStream.text)['error'] == 'Not authorized'
	}

	def "DELETE /{context-id}/entry/{entry-id} as non-admin user should respond with Forbidden and not delete the entry"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def entryConn = EntryStoreClient.deleteRequest('/' + contextId + '/entry/' + entryId, '[]', 'user')

		then:
		entryConn.getResponseCode() == HTTP_FORBIDDEN
		entryConn.getContentType().contains('application/json')
		def responseJson = JSON_PARSER.parseText(entryConn.errorStream.text)
		// Pins the no-ACL-leak invariant by construction: any new field, or any deviation from the
		// fixed "Not authorized" text, fails the test. A denylist of substrings would miss https://,
		// bare hostnames, principal usernames — equivalent CWE-209 disclosures.
		responseJson.keySet().sort() == ['error', 'path', 'status', 'timestamp']
		responseJson['error'] == 'Not authorized'
		responseJson['status'] == 403
	}

	def "DELETE /{context-id}/entry/{entry-id} as admin should delete the entry"() {
		given:
		def entryId = 'entryForGetTests'
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [id                        : entryId,
					  entrytype                 : 'linkreference',
					  resource                  : resourceUrl,
					  'cached-external-metadata': metadataUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'local metadata title')
		getOrCreateEntry(contextId, params, body)

		when:
		def deleteConn = EntryStoreClient.deleteRequest('/' + contextId + '/entry/' + entryId)

		then:
		// DELETE request should respond with 20x
		deleteConn.getResponseCode() == HTTP_NO_CONTENT

		// GET entry by ID should respond with 404
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		entryConn.getResponseCode() == HTTP_NOT_FOUND
	}

	def "PUT /{context-id}/entry/{entry-id} should convert existing entry reference type to link-reference type"() {
		given:
		def metadataUrl = 'https://bbc.co.uk/metadata'
		def params = [entrytype: 'reference', resource: resourceUrl, 'cached-external-metadata': metadataUrl]
		def entryId = createEntry(contextId, params)

		def putBody = [(EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId): [
			(NameSpaceConst.RDF_TYPE): [[
											type : 'uri',
											value: NameSpaceConst.TERM_LINK_REFERENCE
										]]
		]]

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + contextId + '/entry/' + entryId,
			JsonOutput.toJson(putBody), 'admin', 'application/json')

		then:
		editEntryConn.getResponseCode() == HTTP_NO_CONTENT

		def getEntryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId + '?includeAll')
		getEntryConn.getResponseCode() == HTTP_OK
		getEntryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(getEntryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK_REFERENCE

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')

		entryRespJson['metadata'] != null
		entryRespJson['metadata'] as Map == [:]
		entryRespJson['cached-external-metadata'] != null
		entryRespJson['cached-external-metadata'] as Map == [:]
	}

	def "PUT /{context-id}/entry/{entry-id} should convert existing entry link type to link-reference type"() {
		given:
		def params = [entrytype: 'link', resource: resourceUrl]
		def newResourceIri = EntryStoreClient.baseUrl + '/' + contextId + '/resource/_newId'
		def body = createTitleMetadataBody(newResourceIri, 'Cool entry')
		def entryId = createEntry(contextId, params, body)

		def putBody = [(EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId): [
			(NameSpaceConst.RDF_TYPE): [[
											type : 'uri',
											value: NameSpaceConst.TERM_LINK_REFERENCE
										]]
		]]

		when:
		def editEntryConn = EntryStoreClient.putRequest('/' + contextId + '/entry/' + entryId,
			JsonOutput.toJson(putBody), 'admin', 'application/json')

		then:
		editEntryConn.getResponseCode() == HTTP_NO_CONTENT

		def getEntryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId + '?includeAll')
		getEntryConn.getResponseCode() == HTTP_OK
		getEntryConn.getContentType().contains('application/json')
		def entryRespJson = JSON_PARSER.parseText(getEntryConn.inputStream.text)
		entryRespJson['entryId'] == entryId
		entryRespJson['info'] != null
		def entryUri = EntryStoreClient.baseUrl + '/' + contextId + '/entry/' + entryId
		entryRespJson['info'][entryUri] != null

		entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE] != null
		def entryTypes = entryRespJson['info'][entryUri][NameSpaceConst.RDF_TYPE].collect()
		entryTypes.size() == 1
		entryTypes[0]['type'] == 'uri'
		entryTypes[0]['value'] == NameSpaceConst.TERM_LINK_REFERENCE

		entryRespJson['metadata'] != null
		entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA] != null
		def entryMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_METADATA].collect()
		entryMetadata.size() == 1
		entryMetadata[0]['type'] == 'uri'
		entryMetadata[0]['value'] != null
		entryMetadata[0]['value'].toString().contains('/store/' + contextId + '/metadata/')
		def storedMetadataUrl = entryMetadata[0]['value'].toString()

		// fetch local metadata
		def entryMetaConn = EntryStoreClient.getRequest(storedMetadataUrl)
		entryMetaConn.getResponseCode() == HTTP_OK
		entryMetaConn.getContentType().contains('application/json')
		def entryMetaRespJson = JSON_PARSER.parseText(entryMetaConn.inputStream.text)
		(entryMetaRespJson as Map).keySet().size() == 1
		def metaResourceUrl = (entryMetaRespJson as Map).keySet()[0].toString()
		entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE] != null
		def dcTitles = entryMetaRespJson[metaResourceUrl][NameSpaceConst.DC_TERM_TITLE].collect()
		dcTitles.size() == 1
		dcTitles[0]['type'] == 'literal'
		dcTitles[0]['value'] == 'Cool entry'

		entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA] != null
		def entryCachedExternalMetadata = entryRespJson['info'][entryUri][NameSpaceConst.TERM_CACHED_EXTERNAL_METADATA].collect()
		entryCachedExternalMetadata.size() == 1
		entryCachedExternalMetadata[0]['type'] == 'uri'
		entryCachedExternalMetadata[0]['value'] != null
		entryCachedExternalMetadata[0]['value'].toString().contains('/store/' + contextId + '/cached-external-metadata/')
		def storedCachedExternalMetadataUrl = entryCachedExternalMetadata[0]['value'].toString()

		entryRespJson['cached-external-metadata'] != null
		entryRespJson['cached-external-metadata'] as Map == [:]
		// fetch cached external metadata
		def entryCachedExternalMetaConn = EntryStoreClient.getRequest(storedCachedExternalMetadataUrl)
		entryCachedExternalMetaConn.getResponseCode() == HTTP_OK
		entryCachedExternalMetaConn.getContentType().contains('application/json')
		def entryCachedExternalMetaRespJson = JSON_PARSER.parseText(entryCachedExternalMetaConn.inputStream.text)
		(entryCachedExternalMetaRespJson as Map).keySet().size() == 0
	}
}
