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

package com.pococast.airplay.plist

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BinaryPlistTest {

    /**
     * `plistlib.dumps(sample, fmt=plistlib.FMT_BINARY, sort_keys=True)` from
     * python3 for the dictionary checked in [decodesPythonPlistlibSample].
     */
    private val pythonPlistHex =
        "62706c6973743030d90102030405060708090a0b0c0d0e0f10181954646174615864657669636549445f1014" +
            "69734d756c746953656c656374416972506c6179546e616d6554726174655f10167374617473436f6c6c65" +
            "6374696f6e456e61626c65645773747265616d735a74696d696e67506f727457756e69636f646544000102" +
            "ff5f101141413a42423a43433a44443a45453a46460958506f636f43617374233ff000000000000008a111" +
            "d31213141516175a636c69656e74555549445b636f6e74726f6c5479706554747970655431323334100110" +
            "821113886400630061006600e9081b202940454a636b767e839798a1aaabadb4bfcbd0d5d7d9dc00000000" +
            "00000101000000000000001a000000000000000000000000000000e5"

    @Test
    fun decodesPythonPlistlibSample() {
        val decoded = BinaryPlist.decode(hex(pythonPlistHex)) as Map<*, *>
        assertEquals("AA:BB:CC:DD:EE:FF", decoded["deviceID"])
        assertEquals(5000L, decoded["timingPort"])
        assertEquals(true, decoded["isMultiSelectAirPlay"])
        assertEquals(false, decoded["statsCollectionEnabled"])
        assertEquals(1.0, decoded["rate"])
        assertEquals("PocoCast", decoded["name"])
        assertArrayEquals(byteArrayOf(0, 1, 2, 0xFF.toByte()), decoded["data"] as ByteArray)
        assertEquals("café", decoded["unicode"])

        val streams = decoded["streams"] as List<*>
        assertEquals(1, streams.size)
        val stream = streams[0] as Map<*, *>
        assertEquals(130L, stream["type"])
        assertEquals(1L, stream["controlType"])
        assertEquals("1234", stream["clientUUID"])
    }

    @Test
    fun encodeThenDecodeRoundTripsAirPlayShapedBody() {
        val original = linkedMapOf<String, Any?>(
            "deviceID" to "AA:BB:CC:DD:EE:FF",
            "macAddress" to "AA:BB:CC:DD:EE:FF",
            "sessionUUID" to "7B0A0E0C-0D0B-4D0A-9A0B-0C0D0E0F1011",
            "sessionCorrelationUUID" to "11111111-2222-3333-4444-555555555555",
            "isMultiSelectAirPlay" to true,
            "timingProtocol" to "NTP",
            "timingPort" to 5000,
            "senderSupportsRelay" to true,
            "statsCollectionEnabled" to false,
            "groupContainsGroupLeader" to false,
            "name" to "PocoCast",
            "streams" to listOf(
                linkedMapOf<String, Any?>(
                    "clientUUID" to "CLIENT-UUID",
                    "type" to 130,
                    "controlType" to 1,
                    "seed" to 0xFFFFFFFFL,
                    "negative" to -5L,
                    "payload" to byteArrayOf(1, 2, 3)
                )
            ),
            "position" to 1.5,
            "nothing" to null
        )
        val encoded = BinaryPlist.encode(original)
        assertEquals("bplist00", String(encoded, 0, 8, Charsets.US_ASCII))
        val decoded = BinaryPlist.decode(encoded) as Map<*, *>
        assertEquals(original["deviceID"], decoded["deviceID"])
        assertEquals(5000L, decoded["timingPort"])
        assertEquals(true, decoded["isMultiSelectAirPlay"])
        assertEquals(0xFFFFFFFFL, ((decoded["streams"] as List<*>)[0] as Map<*, *>)["seed"])
        assertEquals(-5L, ((decoded["streams"] as List<*>)[0] as Map<*, *>)["negative"])
        assertArrayEquals(
            byteArrayOf(1, 2, 3),
            ((decoded["streams"] as List<*>)[0] as Map<*, *>)["payload"] as ByteArray
        )
        assertEquals(1.5, decoded["position"])
        assertTrue(decoded.containsKey("nothing"))
        assertEquals(null, decoded["nothing"])
    }

    @Test
    fun encodesLargeCollectionsWithExtendedCounts() {
        val list = (0 until 40).map { "item-$it" }
        val map = linkedMapOf<String, Any?>("items" to list, "count" to 40, "small" to 7)
        val decoded = BinaryPlist.decode(BinaryPlist.encode(map)) as Map<*, *>
        assertEquals(40, (decoded["items"] as List<*>).size)
        assertEquals("item-39", (decoded["items"] as List<*>)[39])
        assertEquals(40L, decoded["count"])
        assertEquals(7L, decoded["small"])
    }

    @Test
    fun encodesAsciiAndNonAsciiStrings() {
        val map = linkedMapOf<String, Any?>("ascii" to "hello", "latin" to "café", "emoji" to "TV 📺")
        val decoded = BinaryPlist.decode(BinaryPlist.encode(map)) as Map<*, *>
        assertEquals("hello", decoded["ascii"])
        assertEquals("café", decoded["latin"])
        assertEquals("TV 📺", decoded["emoji"])
    }

    @Test
    fun rejectsMalformedInput() {
        try {
            BinaryPlist.decode(ByteArray(10))
            fail("short input must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            BinaryPlist.decode("not a plist at all, definitely not a binary property list".toByteArray())
            fail("bad header must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        val truncated = hex(pythonPlistHex).copyOfRange(0, 60)
        try {
            BinaryPlist.decode(truncated)
            fail("truncated plist must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        val mutated = hex(pythonPlistHex)
        // Overwrite numObjects in the trailer with a huge value.
        for (i in 0 until 8) mutated[mutated.size - 32 + 8 + i] = 0x7F
        try {
            BinaryPlist.decode(mutated)
            fail("huge object count must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun supportsUnsignedIntBoundaries() {
        val map = linkedMapOf<String, Any?>(
            "zero" to 0,
            "byte" to 255,
            "short" to 65535,
            "int" to 0xFFFFFFFFL,
            "long" to 0x1_0000_0000L,
            "negative" to Long.MIN_VALUE
        )
        val decoded = BinaryPlist.decode(BinaryPlist.encode(map)) as Map<*, *>
        assertEquals(0L, decoded["zero"])
        assertEquals(255L, decoded["byte"])
        assertEquals(65535L, decoded["short"])
        assertEquals(0xFFFFFFFFL, decoded["int"])
        assertEquals(0x1_0000_0000L, decoded["long"])
        assertEquals(Long.MIN_VALUE, decoded["negative"])
        assertFalse(decoded.containsKey("missing"))
    }

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
