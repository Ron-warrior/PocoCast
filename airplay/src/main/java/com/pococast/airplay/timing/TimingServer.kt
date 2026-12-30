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

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketException
import kotlin.concurrent.thread

/**
 * NTP-style timing server announced in the first SETUP (`timingProtocol: NTP`,
 * `timingPort`).
 *
 * The receiver sends 32-byte timing requests to this UDP port and uses the
 * replies to align its playback clock with the phone. Without a reply the
 * receiver can accept the session and still never start playback.
 *
 * Packet layout (all fields big-endian, 32 bytes):
 *
 * ```
 *  0      proto (0x80 = NTP v2, no leap)    17..23  receive time fraction
 *  1      type  (request 0xD2, reply 0xD3)
 *  2..3   sequence number
 *  4..7   padding
 *  8..15  reference time (echo of request bytes 24..31)
 * 16..23  receive time   (NTP seconds | fraction)
 * 24..31  transmit time  (NTP seconds | fraction)
 * ```
 *
 * The reply copies the request, sets byte 1 to `0xD3`, echoes the request's
 * transmit timestamp into the reference-time field, and stamps the current
 * time twice. NTP timestamps count seconds from 1900, so the Unix epoch sits
 * at an offset of 2,208,988,800 seconds.
 */
class TimingServer(
    private val timestamp: () -> Long = { ntpNow() }
) : Closeable {

    private var socket: DatagramSocket? = null
    private var worker: Thread? = null
    private var running = false

    /** UDP port bound by [start], or 0 before start / after close. */
    val port: Int
        get() = socket?.localPort ?: 0

    /** Number of 32-byte requests answered since [start]. */
    @Volatile
    var requestsReceived: Int = 0
        private set

    /**
     * Binds an ephemeral UDP port and starts the reply thread. The socket
     * listens on all interfaces so the receiver can reach the phone on the LAN.
     */
    @Synchronized
    fun start(): Int {
        check(!running) { "TimingServer already started" }
        val bound = DatagramSocket(0)
        socket = bound
        running = true
        requestsReceived = 0
        worker = thread(name = "airplay-timing", isDaemon = true) {
            receiveLoop(bound)
        }
        return bound.localPort
    }

    private fun receiveLoop(bound: DatagramSocket) {
        val buffer = ByteArray(64)
        while (running) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                bound.receive(packet)
            } catch (e: SocketException) {
                if (!running || bound.isClosed) break
                continue
            } catch (e: Exception) {
                if (!running || bound.isClosed) break
                continue
            }
            if (packet.length < PACKET_SIZE) continue
            requestsReceived++
            val request = packet.data.copyOfRange(0, PACKET_SIZE)
            val reply = buildReply(request)
            runCatching {
                bound.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
            }
        }
    }

    private fun buildReply(request: ByteArray): ByteArray {
        val reply = request.copyOf(PACKET_SIZE)
        reply[1] = REPLY_TYPE
        // Reference time = the client's transmit timestamp we just received.
        System.arraycopy(request, 24, reply, 8, 8)
        val now = timestamp()
        putLongBE(reply, 16, now)
        putLongBE(reply, 24, now)
        return reply
    }

    @Synchronized
    override fun close() {
        running = false
        socket?.let { runCatching { it.close() } }
        socket = null
        worker?.interrupt()
        worker = null
    }

    companion object {
        const val PACKET_SIZE = 32
        const val REQUEST_TYPE: Byte = 0xD2.toByte()
        const val REPLY_TYPE: Byte = 0xD3.toByte()
        const val NTP_EPOCH_OFFSET_SECONDS = 2_208_988_800L

        /** Current time as a 64-bit NTP timestamp (32-bit seconds, 32-bit fraction). */
        fun ntpNow(): Long = ntpNow(System.currentTimeMillis())

        /** [millis] since the Unix epoch as a 64-bit NTP timestamp. */
        fun ntpNow(millis: Long): Long {
            val seconds = Math.floorDiv(millis, 1000L) + NTP_EPOCH_OFFSET_SECONDS
            val millisPart = Math.floorMod(millis, 1000L)
            val fraction = ((millisPart shl 32) / 1000L) and 0xFFFFFFFFL
            return (seconds shl 32) or fraction
        }

        private fun putLongBE(target: ByteArray, offset: Int, value: Long) {
            for (i in 0 until 8) {
                target[offset + i] = ((value ushr (8 * (7 - i))) and 0xFF).toByte()
            }
        }
    }
}
