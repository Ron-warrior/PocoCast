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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanAddressTest {

    @Test
    fun prefersSameSlash24AsTarget() {
        val picked = LanAddress.pickLanIpForTarget(
            listOf("192.168.1.23", "10.0.0.5", "172.16.4.9"),
            "10.0.0.88"
        )
        assertEquals("10.0.0.5", picked)
    }

    @Test
    fun skipsLinkLocalAndLoopbackWhenAnotherAddressExists() {
        val picked = LanAddress.pickLanIpForTarget(
            listOf("169.254.3.4", "127.0.0.1", "192.168.43.10"),
            "192.168.43.1"
        )
        assertEquals("192.168.43.10", picked)
    }

    @Test
    fun fallsBackToFirstUsableAddressWhenNoSubnetMatch() {
        val picked = LanAddress.pickLanIpForTarget(
            listOf("169.254.3.4", "10.1.2.3", "192.168.0.9"),
            "172.20.10.1"
        )
        assertEquals("10.1.2.3", picked)
    }

    @Test
    fun returnsNullWhenNothingIsUsable() {
        assertNull(LanAddress.pickLanIpForTarget(emptyList(), "192.168.1.2"))
        assertNull(LanAddress.pickLanIpForTarget(listOf("169.254.1.1", "127.0.0.1", " "), "192.168.1.2"))
    }

    @Test
    fun handlesIpv6OrHostNameTargetsWithoutCrashing() {
        val picked = LanAddress.pickLanIpForTarget(listOf("192.168.5.7"), "fe80::1")
        assertEquals("192.168.5.7", picked)
        val targetPrefixBug = LanAddress.pickLanIpForTarget(listOf("10.0.0.1"), "10.0.0.999")
        assertEquals("10.0.0.1", targetPrefixBug)
    }
}
