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

import org.entrystore.rest.springboot.configuration.ProxyProperties;
import org.entrystore.rest.springboot.configuration.ProxyPropertiesFixture;
import org.entrystore.rest.springboot.model.exception.BadRequestException;
import org.entrystore.rest.springboot.model.exception.ForbiddenException;
import org.entrystore.rest.springboot.security.SsrfValidator.Origin;
import org.entrystore.rest.springboot.security.SsrfValidator.ValidatedTarget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.unit.DataSize;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SsrfValidatorTest {

	static {
		// Surefire's argLine sets this too; repeated here so the tests also pass when run from an IDE
		System.setProperty("sun.net.http.allowRestrictedHeaders", "true");
	}

	private SsrfValidator validator;

	private final Map<String, List<InetAddress>> dns = new HashMap<>();

	@BeforeEach
	void setUp() {
		validator = new SsrfValidator(ProxyPropertiesFixture.defaults(), new MockEnvironment(), null);
		validator.setProxyHostWhitelist(Set.of());
		validator.setDeleteOriginWhitelist(Set.of());
		validator.setRowstoreOrigin(null);
		validator.setHostResolver(this::lookUpStubbedDns);
		resolves("example.com", "93.184.216.34");
		resolves("localhost", "127.0.0.1", "::1");
	}

	private void resolves(String host, String... literals) {
		dns.put(host, Arrays.stream(literals).map(InetAddress::ofLiteral).toList());
	}

	private InetAddress[] lookUpStubbedDns(String host) throws UnknownHostException {
		List<InetAddress> addresses = dns.get(host);
		if (addresses == null) {
			throw new UnknownHostException(host);
		}
		return addresses.toArray(InetAddress[]::new);
	}

	@Test
	void init_wiresEachTrustSetToItsOwnSetting() {
		// Every other test here bypasses init() via the package-private setters, so this is the one place
		// pinning that init() reads each trust set from ITS setting: if deleteOriginWhitelist were wired
		// to the local whitelist, every proxy-GET-whitelisted host would silently become a trusted
		// remote-resource DELETE origin — and the ITs configure neither the delete whitelist nor a
		// rowstore URL, so nothing else would fail.
		var environment = new MockEnvironment()
				.withProperty("entrystore.proxy.whitelist.local.1", "Cache.Internal")
				.withProperty("entrystore.proxy.whitelist.local.2", " ")
				.withProperty("entrystore.proxy.whitelist.anonymous.1", "guest.example")
				.withProperty("entrystore.proxy.remote-resource.delete.whitelist.1", "http://rowstore.internal:8282");
		var wired = new SsrfValidator(ProxyPropertiesFixture.defaults(), environment, "https://rowstore.example:9000/");

		wired.init();

		assertEquals(Set.of("cache.internal"), ReflectionTestUtils.getField(wired, "proxyHostWhitelist"));
		assertEquals(Set.of(new Origin("http", "rowstore.internal", 8282)),
				ReflectionTestUtils.getField(wired, "deleteOriginWhitelist"));
		assertEquals(new Origin("https", "rowstore.example", 9000),
				ReflectionTestUtils.getField(wired, "rowstoreOrigin"));
	}

	@Test
	void validateForProxy_httpScheme_noException() {
		assertDoesNotThrow(() -> validator.validateForProxy("http://example.com"));
	}

	@Test
	void validateForProxy_httpsScheme_noException() {
		assertDoesNotThrow(() -> validator.validateForProxy("https://example.com"));
	}

	@Test
	void validateForProxy_ftpScheme_throwsBadRequest() {
		assertThrows(BadRequestException.class, () -> validator.validateForProxy("ftp://example.com"));
	}

	@Test
	void validateForProxy_fileScheme_throwsBadRequest() {
		assertThrows(BadRequestException.class, () -> validator.validateForProxy("file:///etc/passwd"));
	}

	@Test
	void validateForProxy_noScheme_throwsBadRequest() {
		assertThrows(BadRequestException.class, () -> validator.validateForProxy("example.com/path"));
	}

	@Test
	void validateForProxy_malformedUrl_throwsBadRequest() {
		assertThrows(BadRequestException.class, () -> validator.validateForProxy("://bad"));
	}

	@Test
	void validateForProxy_userinfo_throwsBadRequest() {
		assertThrows(BadRequestException.class,
				() -> validator.validateForProxy("http://user:pass@example.com/path"));
	}

	@Test
	void validateForProxy_userinfoUsernameOnly_throwsBadRequest() {
		assertThrows(BadRequestException.class,
				() -> validator.validateForProxy("http://user@example.com/path"));
	}

	@Test
	void validateForProxy_publicHostname_returnsTarget() {
		ValidatedTarget target = validator.validateForProxy("http://example.com");
		assertEquals(InetAddress.ofLiteral("93.184.216.34"), target.resolved());
		assertEquals("example.com", target.host());
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', textBlock = """
			unique-local                  | fd00::1234
			shared address space          | 100.100.100.200
			private-use                   | 10.0.0.1
			NAT64 of a link-local address | 64:ff9b::169.254.169.254
			""")
	void validateForProxy_hostResolvingToPrivateAddress_throwsForbidden(String description, String address) {
		resolves("internal.example.com", address);
		ForbiddenException thrown = assertThrows(ForbiddenException.class,
				() -> validator.validateForProxy("http://internal.example.com/"));
		assertTrue(thrown.getMessage().contains("disallowed address"));
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', textBlock = """
			unique-local         | fd00::1234
			shared address space | 100.64.0.1
			private-use          | 10.0.0.1
			loopback             | 127.0.0.1
			""")
	void validateForProxy_whitelistedHostResolvingToPrivateAddress_returnsTarget(String description, String address) {
		validator.setProxyHostWhitelist(Set.of("internal.example.com"));
		resolves("internal.example.com", address);
		ValidatedTarget target = validator.validateForProxy("http://internal.example.com/");
		assertEquals(InetAddress.ofLiteral(address), target.resolved());
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', textBlock = """
			this network  | 0.0.0.1
			benchmarking  | 198.18.0.1
			documentation | 2001:db8::1
			multicast     | ff02::1
			""")
	void validateForProxy_whitelistedHostResolvingToReservedAddress_throwsForbidden(String description,
			String address) {
		validator.setProxyHostWhitelist(Set.of("internal.example.com"));
		resolves("internal.example.com", address);
		ForbiddenException thrown = assertThrows(ForbiddenException.class,
				() -> validator.validateForProxy("http://internal.example.com/"));
		assertTrue(thrown.getMessage().contains("disallowed address"));
	}

	@Test
	void validateForProxy_hostResolvingToPublicAndPrivateAddresses_throwsForbidden() {
		resolves("mixed.example.com", "93.184.216.34", "fd00::1234");
		ForbiddenException thrown = assertThrows(ForbiddenException.class,
				() -> validator.validateForProxy("http://mixed.example.com/"));
		assertTrue(thrown.getMessage().contains("disallowed address"));
	}

	@Test
	void validateForProxy_localhost_notWhitelisted_throwsForbidden() {
		assertThrows(ForbiddenException.class, () -> validator.validateForProxy("http://localhost"));
	}

	@Test
	void validateForProxy_localhost_whitelisted_returnsTarget() {
		validator.setProxyHostWhitelist(Set.of("localhost"));
		ValidatedTarget target = validator.validateForProxy("http://localhost");
		assertTrue(target.resolved().isLoopbackAddress());
	}

	@Test
	void validateForProxy_ipv4Literal_throwsForbidden() {
		assertThrows(ForbiddenException.class, () -> validator.validateForProxy("http://192.168.1.1"));
	}

	@Test
	void validateForProxy_numericIpv4_throwsForbidden() {
		assertThrows(ForbiddenException.class, () -> validator.validateForProxy("http://2130706433"));
	}

	@Test
	void validateForProxy_ipv6_throwsForbidden() {
		assertThrows(ForbiddenException.class, () -> validator.validateForProxy("http://[::1]/"));
	}

	@Test
	void validateForProxy_localDomain_throwsForbidden() {
		assertThrows(ForbiddenException.class, () -> validator.validateForProxy("http://myhost.local"));
	}

	@Test
	void validateForProxy_unresolvableHost_throwsForbidden() {
		assertThrows(ForbiddenException.class,
				() -> validator.validateForProxy("http://definitely-not-a-real-host-xyz123.invalid"));
	}

	@Test
	void validateForDelete_publicHostname_returnsTarget() {
		ValidatedTarget target = validator.validateForDelete("http://example.com/x");
		assertEquals(InetAddress.ofLiteral("93.184.216.34"), target.resolved());
		assertEquals("example.com", target.host());
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', textBlock = """
			unique-local                  | fd00::1234
			shared address space          | 100.100.100.200
			private-use                   | 10.0.0.1
			NAT64 of a link-local address | 64:ff9b::169.254.169.254
			""")
	void validateForDelete_hostResolvingToPrivateAddress_throwsForbidden(String description, String address) {
		resolves("internal.example.com", address);
		ForbiddenException thrown = assertThrows(ForbiddenException.class,
				() -> validator.validateForDelete("http://internal.example.com/x"));
		assertTrue(thrown.getMessage().contains("disallowed address"));
	}

	@Test
	void validateForDelete_trustedOriginResolvingToPrivateAddress_returnsTarget() {
		validator.setDeleteOriginWhitelist(Set.of(new Origin("http", "rowstore.internal", 8282)));
		resolves("rowstore.internal", "fd00::1234");
		ValidatedTarget target = validator.validateForDelete("http://rowstore.internal:8282/datasets/foo");
		assertEquals(InetAddress.ofLiteral("fd00::1234"), target.resolved());
	}

	@Test
	void validateForDelete_trustedOriginResolvingToReservedAddress_throwsForbidden() {
		validator.setDeleteOriginWhitelist(Set.of(new Origin("http", "rowstore.internal", 8282)));
		resolves("rowstore.internal", "0.0.0.1");
		ForbiddenException thrown = assertThrows(ForbiddenException.class,
				() -> validator.validateForDelete("http://rowstore.internal:8282/datasets/foo"));
		assertTrue(thrown.getMessage().contains("disallowed address"));
	}

	@Test
	void validateForDelete_localhost_explicitOriginWhitelist_returnsTarget() {
		validator.setDeleteOriginWhitelist(Set.of(new Origin("http", "localhost", 8282)));
		ValidatedTarget target = validator.validateForDelete("http://localhost:8282/datasets/foo");
		assertTrue(target.resolved().isLoopbackAddress());
	}

	@Test
	void validateForDelete_defaultPort_implicitInUrl_matchesExplicit80Whitelist() {
		// Whitelist holds explicit :80; request URL omits the port. Origin canonicalization
		// must collapse them so the trust check matches.
		validator.setDeleteOriginWhitelist(Set.of(new Origin("http", "localhost", 80)));
		ValidatedTarget target = validator.validateForDelete("http://localhost/x");
		assertTrue(target.resolved().isLoopbackAddress());
	}

	@Test
	void validateForDelete_defaultPort_explicitInUrl_matchesImplicitWhitelist() {
		// Symmetric: whitelist holds implicit port (parsed via parseOrigin canonicalizes to :80);
		// request URL has explicit :80.
		Origin canonical = SsrfValidator.parseOrigin("http://localhost");
		validator.setDeleteOriginWhitelist(Set.of(canonical));
		ValidatedTarget target = validator.validateForDelete("http://localhost:80/x");
		assertTrue(target.resolved().isLoopbackAddress());
	}

	@Test
	void validateForDelete_localhost_portMismatch_throwsForbidden() {
		validator.setDeleteOriginWhitelist(Set.of(new Origin("http", "localhost", 8282)));
		assertThrows(ForbiddenException.class,
				() -> validator.validateForDelete("http://localhost:22/x"));
	}

	@Test
	void validateForDelete_localhost_rowstoreAutoTrust_returnsTarget() {
		validator.setRowstoreOrigin(new Origin("http", "localhost", 8282));
		ValidatedTarget target = validator.validateForDelete("http://localhost:8282/datasets/foo");
		assertTrue(target.resolved().isLoopbackAddress());
	}

	@Test
	void validateForDelete_localhost_rowstoreOriginMismatch_throwsForbidden() {
		validator.setRowstoreOrigin(new Origin("http", "localhost", 8282));
		assertThrows(ForbiddenException.class,
				() -> validator.validateForDelete("http://localhost:22/x"));
	}

	@Test
	void validateForDelete_httpsWhitelist_skipsBlacklistButFailsAtDns() {
		// rowstore.internal does not resolve; the DNS message proves the trust check skipped the
		// blacklist (a blacklist hit would yield a different message).
		validator.setDeleteOriginWhitelist(Set.of(new Origin("https", "rowstore.internal", 8443)));
		ForbiddenException thrown = assertThrows(ForbiddenException.class,
				() -> validator.validateForDelete("https://rowstore.internal:8443/x"));
		assertTrue(thrown.getMessage().contains("cannot be resolved"));
	}

	@Test
	void validateForDelete_ipv4Literal_noTrust_throwsForbidden() {
		assertThrows(ForbiddenException.class,
				() -> validator.validateForDelete("http://127.0.0.1/x"));
	}

	@Test
	void validateForDelete_malformedUrl_throwsBadRequest() {
		assertThrows(BadRequestException.class, () -> validator.validateForDelete("://bad"));
	}

	@Test
	void parseOrigin_defaultPortNormalization_httpAndExplicit80Equal() {
		Origin a = SsrfValidator.parseOrigin("http://example.com");
		Origin b = SsrfValidator.parseOrigin("http://example.com:80");
		assertEquals(a, b);
		assertEquals(80, a.port());
	}

	@Test
	void parseOrigin_defaultPortNormalization_httpsAndExplicit443Equal() {
		Origin a = SsrfValidator.parseOrigin("https://example.com");
		Origin b = SsrfValidator.parseOrigin("https://example.com:443");
		assertEquals(a, b);
		assertEquals(443, a.port());
	}

	@Test
	void parseOrigin_schemeAndHostLowercased() {
		Origin o = SsrfValidator.parseOrigin("HTTP://Example.COM:8282/path");
		assertEquals("http", o.scheme());
		assertEquals("example.com", o.host());
		assertEquals(8282, o.port());
	}

	@Test
	void parseOrigin_explicitNonDefaultPortPreserved() {
		Origin o = SsrfValidator.parseOrigin("http://example.com:8080");
		assertEquals(8080, o.port());
	}

	@Test
	void parseOrigin_malformedInput_returnsNull() {
		assertNull(SsrfValidator.parseOrigin("not a url"));
		assertNull(SsrfValidator.parseOrigin(""));
		assertNull(SsrfValidator.parseOrigin(null));
		assertNull(SsrfValidator.parseOrigin("ftp:no-host-here"));
	}

	@Test
	void openPinnedConnection_ipv4_buildsLiteralHostUri() throws Exception {
		InetAddress ipv4 = Inet4Address.getByAddress("example.com",
				new byte[]{(byte) 93, (byte) 184, (byte) 216, (byte) 34});
		HttpURLConnection conn = validator.openPinnedConnection(
				new URI("http://example.com/path?q=1"), ipv4);
		try {
			assertEquals("93.184.216.34", conn.getURL().getHost());
			assertEquals("/path", conn.getURL().getPath());
		} finally {
			conn.disconnect();
		}
	}

	@Test
	void openPinnedConnection_ipv6_bracketedInUri() throws Exception {
		// InetAddress.getByAddress(byte[]) gives a scope-less IPv6 address;
		// using Inet6Address.getByAddress(host, bytes, scopeId) would add a `%scopeId` suffix.
		InetAddress ipv6 = InetAddress.getByAddress(
				new byte[]{0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x01});
		HttpURLConnection conn = validator.openPinnedConnection(
				new URI("http://example.com/path"), ipv6);
		try {
			assertEquals("[2001:db8:0:0:0:0:0:1]", conn.getURL().getHost());
		} finally {
			conn.disconnect();
		}
	}

	@Test
	void openPinnedConnection_appliesEachConfiguredTimeoutToItsOwnSetting() throws Exception {
		// Distinct values, so swapping the two setters at the call site fails here rather than passing
		// on symmetry — and so a seconds/milliseconds slip in the *Millis() accessors is visible.
		SsrfValidator configured = new SsrfValidator(
				new ProxyProperties(DataSize.ofMegabytes(10), 15, Duration.ofSeconds(7), Duration.ofSeconds(11)),
				new MockEnvironment(),
				null);
		InetAddress ipv4 = Inet4Address.getByAddress("example.com",
				new byte[]{(byte) 93, (byte) 184, (byte) 216, (byte) 34});

		HttpURLConnection conn = configured.openPinnedConnection(new URI("http://example.com/path"), ipv4);

		try {
			assertEquals(7_000, conn.getConnectTimeout());
			assertEquals(11_000, conn.getReadTimeout());
		} finally {
			conn.disconnect();
		}
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', textBlock = """
			space in path  | http://a.se/a%20b            | 1.2.3.4     | http://1.2.3.4/a%20b
			slash in query | http://a.se/wms?q=x%2Fy      | 1.2.3.4     | http://1.2.3.4/wms?q=x%2Fy
			percent, port  | https://a.se:8443/p%25?r=%25 | 1.2.3.4     | https://1.2.3.4:8443/p%25?r=%25
			IPv6, fragment | http://a.se/a%20b?c=%26#frag | 2001:db8::1 | http://[2001:db8:0:0:0:0:0:1]/a%20b?c=%26
			no path        | http://a.se                  | 1.2.3.4     | http://1.2.3.4
			""")
	void buildPinnedUri_keepsEscapesUnchanged(String description, String original, String ip, String expected)
			throws Exception {
		URI pinned = SsrfValidator.buildPinnedUri(new URI(original), InetAddress.getByName(ip));
		assertEquals(expected, pinned.toString());
	}

	@Test
	void openPinnedConnection_https_unconnectedSocketIsPlain() throws Exception {
		SSLSocketFactory factory = openPinnedHttpsFactory();
		try (Socket socket = factory.createSocket()) {
			assertFalse(socket instanceof SSLSocket);
		}
	}

	@Test
	void openPinnedConnection_https_layeredSocketVerifiesOriginalHostname() throws Exception {
		SSLSocketFactory factory = openPinnedHttpsFactory();
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
			 Socket plain = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
			 Socket layered = factory.createSocket(plain, "93.184.216.34", 443, true)) {
			SSLSocket ssl = assertInstanceOf(SSLSocket.class, layered);
			assertEquals("HTTPS", ssl.getSSLParameters().getEndpointIdentificationAlgorithm());
			assertEquals(List.of(new SNIHostName("example.com")), ssl.getSSLParameters().getServerNames());
		}
	}

	@Test
	void openPinnedConnection_https_hostNameOverloadsThrowIOException() throws Exception {
		SSLSocketFactory factory = openPinnedHttpsFactory();
		assertThrows(SocketException.class, () -> factory.createSocket("example.com", 443));
		assertThrows(SocketException.class,
				() -> factory.createSocket("example.com", 443, InetAddress.getLoopbackAddress(), 0));
	}

	@Test
	void openPinnedConnection_setsOriginalHostWithNonDefaultPort() throws Exception {
		HttpURLConnection conn = validator.openPinnedConnection(new URI("https://example.com:8443/path"),
				InetAddress.getByName("93.184.216.34"));
		assertEquals("example.com:8443", conn.getRequestProperty("Host"));
	}

	@Test
	void isHostHeaderOverrideEffective_withRestrictedHeadersAllowed_returnsTrue() {
		assertTrue(SsrfValidator.isHostHeaderOverrideEffective());
	}

	@Test
	void setHostHeader_connectionDroppingHost_throwsIOException() throws Exception {
		// Behaves like HttpURLConnection without sun.net.http.allowRestrictedHeaders
		HttpURLConnection droppingHost = new HttpURLConnection(new URI("http://93.184.216.34/").toURL()) {
			@Override
			public void setRequestProperty(String key, String value) {
			}

			@Override
			public void connect() {
			}

			@Override
			public void disconnect() {
			}

			@Override
			public boolean usingProxy() {
				return false;
			}
		};
		assertThrows(IOException.class, () -> SsrfValidator.setHostHeader(droppingHost, "example.com"));
	}

	@Test
	void openPinnedConnection_https_keepsDefaultHostnameVerifier() throws Exception {
		// A custom verifier makes the JDK check the URL host (the pinned IP) instead of the handshake result
		InetAddress ipv4 = Inet4Address.getByAddress("example.com",
				new byte[]{(byte) 93, (byte) 184, (byte) 216, (byte) 34});
		HttpsURLConnection conn = (HttpsURLConnection) validator.openPinnedConnection(
				new URI("https://example.com/path"), ipv4);
		assertSame(HttpsURLConnection.getDefaultHostnameVerifier(), conn.getHostnameVerifier());
	}

	private SSLSocketFactory openPinnedHttpsFactory() throws Exception {
		InetAddress ipv4 = Inet4Address.getByAddress("example.com",
				new byte[]{(byte) 93, (byte) 184, (byte) 216, (byte) 34});
		HttpURLConnection conn = validator.openPinnedConnection(new URI("https://example.com/path"), ipv4);
		assertEquals("93.184.216.34", conn.getURL().getHost());
		return assertInstanceOf(HttpsURLConnection.class, conn).getSSLSocketFactory();
	}
}
