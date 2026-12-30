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

package com.pococast.airplay.pairing

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Vectors copied from pyatv's `tests/auth/test_hap_tlv8.py` (MIT).
 */
class Tlv8Test {

    @Test
    fun writeSingleKey() {
        val encoded = Tlv8.encode(listOf(10 to "123".toByteArray(Charsets.US_ASCII)))
        assertArrayEquals(byteArrayOf(0x0a, 0x03, 0x31, 0x32, 0x33), encoded)
    }

    @Test
    fun writeTwoKeysKeepsOrder() {
        val encoded = Tlv8.encode(
            listOf(
                1 to "111".toByteArray(Charsets.US_ASCII),
                4 to "222".toByteArray(Charsets.US_ASCII)
            )
        )
        assertArrayEquals(
            byteArrayOf(0x01, 0x03, 0x31, 0x31, 0x31, 0x04, 0x03, 0x32, 0x32, 0x32),
            encoded
        )
    }

    @Test
    fun writeValueLargerThan255BytesSplitsIntoChunks() {
        val encoded = Tlv8.encode(listOf(2 to ByteArray(256) { 0x31 }))
        val expected = ByteArray(2 + 255 + 2 + 1)
        expected[0] = 0x02
        expected[1] = 0xff.toByte()
        for (i in 0 until 255) expected[2 + i] = 0x31
        expected[257] = 0x02
        expected[258] = 0x01
        expected[259] = 0x31
        assertArrayEquals(expected, encoded)
    }

    @Test
    fun readSingleKey() {
        val decoded = Tlv8.decode(byteArrayOf(0x0a, 0x03, 0x31, 0x32, 0x33))
        assertEquals(1, decoded.size)
        assertArrayEquals("123".toByteArray(Charsets.US_ASCII), decoded[10])
    }

    @Test
    fun readTwoKeys() {
        val decoded = Tlv8.decode(
            byteArrayOf(0x01, 0x03, 0x31, 0x31, 0x31, 0x04, 0x03, 0x32, 0x32, 0x32)
        )
        assertArrayEquals("111".toByteArray(), decoded[1])
        assertArrayEquals("222".toByteArray(), decoded[4])
    }

    @Test
    fun readKeyLargerThan255BytesJoinsFragments() {
        val input = byteArrayOf(0x02, 0xff.toByte()) +
            ByteArray(255) { 0x31 } +
            byteArrayOf(0x02, 0x01, 0x31)
        val decoded = Tlv8.decode(input)
        assertArrayEquals(ByteArray(256) { 0x31 }, decoded[2])
    }

    @Test
    fun emptyValueRoundTrips() {
        val encoded = Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(0x04), Tlv8.ERROR to ByteArray(0)))
        assertArrayEquals(byteArrayOf(0x06, 0x01, 0x04, 0x07, 0x00), encoded)
        val decoded = Tlv8.decode(encoded)
        assertArrayEquals(byteArrayOf(0x04), decoded[Tlv8.STATE])
        assertArrayEquals(ByteArray(0), decoded[Tlv8.ERROR])
    }

    @Test
    fun truncatedEntryIsIgnored() {
        val decoded = Tlv8.decode(byteArrayOf(0x01, 0x04, 0x41, 0x42))
        assertEquals(0, decoded.size)
    }

    @Test
    fun seqNoAliasMatchesState() {
        assertEquals(0x06, Tlv8.SEQ_NO)
        assertEquals(Tlv8.STATE, Tlv8.SEQ_NO)
    }
}
