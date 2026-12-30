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

package com.pococast.airplay.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class HapChannelTest {

    private val writeKey = ByteArray(32) { (it * 3 + 1).toByte() }
    private val readKey = ByteArray(32) { (it * 5 + 2).toByte() }

    private fun receiverFor(raw: ByteArray): HapChannel = HapChannel(
        ByteArrayInputStream(raw),
        ByteArrayOutputStream(),
        readKey,
        writeKey
    )

    @Test
    fun sendsAndReadsMultipleFrames() {
        val sink = ByteArrayOutputStream()
        val sender = HapChannel(ByteArrayInputStream(ByteArray(0)), sink, writeKey, readKey)
        val payload = ByteArray(2500) { ((it * 31 + 7) and 0xFF).toByte() }

        sender.send(payload)
        val raw = sink.toByteArray()

        // 1024 + 1024 + 452 plaintext bytes, each with a 2-byte length and a 16-byte tag.
        assertEquals((1024 + 18) + (1024 + 18) + (452 + 18), raw.size)

        val receiver = receiverFor(raw)
        val first = receiver.read()!!
        val second = receiver.read()!!
        val third = receiver.read()!!
        assertEquals(1024, first.size)
        assertEquals(1024, second.size)
        assertEquals(452, third.size)
        assertEquals(payload.toList(), (first + second + third).toList())
        assertNull(receiver.read())
    }

    @Test
    fun sendOfEmptyArrayWritesNothing() {
        val sink = ByteArrayOutputStream()
        val sender = HapChannel(ByteArrayInputStream(ByteArray(0)), sink, writeKey, readKey)
        sender.send(ByteArray(0))
        assertEquals(0, sink.size())
    }

    @Test
    fun roundTripsSingleSmallFrame() {
        val sink = ByteArrayOutputStream()
        val sender = HapChannel(ByteArrayInputStream(ByteArray(0)), sink, writeKey, readKey)
        val message = "GET /info RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray(Charsets.US_ASCII)
        sender.send(message)

        val receiver = receiverFor(sink.toByteArray())
        assertArrayEquals(message, receiver.read())
        assertNull(receiver.read())
    }

    @Test
    fun tamperedCiphertextFailsAuthentication() {
        val sink = ByteArrayOutputStream()
        val sender = HapChannel(ByteArrayInputStream(ByteArray(0)), sink, writeKey, readKey)
        sender.send(ByteArray(64) { it.toByte() })
        val raw = sink.toByteArray()
        raw[2] = (raw[2].toInt() xor 0x01).toByte()

        val receiver = receiverFor(raw)
        assertThrows(IOException::class.java) { receiver.read() }
    }

    @Test
    fun tamperedLengthBytesFailAuthentication() {
        val sink = ByteArrayOutputStream()
        val sender = HapChannel(ByteArrayInputStream(ByteArray(0)), sink, writeKey, readKey)
        sender.send(ByteArray(64) { it.toByte() })
        val raw = sink.toByteArray()
        raw[0] = 63

        val receiver = receiverFor(raw)
        assertThrows(IOException::class.java) { receiver.read() }
    }

    @Test
    fun rejectsZeroLengthFrame() {
        val receiver = receiverFor(byteArrayOf(0, 0))
        val error = assertThrows(IOException::class.java) { receiver.read() }
        assertTrue(error.message!!.contains("invalid HAP frame length"))
    }

    @Test
    fun rejectsFrameLongerThan1024Bytes() {
        // 1025 = 0x0401 little-endian
        val receiver = receiverFor(byteArrayOf(0x01, 0x04))
        val error = assertThrows(IOException::class.java) { receiver.read() }
        assertTrue(error.message!!.contains("1025"))
    }

    @Test
    fun truncatedFrameThrows() {
        val sink = ByteArrayOutputStream()
        val sender = HapChannel(ByteArrayInputStream(ByteArray(0)), sink, writeKey, readKey)
        sender.send(ByteArray(32) { it.toByte() })
        val raw = sink.toByteArray()

        val noBody = receiverFor(raw.copyOfRange(0, 2))
        assertThrows(IOException::class.java) { noBody.read() }

        val partialBody = receiverFor(raw.copyOfRange(0, raw.size - 3))
        assertThrows(IOException::class.java) { partialBody.read() }

        val oneLengthByte = receiverFor(byteArrayOf(0x05))
        assertThrows(IOException::class.java) { oneLengthByte.read() }
    }
}
