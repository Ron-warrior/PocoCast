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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AirplayTxtTest {

    private val appleTv = mapOf(
        "model" to "AppleTV14,1",
        "osvers" to "26.0",
        "deviceid" to "AA:BB:CC:DD:EE:FF",
        "features" to "0x4A7FCA00,0x3C356BD0",
        "srcvers" to "870.14.1"
    )

    @Test
    fun readsAppleTvFields() {
        val txt = AirplayTxt.parseTxt(appleTv)
        assertEquals("AppleTV14,1", AirplayTxt.modelOf(txt))
        assertEquals("26.0", AirplayTxt.osVersionOf(txt))
        assertEquals("AA:BB:CC:DD:EE:FF", AirplayTxt.deviceIdOf(txt))
        assertEquals("0x4A7FCA00,0x3C356BD0", AirplayTxt.featuresOf(txt))
        assertTrue(AirplayTxt.isAppleTv(txt, "Living Room"))
    }

    @Test
    fun acceptsShortAliases() {
        val txt = AirplayTxt.parseTxt(mapOf("am" to "AppleTV11,1", "osv" to "17.5", "ft" to "0x1234"))
        assertEquals("AppleTV11,1", AirplayTxt.modelOf(txt))
        assertEquals("17.5", AirplayTxt.osVersionOf(txt))
        assertEquals("0x1234", AirplayTxt.featuresOf(txt))
        assertTrue(AirplayTxt.isAppleTv(txt))
    }

    @Test
    fun parsesByteAttributes() {
        val txt = AirplayTxt.parseTxtBytes(
            mapOf(
                "model" to "AppleTV6,2".toByteArray(),
                "deviceid" to "11:22:33:44:55:66".toByteArray()
            )
        )
        assertEquals("AppleTV6,2", AirplayTxt.modelOf(txt))
        assertEquals("11:22:33:44:55:66", AirplayTxt.deviceIdOf(txt))
    }

    @Test
    fun trimsKeysAndValuesAndDropsEmptyKeys() {
        val txt = AirplayTxt.parseTxt(mapOf(" model. " to " AppleTV14,1 ", " " to "ignored", "osvers" to null))
        assertEquals(mapOf("model" to "AppleTV14,1", "osvers" to ""), txt)
    }

    @Test
    fun missingFieldsAreEmpty() {
        val txt = AirplayTxt.parseTxt(null)
        assertTrue(txt.isEmpty())
        assertEquals("", AirplayTxt.modelOf(txt))
        assertEquals("", AirplayTxt.osVersionOf(txt))
        assertEquals("", AirplayTxt.deviceIdOf(txt))
        assertEquals("", AirplayTxt.featuresOf(txt))
        assertFalse(AirplayTxt.isAppleTv(txt, "Living Room"))
    }

    @Test
    fun nameIsOnlyAFallbackWhenModelIsMissing() {
        assertTrue(AirplayTxt.isAppleTv(emptyMap(), "Apple TV"))
        assertFalse(AirplayTxt.isAppleTv(mapOf("model" to "AudioAccessory5,1"), "Apple TV"))
        assertFalse(AirplayTxt.isAppleTv(emptyMap(), "Sonos"))
    }
}
