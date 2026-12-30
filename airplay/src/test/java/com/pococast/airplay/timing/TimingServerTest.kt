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

package com.pococast.airplay.timing

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger

class TimingServerTest {

    private fun getLongBE(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return value
    }

    private fun putLongBE(data: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            data[offset + i] = ((value ushr (8 * (7 - i))) and 0xFF).toByte()
        }
    }

    @Test
    fun repliesToTimingRequestWithEchoedReferenceAndServerTime() {
        val fixedNow = 0xE5AABBCC11223344UL.toLong()
        val server = TimingServer(timestamp = { fixedNow })
        val port = server.start()
        try {
            val client = DatagramSocket()
            client.soTimeout = 2000
            try {
                val request = ByteArray(32)
                request[0] = 0x80.toByte()
                request[1] = 0xD2.toByte()
                request[2] = 0x00
                request[3] = 0x07
                request[4] = 0x12
                val clientTransmit = 0x1122334455667788L
                putLongBE(request, 24, clientTransmit)
                val target = InetAddress.getByName("127.0.0.1")

                client.send(DatagramPacket(request, request.size, target, port))
                val buffer = ByteArray(64)
                val replyPacket = DatagramPacket(buffer, buffer.size)
                client.receive(replyPacket)

                assertEquals(32, replyPacket.length)
                val reply = buffer.copyOf(32)
                assertEquals(0x80.toByte(), reply[0])
                assertEquals(0xD3.toByte(), reply[1])
                assertEquals(0x00.toByte(), reply[2])
                assertEquals(0x07.toByte(), reply[3])
                assertEquals(0x12.toByte(), reply[4])
                assertEquals(clientTransmit, getLongBE(reply, 8))
                assertEquals(fixedNow, getLongBE(reply, 16))
                assertEquals(fixedNow, getLongBE(reply, 24))
            } finally {
                client.close()
            }
            assertEquals(1, server.requestsReceived)
        } finally {
            server.close()
        }
    }

    @Test
    fun answersSeveralRequestsAndIgnoresShortPackets() {
        val calls = AtomicInteger(0)
        val server = TimingServer(timestamp = { calls.incrementAndGet().toLong() })
        val port = server.start()
        try {
            val client = DatagramSocket()
            client.soTimeout = 2000
            try {
                val target = InetAddress.getByName("127.0.0.1")
                // A short datagram must not be answered and must not be counted.
                client.send(DatagramPacket(ByteArray(8), 8, target, port))
                Thread.sleep(100)
                assertEquals(0, server.requestsReceived)

                repeat(2) { index ->
                    val request = ByteArray(32)
                    request[1] = 0xD2.toByte()
                    request[2] = index.toByte()
                    client.send(DatagramPacket(request, request.size, target, port))
                    val reply = DatagramPacket(ByteArray(32), 32)
                    client.receive(reply)
                    assertEquals(0xD3.toByte(), reply.data[1])
                    assertEquals(index.toByte(), reply.data[2])
                }
            } finally {
                client.close()
            }
            assertEquals(2, server.requestsReceived)
        } finally {
            server.close()
        }
    }

    @Test
    fun ntpTimestampUses1900EpochAndBinaryFraction() {
        // 0 ms Unix = 2,208,988,800 s since 1900, fraction 0.
        assertEquals(2_208_988_800L shl 32, TimingServer.ntpNow(0L))
        // 500 ms = half a second = 0x80000000 in the fraction field.
        assertEquals((2_208_988_800L shl 32) or 0x80000000L, TimingServer.ntpNow(500L))
        // 1,000 ms = one more second.
        assertEquals((2_208_988_801L shl 32), TimingServer.ntpNow(1000L))
        // 250 ms = 0x40000000.
        assertEquals((2_208_988_800L shl 32) or 0x40000000L, TimingServer.ntpNow(250L))
        // A modern date stays in the expected second range.
        val now = TimingServer.ntpNow(1_700_000_000_000L)
        assertEquals(1_700_000_000L + 2_208_988_800L, now ushr 32)
    }
}
