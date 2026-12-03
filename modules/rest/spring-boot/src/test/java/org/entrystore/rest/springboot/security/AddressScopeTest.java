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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Rows next to a range boundary pin its prefix length. */
class AddressScopeTest {

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', textBlock = """
			public IPv4                          | 93.184.216.34
			below 100.64.0.0/10                  | 100.63.255.255
			above 100.64.0.0/10                  | 100.128.0.0
			below 172.16.0.0/12                  | 172.15.255.255
			above 172.16.0.0/12                  | 172.32.0.0
			below 198.18.0.0/15                  | 198.17.255.255
			above 198.18.0.0/15                  | 198.20.0.0
			below 224.0.0.0/4                    | 223.255.255.255
			above 192.0.0.0/24                   | 192.0.1.1
			AS112, reachable per IANA            | 192.31.196.1
			start of 2000::/3                    | 2000::1
			public IPv6                          | 2606:4700::1
			above 2001::/23                      | 2001:200::1
			above 2002::/16                      | 2003::1
			above 3fff::/20                      | 3fff:1000::1
			AS112 IPv6, reachable per IANA       | 2620:4f:8000::1
			NAT64 of a public IPv4 address       | 64:ff9b::8.8.8.8
			""")
	void of_publicAddress_isPublic(String description, String literal) {
		assertEquals(AddressScope.PUBLIC, AddressScope.of(InetAddress.ofLiteral(literal)));
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', textBlock = """
			private-use 10.0.0.0/8               | 10.0.0.1
			end of 10.0.0.0/8                    | 10.255.255.255
			start of 172.16.0.0/12               | 172.16.0.0
			end of 172.16.0.0/12                 | 172.31.255.255
			private-use 192.168.0.0/16           | 192.168.1.1
			end of 192.168.0.0/16                | 192.168.255.255
			loopback                             | 127.0.0.1
			end of 127.0.0.0/8                   | 127.255.255.254
			link-local                           | 169.254.169.254
			start of 100.64.0.0/10               | 100.64.0.0
			shared address space                 | 100.100.100.200
			end of 100.64.0.0/10                 | 100.127.255.255
			IPv6 loopback                        | ::1
			start of fc00::/7                    | fc00::1
			unique-local                         | fd00::1234
			end of fc00::/7                      | fdff:ffff::1
			unique-local, ffff in bytes 10-11    | fd00::ffff:808:808
			IPv6 link-local                      | fe80::1
			end of fe80::/10                     | febf::1
			site-local                           | fec0::1
			end of fec0::/10                     | feff::1
			NAT64 of a private-use IPv4 address  | 64:ff9b::10.0.0.1
			""")
	void of_privateAddress_isPrivate(String description, String literal) {
		assertEquals(AddressScope.PRIVATE, AddressScope.of(InetAddress.ofLiteral(literal)));
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', textBlock = """
			unspecified IPv4                     | 0.0.0.0
			this network                         | 0.0.0.1
			end of 0.0.0.0/8                     | 0.255.255.255
			IETF protocol assignments            | 192.0.0.1
			documentation 192.0.2.0/24           | 192.0.2.1
			6to4 relay anycast                   | 192.88.99.1
			start of 198.18.0.0/15               | 198.18.0.0
			end of 198.18.0.0/15                 | 198.19.255.255
			documentation 198.51.100.0/24        | 198.51.100.1
			documentation 203.0.113.0/24         | 203.0.113.1
			start of 224.0.0.0/4                 | 224.0.0.0
			end of 224.0.0.0/4                   | 239.255.255.255
			start of 240.0.0.0/4                 | 240.0.0.0
			limited broadcast                    | 255.255.255.255
			unspecified IPv6                     | ::
			IPv4-compatible IPv6                 | ::7f00:1
			NAT64 of a this-network IPv4 address | 64:ff9b::0.0.0.1
			local-use NAT64                      | 64:ff9b:1::8.8.8.8
			outside 64:ff9b::/96                 | 64:ff9b::1:8.8.8.8
			discard-only                         | 100::1
			below 2000::/3                       | 1fff::1
			Teredo                               | 2001::1
			end of 2001::/23                     | 2001:1ff::1
			IPv6 benchmarking                    | 2001:2::1
			documentation 2001:db8::/32          | 2001:db8::1
			6to4                                 | 2002:a00:1::1
			documentation 3fff::/20              | 3fff::1
			end of 3fff::/20                     | 3fff:fff::1
			above 2000::/3                       | 4000::1
			segment routing                      | 5f00::1
			below fc00::/7                       | fbff::1
			between fc00::/7 and fe80::/10       | fe00::1
			IPv6 multicast                       | ff02::1
			""")
	void of_reservedAddress_isReserved(String description, String literal) {
		assertEquals(AddressScope.RESERVED, AddressScope.of(InetAddress.ofLiteral(literal)));
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource(delimiter = '|', textBlock = """
			public       | 93.184.216.34   | PUBLIC
			private-use  | 10.0.0.1        | PRIVATE
			loopback     | 127.0.0.1       | PRIVATE
			link-local   | 169.254.169.254 | PRIVATE
			this network | 0.0.0.1         | RESERVED
			""")
	void of_ipv4MappedInet6Address_isClassifiedByEmbeddedIpv4(String description, String ipv4, AddressScope expected)
			throws UnknownHostException {
		byte[] mapped = new byte[16];
		mapped[10] = (byte) 0xff;
		mapped[11] = (byte) 0xff;
		System.arraycopy(InetAddress.ofLiteral(ipv4).getAddress(), 0, mapped, 12, 4);
		// InetAddress.ofLiteral and getByName would return the mapped form as an Inet4Address
		Inet6Address address = Inet6Address.getByAddress(null, mapped, -1);

		assertEquals(expected, AddressScope.of(address));
	}
}
