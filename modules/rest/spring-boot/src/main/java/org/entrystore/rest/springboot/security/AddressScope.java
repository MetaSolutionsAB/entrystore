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

import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;

/**
 * Classifies the address an outbound request would connect to. The ranges follow the IANA IPv4 and IPv6
 * Special-Purpose Address Registries, plus multicast, with these deviations: {@code 192.0.0.0/24} and
 * {@code 2001::/23} are reserved as whole blocks, including the anycast and service sub-blocks IANA marks globally
 * reachable, none of which serves HTTP; 6to4 ({@code 2002::/16}, {@code 192.88.99.0/24}) and Teredo
 * ({@code 2001::/32}) are reserved because they tunnel to arbitrary IPv4 addresses. NAT64 ({@code 64:ff9b::/96})
 * and IPv4-mapped addresses are classified by the IPv4 address they embed. Any other IPv6 address outside global
 * unicast {@code 2000::/3} that is not private is reserved, so blocks allocated there later are reserved too.
 */
enum AddressScope {

	/** Globally reachable. */
	PUBLIC,

	/**
	 * Loopback, private-use, shared ({@code 100.64.0.0/10}), link-local, unique-local ({@code fc00::/7}) and
	 * deprecated site-local ({@code fec0::/10}) addresses: reachable only inside the server's own networks.
	 */
	PRIVATE,

	/**
	 * Unspecified, "this network", multicast, broadcast, documentation, benchmarking, protocol-assignment,
	 * transition and otherwise reserved addresses.
	 */
	RESERVED;

	private static final List<Cidr> PRIVATE_IPV4 = Cidr.parseAll(
			"10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8", "169.254.0.0/16", "100.64.0.0/10");

	private static final List<Cidr> RESERVED_IPV4 = Cidr.parseAll(
			"0.0.0.0/8", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "198.18.0.0/15", "198.51.100.0/24",
			"203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4");

	private static final Cidr NAT64 = Cidr.parse("64:ff9b::/96");

	private static final List<Cidr> PRIVATE_IPV6 = Cidr.parseAll("::1/128", "fc00::/7", "fe80::/10", "fec0::/10");

	private static final Cidr GLOBAL_UNICAST = Cidr.parse("2000::/3");

	private static final List<Cidr> RESERVED_GLOBAL_UNICAST = Cidr.parseAll(
			"2001::/23", "2001:db8::/32", "2002::/16", "3fff::/20");

	static AddressScope of(InetAddress address) {
		byte[] bytes = address.getAddress();
		return bytes.length == 4 ? ofIpv4(bytes) : ofIpv6(bytes);
	}

	private static AddressScope ofIpv4(byte[] address) {
		if (anyContains(PRIVATE_IPV4, address)) {
			return PRIVATE;
		}
		return anyContains(RESERVED_IPV4, address) ? RESERVED : PUBLIC;
	}

	private static AddressScope ofIpv6(byte[] address) {
		if (isIpv4Mapped(address) || NAT64.contains(address)) {
			return ofIpv4(Arrays.copyOfRange(address, 12, 16));
		}
		if (anyContains(PRIVATE_IPV6, address)) {
			return PRIVATE;
		}
		return GLOBAL_UNICAST.contains(address) && !anyContains(RESERVED_GLOBAL_UNICAST, address) ? PUBLIC : RESERVED;
	}

	/**
	 * {@code ::ffff:0:0/96}, matched on the bytes because {@link InetAddress#ofLiteral} turns that prefix into an
	 * IPv4 address. A resolver may still return such an address as an {@code Inet6Address}.
	 */
	private static boolean isIpv4Mapped(byte[] address) {
		for (int i = 0; i < 10; i++) {
			if (address[i] != 0) {
				return false;
			}
		}
		return address[10] == (byte) 0xff && address[11] == (byte) 0xff;
	}

	private static boolean anyContains(List<Cidr> ranges, byte[] address) {
		return ranges.stream().anyMatch(range -> range.contains(address));
	}

	private record Cidr(byte[] network, int prefixLength) {

		static List<Cidr> parseAll(String... cidrs) {
			return Arrays.stream(cidrs).map(Cidr::parse).toList();
		}

		static Cidr parse(String cidr) {
			int slash = cidr.indexOf('/');
			return new Cidr(InetAddress.ofLiteral(cidr.substring(0, slash)).getAddress(),
					Integer.parseInt(cidr.substring(slash + 1)));
		}

		boolean contains(byte[] address) {
			if (address.length != network.length) {
				return false;
			}
			int fullBytes = prefixLength / 8;
			if (!Arrays.equals(address, 0, fullBytes, network, 0, fullBytes)) {
				return false;
			}
			int remainingBits = prefixLength % 8;
			if (remainingBits == 0) {
				return true;
			}
			int mask = (0xff << (8 - remainingBits)) & 0xff;
			return ((address[fullBytes] ^ network[fullBytes]) & mask) == 0;
		}
	}
}
