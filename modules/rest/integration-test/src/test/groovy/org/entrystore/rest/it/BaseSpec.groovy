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

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.stubbing.StubMapping
import com.icegreen.greenmail.util.GreenMail
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.PackageScope
import org.awaitility.core.ConditionEvaluationLogger
import org.entrystore.repository.util.HashType
import org.entrystore.repository.util.Hashing
import org.entrystore.rest.it.util.EntryStoreClient
import org.entrystore.rest.it.util.NameSpaceConst
import org.entrystore.rest.it.util.UserUtil
import org.entrystore.rest.springboot.EntryStoreApplicationSpringBoot
import org.slf4j.LoggerFactory
import org.springframework.boot.SpringApplication
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.solr.SolrContainer
import org.testcontainers.containers.output.Slf4jLogConsumer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.spock.Testcontainers
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import spock.lang.Shared
import spock.lang.Specification

import java.util.concurrent.TimeUnit

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse
import static com.github.tomakehurst.wiremock.client.WireMock.post
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import static java.net.HttpURLConnection.HTTP_CREATED
import static java.net.HttpURLConnection.HTTP_NOT_FOUND
import static java.net.HttpURLConnection.HTTP_NO_CONTENT
import static java.net.HttpURLConnection.HTTP_OK
import static java.nio.charset.StandardCharsets.UTF_8
import static org.awaitility.Awaitility.await

@Testcontainers
abstract class BaseSpec extends Specification {

	static {
		// Allow setting restricted HTTP headers (e.g. Origin, Access-Control-Request-Method)
		// on HttpURLConnection, needed for CORS integration tests.
		// Must be set before HttpURLConnection class is loaded.
		System.setProperty('sun.net.http.allowRestrictedHeaders', 'true')
	}

	static def log = LoggerFactory.getLogger(this.class)
	static def JSON_PARSER = new JsonSlurper()

	// Not in java.net.HttpURLConnection's HTTP_* constants (RFC 6585)
	static final int HTTP_TOO_MANY_REQUESTS = 429

	// Invariant for lifecycle-owning ITs (those that close this shared app and start their own
	// with non-default args, e.g. ZzzSamlLoginIT, ZzzCasLoginIT):
	//   1. Their class name MUST sort alphabetically AFTER all shared-app ITs (Zzz* prefix today),
	//      enforced by Failsafe runOrder=alphabetical in the integration-test pom.
	//   2. They MUST set appStarted=true in setupSpec after starting their own app (startOwnedApp
	//      does this), and MUST NOT reset it to false anywhere. If appStarted leaks back to false, the guard below re-runs
	//      the full init block (Solr + a shared app) between lifecycle-owning ITs, adding an
	//      extra Spring Boot start per CI run. The asserts in setupSpec catch the two invalid
	//      (appStarted, appInstance) state pairs.
	static def appStarted = false

	static ConfigurableApplicationContext appInstance

	// The data folder this run validated as safe to own (empty/absent at startup) and is therefore allowed
	// to delete. Published by guardAndClaimDataFolder before the app starts, then read by
	// DataFolderCleanupExtension.executionStop to clean up once after the whole run. Null if no shared-app
	// IT ran.
	static volatile File ownedDataFolder

	// make sure Solr version matches the version used in the parent pom - 'solr.version' property
	@Shared
	def static solrContainer = new SolrContainer(DockerImageName.parse('solr:10.0.0'))
		.withEnv('SOLR_MODULES', 'analysis-extras')
		.withCopyFileToContainer(MountableFile.forClasspathResource('solr/'), '/entrystore-core/conf')

	// Shared WireMock server used to stub external HTTP services so ITs never hit the live network.
	// Idle connections stay open for the whole suite: one closed just as a client's pool reuses it fails that
	// client's POST, which is not retried.
	static WireMockServer wireMockServer = new WireMockServer(
		options().dynamicPort().usingFilesUnderClasspath('wiremock').jettyIdleTimeout(TimeUnit.HOURS.toMillis(1)))

	static String getRecaptchaStubUrl() {
		return 'http://localhost:' + wireMockServer.port() + '/recaptcha/api/siteverify'
	}

	static String getRowStoreStubUrl() {
		return 'http://localhost:' + wireMockServer.port() + '/rowstore'
	}

	static StubMapping registerRecaptchaFailStub(int status) {
		return wireMockServer.stubFor(
			post(urlPathEqualTo('/recaptcha/api/siteverify'))
				.atPriority(1)
				.willReturn(aResponse().withStatus(status)))
	}

	def setupSpec() {
		if (!appStarted) {
			assert appInstance == null:
				'appStarted=false but appInstance!=null — an IT started an app without setting appStarted=true.'
			// Fail fast (before starting anything) if the configured data folder is not safe for the suite
			// to own (must be empty/absent), and publish it for cleanup. The guarded path is cross-checked
			// against the running app's resolved value below. See guardAndClaimDataFolder.
			// App populates folder with data on boot, so can't verify folder is empty/absent once the app has started.
			def guardedDataFolder = guardAndClaimDataFolder()
			// clean cookies, in case there are some from a previous instance
			EntryStoreClient.cleanCookies()
			log.info('Starting WireMock for external-service stubs')
			wireMockServer.start()
			assert wireMockServer.listAllStubMappings().mappings.any {
				it.request.urlPath == '/recaptcha/api/siteverify'
			}: 'Default reCAPTCHA stub failed to load from classpath wiremock/mappings/'
			log.info('Starting Solr container')
			solrContainer.start()
			// below 2 lines allow to stream Solr container logs to the console
			def logConsumer = new Slf4jLogConsumer(log)
			solrContainer.followOutput(logConsumer)
			solrContainer.setWaitStrategy(Wait.forHttp('/solr/admin/cores').forStatusCode(200))

			// solrContainer.withCommand('solr-precreate') - to pre create core on startup, does not seem to work here,
			// as probably the Solr image creates its own ENTRYPOINT cmd that overrides the custom given command on startup
			solrContainer.execInContainer(
				'solr', 'create', '-c', 'entrystore-core', '-d', '/entrystore-core'
			)

			log.info('Starting common EntryStoreApp (without SSO login)')
			def args = [
				'--entrystore.solr.url=http://localhost:' + solrContainer.getSolrPort() + '/solr/entrystore-core',
				'--entrystore.auth.recaptcha.url=' + getRecaptchaStubUrl(),
				'--entrystore.rowstore.url=' + getRowStoreStubUrl(),
				// Inject the dynamic WireMock origin into the DELETE whitelist; the port is only known at runtime.
				'--entrystore.proxy.remote-resource.delete.whitelist.1=http://localhost:' + wireMockServer.port(),
				// CSRF protection defaults to off (ENTRYSTORE-1096) but the shared app runs with it ON so
				// CsrfIT and every token-forwarding mutation IT keep exercising the enabled contract.
				// The default (off) is covered by ZzzCsrfDisabledIT.
				'--entrystore.csrf.enabled=true',
				// The shared app covers legacy confirmation; ZzzConfirmCredentialsIT and ZzzConfirmationDefaultIT
				// cover the default.
				'--entrystore.auth.confirmation.legacy=true'
			] as String[]
			appInstance = SpringApplication.run(EntryStoreApplicationSpringBoot.class, args)
			// Verify the folder we guarded/armed before startup is the one the running app actually uses,
			// guarding against override logic resolving entrystore.data.folder to a different path.
			verifyGuardedDataFolderUnchanged(guardedDataFolder, appInstance.getEnvironment().getProperty('entrystore.data.folder'))
			createCommonUserAccounts()
			// After the shared app is up, so that Keycloak competes with the shared-app ITs rather than the startup
			KeycloakBaseSpec.startKeycloakInBackgroundIfIncluded()
			appStarted = true
		} else {
			assert appInstance != null: 'Invariant #2 violated — see BaseSpec comment on appStarted.'
			log.info('EntryStoreApp already started')
		}
	}

	// Reset the WireMock request journal before each feature so per-test verify(N, ...) assertions
	// count only this feature's requests, not the JVM-wide accumulation across prior specs.
	// Does not clear stubs — classpath defaults and per-test atPriority(1) overrides remain intact.
	def setup() {
		wireMockServer.resetRequests()
	}

	/**
	 * Fail-fast guard for the IT data folder, run BEFORE the app starts, that also publishes the folder for
	 * cleanup. The store is in-memory (fresh each run) while the data folder is a fixed on-disk path, so
	 * without cleanup files from a previous run survive on disk.
	 *
	 * <p>Safety: {@code entrystore.data.folder} is operator-configurable and could be pointed at an
	 * important directory by mistake. The suite both writes test data into this folder and deletes it after
	 * the run, so it must own the folder. Ownership is proven by the folder being empty or absent at
	 * startup; otherwise the run fails fast here, before anything is started or written, rather than
	 * pollute or delete a directory it does not own. The value is read from the classpath properties so the
	 * check can run before the app exists; {@link #verifyGuardedDataFolderUnchanged} then confirms, once the
	 * app is up, that this is the same path the app actually resolved. The validated path is published in
	 * {@link #ownedDataFolder} for {@code DataFolderCleanupExtension} to delete at the end of the run.
	 *
	 * @return the canonical guarded folder, for the post-start cross-check
	 */
	private static File guardAndClaimDataFolder() {
		def configured = loadItProperty('entrystore.data.folder')
		if (!configured) {
			throw new IllegalStateException(
				"entrystore.data.folder is not configured for the integration tests; it must be set in " +
				"entrystore-it.properties so the suite has an isolated, disposable data folder.")
		}
		def dir = toDataFolderFile(configured)
		assertEmptyOrAbsentDir(dir)

		// Empty/absent → this run owns it. Publish it for DataFolderCleanupExtension to delete once the
		// whole run finishes (executionStop, inside the live test JVM, so its log is captured by Maven).
		ownedDataFolder = canonicalFile(dir)
		return ownedDataFolder
	}

	/**
	 * Resolves a configured {@code entrystore.data.folder} value to a {@link File}, stripping a
	 * {@code file:}/{@code file://} scheme prefix. Shared by the pre-start guard and the post-start
	 * cross-check so both resolve the configured value identically.
	 */
	@PackageScope
	static File toDataFolderFile(String configured) {
		return new File(configured.replaceFirst('^file://', '').replaceFirst('^file:', ''))
	}

	/**
	 * Throws unless {@code dir} is safe for the suite to own: it must be absent, or an empty and listable
	 * directory. A regular file, a directory that cannot be listed, or a non-empty directory each fail fast
	 * — the suite both writes test data into this folder and deletes it after the run, so an unowned or
	 * pre-populated path could pollute or delete real data.
	 */
	@PackageScope
	static void assertEmptyOrAbsentDir(File dir) {
		if (!dir.exists()) {
			return
		}
		if (!dir.isDirectory()) {
			throw new IllegalStateException(
				"Refusing to run integration tests: data folder '" + dir.absolutePath + "' exists but is not " +
				"a directory. Point entrystore.data.folder at a directory the suite can own.")
		}
		def children = dir.list()
		if (children == null) {
			throw new IllegalStateException(
				"Refusing to run integration tests: data folder '" + dir.absolutePath + "' cannot be listed " +
				"(I/O error or permissions), so its emptiness cannot be verified. Fix the config or permissions.")
		}
		if (children.length > 0) {
			throw new IllegalStateException(
				"Refusing to run integration tests: data folder '" + dir.absolutePath + "' is not empty " +
				"at startup. The suite writes test data here and deletes it after the run, so it must start " +
				"empty (or absent) to prove the run owns it — this guards a misconfigured " +
				"entrystore.data.folder from polluting or deleting real data. Clear it or fix the config.")
		}
	}

	/**
	 * Confirms the running app resolved {@code entrystore.data.folder} to the same directory guarded before
	 * startup. If override logic changed it, the pre-start emptiness guard and the shutdown cleanup would
	 * target the wrong directory, so the run fails rather than continue against an unguarded folder.
	 */
	private static void verifyGuardedDataFolderUnchanged(File guardedDataFolder, String effectiveDataFolder) {
		def effective = effectiveDataFolder == null ? null : canonicalFile(toDataFolderFile(effectiveDataFolder))
		if (effective != guardedDataFolder) {
			throw new IllegalStateException(
				"entrystore.data.folder mismatch: guarded '" + guardedDataFolder + "' before startup, but the " +
				"running app resolved it to '" + effective + "'. The emptiness guard and shutdown cleanup would " +
				"target the wrong directory — refusing to continue. Align the configuration.")
		}
	}

	@PackageScope
	static File canonicalFile(File f) {
		try {
			return f.canonicalFile
		} catch (IOException e) {
			log.warn('Could not canonicalize data folder path {} ({}); falling back to absolute path', f, e.message, e)
			return f.absoluteFile
		}
	}

	private static String loadItProperty(String key) {
		def stream = BaseSpec.classLoader.getResourceAsStream('entrystore-it.properties')
		if (stream == null) {
			return null
		}
		def props = new Properties()
		stream.withCloseable { props.load(it) }
		return props.getProperty(key)
	}

	static void createCommonUserAccounts() {
		// Create all users except 'admin' ('admin' is created by the app itself)
		EntryStoreClient.creds.each {
			username, password -> {
				if (username != 'admin') {
					def isAdmin = EntryStoreClient.isAnAdmin(username)
					log.info('Creating ES user: {} (Admin: {})', username, isAdmin)
					EntryStoreClient.createdEsUsers[username] = UserUtil.createUserWithPassword(username, password, null, isAdmin)
				}
			}
		}
	}

	/**
	 * Fetches requested context by given ID, if it does not exist then creates a new context with that ID.
	 * Expects contextId to be present in the `data` argument.
	 * @param data Map with required param `contextId`, optional param `name`
	 * @return
	 */
	def getOrCreateContext(Map data) {
		assert data['contextId'] != null
		assert data['contextId'].toString().length() > 0
		def connection = EntryStoreClient.getRequest('/_contexts/entry/' + data['contextId'])
		if (connection.getResponseCode() == HTTP_NOT_FOUND) {
			createContext(data)
		}
	}

	/**
	 *
	 * @param data Map with data that will be sent in the request URL to the endpoint
	 * @return ID of the created group
	 */
	def createContext(Map data) {
		def connection = EntryStoreClient.postRequest('/_principals/groups' + convertMapToQueryParams(data))
		assert connection.getResponseCode() == HTTP_CREATED
		return connection.getHeaderField('Location').find(/\/_principals\/entry\/([0-9A-Za-z]+)$/) { match, id -> id }
	}

	/**
	 * Replaces the context entry's info graph, so every triple that must stay goes in this one call. Its subject is
	 * the context's resource URI, {base}/{contextId}.
	 *
	 * @param guestReadable whether guest gets es:read, which makes the context's entries without an ACL guest-readable
	 * @param typeUri the context's rdf:type, e.g. http://entryscape.com/terms/CatalogContext; none if null
	 */
	static void putContextInfo(String contextId, boolean guestReadable, String typeUri = null) {
		def triples = [:]
		if (typeUri != null) {
			triples[NameSpaceConst.RDF_TYPE] = [[type: 'uri', value: typeUri]]
		}
		if (guestReadable) {
			triples[NameSpaceConst.TERM_READ] = [[type: 'uri', value: EntryStoreClient.baseUrl + '/_principals/resource/_guest']]
		}
		def body = JsonOutput.toJson([(EntryStoreClient.baseUrl + '/' + contextId): triples])
		assert EntryStoreClient.putRequest('/_contexts/entry/' + contextId, body).getResponseCode() == HTTP_NO_CONTENT
	}

	/**
	 * Creates a request query string ?key=value&… with encoded values
	 *
	 * @param data a key-val map to be converted
	 * @return a string in form of "?key1=value1&key2=value2&..."; or empty string for empty map
	 */
	def static convertMapToQueryParams(Map<String, String> data) {
		return (data.size() == 0) ? '' : '?' + createFormBody(data)
	}

	/**
	 * Creates a form body for www-form-urlencoded requests as a concatenated key=value&… string, with encoded values
	 *
	 * @param params input
	 * @return a String in form of key1=value1&key2=value2&...; empty for an empty map
	 */
	def static createFormBody(Map<String, String> params) {
		return params
			.collect { k, v -> k + '=' + URLEncoder.encode(v, UTF_8) }
			.join('&')
	}

	/** Builds the request-body map for an entry whose local metadata is a single dcterms:title literal. */
	def static createTitleMetadataBody(String resourceIri, String title) {
		return [metadata: [(resourceIri): [(NameSpaceConst.DC_TERM_TITLE): [[type: 'literal', value: title]]]]]
	}

	/**
	 * Extracts the 16-character confirmation token following the '?confirm=' marker in a received
	 * email (sign-up and password-reset confirmation mails share this link format), first waiting for
	 * that mail, since both flows send in the background.
	 *
	 * <p>Two workers send, so two mails triggered back to back can arrive in either order: wait for each
	 * mail, for example with this method, before triggering the next one whose index you rely on.
	 *
	 * @param mail the GreenMail instance holding the message
	 * @param index index into the received-messages array (defaults to the first message)
	 */
	/** Submits the confirmation page of a password-reset link, as its Confirm button does in legacy mode. */
	protected static HttpURLConnection confirmPasswordReset(String token, String asUser = 'admin',
															Map<String, String> extraHeaders = [:]) {
		return submitConfirmation('/auth/pwreset/confirm', token, asUser, extraHeaders)
	}

	/** Submits the confirmation page of a sign-up link, as its Confirm button does in legacy mode. */
	protected static HttpURLConnection confirmSignup(String token, String asUser = 'admin',
													 Map<String, String> extraHeaders = [:]) {
		return submitConfirmation('/auth/signup/confirm', token, asUser, extraHeaders)
	}

	private static HttpURLConnection submitConfirmation(String path, String token, String asUser,
														Map<String, String> extraHeaders) {
		def form = 'confirm=' + URLEncoder.encode(token, 'UTF-8')
		return EntryStoreClient.postRequest(path, form, asUser, 'application/x-www-form-urlencoded', extraHeaders)
	}

	protected static String extractConfirmationToken(GreenMail mail, int index = 0) {
		assert mail.waitForIncomingEmail(5000, index + 1): 'no confirmation mail #' + (index + 1) + ' arrived'
		def content = mail.getReceivedMessages()[index].getContent().toString()
		def marker = '?confirm='
		def markerIndex = content.indexOf(marker)
		assert markerIndex != -1: 'confirmation mail carries no ?confirm= link'
		def start = markerIndex + marker.length()
		// Match the whole alphanumeric run rather than a fixed-length slice, so a token that grew
		// or shrank fails here instead of as an opaque 400 from the confirmation endpoint
		// (AuthService generates it via RandomStringUtils.random(16, 0, 0, true, true, ...)).
		def token = content.substring(start).find(/[A-Za-z0-9]+/)
		assert token?.length() == 16: 'unexpected confirmation-token shape: ' + token
		return token
	}

	/**
	 * Fetches requested entry by given ID, if it does not exist then creates a new entry with that ID.
	 * Expects "id" key to be present in the `params` argument.
	 *
	 * @param contextId under which to create the entry
	 * @param params key-value map which will be send in the request URL, e.g. [entrytype: 'link', resource: '...Url...', id: 'entryId']
	 * @param body key-value map which will be send in the request body, e.g. [resource: 'someText']
	 * @return entry ID from the response
	 */
	def getOrCreateEntry(String contextId, Map params, Map body = [:]) {
		def entryId = params['id']
		assert entryId != null
		assert entryId.toString().length() > 0
		def entryConn = EntryStoreClient.getRequest('/' + contextId + '/entry/' + entryId)
		if (entryConn.getResponseCode() == HTTP_OK) {
			assert entryConn.getContentType().contains('application/json')
			def entryRespJson = JSON_PARSER.parseText(entryConn.getInputStream().text)
			assert entryRespJson['entryId'] != null
			return entryRespJson['entryId'].toString()
		} else if (entryConn.getResponseCode() == HTTP_NOT_FOUND) {
			return createEntry(contextId, params, body)
		} else {
			assert false // unexpected response
		}
	}

	/**
	 *
	 * @param contextId under which to create the entry
	 * @param params key-value map which will be send in the request URL, e.g. [entrytype: 'link', resource: '...Url...', id: 'entryId']
	 * @param body key-value map which will be send in the request body, e.g. [resource: 'someText']
	 * @return created entry ID
	 */
	def static createEntry(String contextId, Map params, Map body = [:]) {
		def bodyJson = JsonOutput.toJson(body)
		def connection = EntryStoreClient.postRequest('/' + contextId + convertMapToQueryParams(params), bodyJson)
		assert connection.getResponseCode() == HTTP_CREATED
		assert connection.getContentType().contains('application/json')
		def responseJson = JSON_PARSER.parseText(connection.getInputStream().text)
		assert responseJson['entryId'] != null
		assert responseJson['entryId'].toString().length() > 0
		return responseJson['entryId'].toString()
	}

	/** Creates a self-deleting temp file with the given binary content. */
	protected static File createTempBinaryFile(String prefix, String suffix, byte[] content) {
		def file = File.createTempFile(prefix, suffix)
		file.deleteOnExit()
		file.withOutputStream { it.write(content) }
		return file
	}

	Map getSolrStatus() {
		def connection = EntryStoreClient.getRequest('/management/status/extended')
		assert connection.getResponseCode() == HTTP_OK
		def responseJson = JSON_PARSER.parseText(connection.getInputStream().text)
		assert responseJson?.solr != null : "Missing 'solr' field in /management/status/extended response"
		return responseJson.solr as Map
	}

	private static final Closure<Boolean> SOLR_IDLE = { Map status ->
		status.postQueueSize == 0 && (status.indexingContexts as Collection)?.isEmpty()
	}

	def waitForSolrProcessing() {
		await()
			.conditionEvaluationListener(new ConditionEvaluationLogger(log::info))
			.pollInterval(50, TimeUnit.MILLISECONDS)
			.atMost(30, TimeUnit.SECONDS)
			// separate supplier and predicate for better await logging
			.until({ getSolrStatus() }, SOLR_IDLE)
	}

	/** Polls an admin search until the query matches exactly one document; commitWithin lets the searcher lag. */
	protected void awaitIndexed(String query) {
		waitForSolrProcessing()
		await()
			.pollInterval(200, TimeUnit.MILLISECONDS)
			.atMost(15, TimeUnit.SECONDS)
			.until {
				def conn = EntryStoreClient.getRequest(
					'/search' + convertMapToQueryParams([type: 'solr', query: query]))
				conn.getResponseCode() == HTTP_OK && JSON_PARSER.parseText(conn.inputStream.text)['results'] == 1
			}
	}

	/**
	 * Polls an admin search until it counts the expected hits: waitForSolrProcessing only proves the post queue
	 * drained, and commitWithin lets the searcher lag behind it.
	 */
	def awaitAdminSearchCount(String query, int expected) {
		waitForSolrProcessing()
		await()
			.pollInterval(200, TimeUnit.MILLISECONDS)
			.atMost(15, TimeUnit.SECONDS)
			.until {
				def conn = EntryStoreClient.getRequest('/search' + convertMapToQueryParams([type: 'solr', query: query]))
				conn.getResponseCode() == HTTP_OK && JSON_PARSER.parseText(conn.inputStream.text)['results'] == expected
			}
	}

	/** The string field the indexer writes a predicate's literals to (SolrSearchIndex.addGenericMetadataFields). */
	static String literalField(String predicateIri) {
		return 'metadata.predicate.literal_s.' + Hashing.hash(predicateIri, HashType.MD5).substring(0, 8)
	}

	/** A facet's buckets of a /search response as name to count; the facet.missing bucket has the name null. */
	static Map bucketsOf(Object searchResponse, String field) {
		def facetField = searchResponse['facetFields'].find { it['name'] == field }
		assert facetField != null: 'no facet field ' + field + ' in the response'
		return facetField['values'].collectEntries { [(it['name']): it['count']] }
	}

	/**
	 * Starts a lifecycle-owned EntryStore app for specs that need non-default args, prepending the
	 * shared Solr URL and upholding invariant #2 (sets appStarted=true, see the comment on it).
	 * Callers stop the shared app via stopPreexistingAppIfRunning() first; per-spec infrastructure
	 * (GreenMail, Keycloak) stays in the callers.
	 */
	protected static void startOwnedApp(List<String> extraArgs) {
		assert appInstance == null: 'call stopPreexistingAppIfRunning() before startOwnedApp'
		def args = (['--entrystore.solr.url=http://localhost:' + solrContainer.getSolrPort() + '/solr/entrystore-core']
			+ extraArgs) as String[]
		appInstance = SpringApplication.run(EntryStoreApplicationSpringBoot.class, args)
		appStarted = true
	}

	protected static void stopPreexistingAppIfRunning() {
		if (appInstance != null) {
			log.info('Stopping pre-existing ES instance')
			try {
				appInstance.close()
			} finally {
				appInstance = null
				EntryStoreClient.cleanCookies()
			}
		}
	}
}
