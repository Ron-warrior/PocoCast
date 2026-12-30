// Copyright (C) 2026 Ron-warrior
// This file is part of PocoCast.
// PocoCast is free software: you can redistribute it and/or modify it under the
// terms of the GNU General Public License as published by the Free Software
// Foundation, either version 3 of the License, or (at your option) any later version.
// PocoCast is distributed in the hope that it will be useful, but WITHOUT ANY
// WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR
// A PARTICULAR PURPOSE. See the GNU General Public License for more details.
// You should have received a copy of the GNU General Public License along with
// PocoCast. If not, see <https://www.gnu.org/licenses/>.

package com.pococast.airplay.discovery

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Picks the phone's LAN address that can reach a given receiver.
 *
 * Phones with Wi-Fi, mobile data and a hotspot can have several IPv4
 * addresses. The receiver fetches our media URL, so the address must be on a
 * network the receiver can route to. The strongest guess is the address in the
 * same /24 as the receiver; if none matches, any private non-link-local
 * address beats failing the cast.
 */
object LanAddress {

    fun pickLanIpForTarget(candidates: List<String>, target: String): String? {
        val usable = candidates
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("169.254.") && !it.startsWith("127.") }
        val targetPrefix = ipv4Prefix24(target)
        if (targetPrefix != null) {
            usable.firstOrNull { ipv4Prefix24(it) == targetPrefix }?.let { return it }
        }
        return usable.firstOrNull()
    }

    /** All non-loopback IPv4 addresses of this phone, in interface order. */
    fun localIpv4Addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress }
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    private fun ipv4Prefix24(address: String): String? {
        val parts = address.trim().split('.')
        if (parts.size != 4) return null
        val octets = parts.map { it.toIntOrNull() ?: return null }
        if (octets.any { it !in 0..255 }) return null
        return octets[0].toString() + "." + octets[1] + "." + octets[2]
    }
}
