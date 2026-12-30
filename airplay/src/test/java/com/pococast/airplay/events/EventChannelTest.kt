// Copyright (C) 2026 Ron-warrior
// This file is part of PocoCast.
// PocoCast is free software: you can redistribute it and/or modify it under the
// terms of the GNU General Public License as published by the Free Software
// Foundation, either version 3 of the License, or (at your option) any later version.
// PocoCast is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU General Public License for more details.
// You should have received a copy of the GNU General Public License along with
// PocoCast. If not, see <https://www.gnu.org/licenses/>.

package com.pococast.airplay.events

import com.pococast.airplay.crypto.HapCrypto
import com.pococast.airplay.transport.HapChannel
import com.pococast.airplay.transport.HttpMessageReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class EventChannelTest {

    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")
    private val sharedSecret = ByteArray(32) { (0x40 + it).toByte() }

    private fun writeFrame(output: OutputStream, key: ByteArray, counter: Long, plaintext: ByteArray) {
        val length = plaintext.size
        val lengthBytes = byteArrayOf((length and 0xFF).toByte(), ((length shr 8) and 0xFF).toByte())
        val sealed = HapCrypto.seal(key, HapCrypto.frameNonce(counter), plaintext, lengthBytes)
        output.write(lengthBytes)
        output.write(sealed)
        output.flush()
    }

    @Test
    fun acknowledgesSplitAndSecondEventRequests() {
        // Client keys: write = Events-Read, read = Events-Write.
        // The fake receiver therefore writes with clientRead and reads with clientWrite.
        val (clientWrite, clientRead) = HapCrypto.deriveEventKeys(sharedSecret)
        val server = ServerSocket(0, 1, loopback)
        val serverError = AtomicReference<Throwable?>(null)
        val responses = CopyOnWriteArrayList<Pair<Int, Map<String, String>>>()
        val firstResponseBody = AtomicReference<ByteArray?>(null)

        val serverThread = thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = BufferedInputStream(socket.getInputStream())
                    val output = BufferedOutputStream(socket.getOutputStream())
                    val reader = HapChannel(input, output, clientRead, clientWrite)
                    val messageReader = HttpMessageReader { reader.read() }

                    val first = (
                        "POST /command RTSP/1.0\r\n" +
                            "CSeq: 7\r\n" +
                            "Server: AirTunes/950.7.1\r\n" +
                            "Content-Type: application/x-apple-binary-plist\r\n" +
                            "Content-Length: 4\r\n" +
                            "\r\n" +
                            "abcd"
                        ).toByteArray(Charsets.US_ASCII)
                    // Split the first request in the middle of its headers across two frames.
                    writeFrame(output, clientRead, 0, first.copyOfRange(0, 25))
                    writeFrame(output, clientRead, 1, first.copyOfRange(25, first.size))

                    val reply1 = messageReader.readResponse()!!
                    responses.add(reply1.statusCode to reply1.headers)
                    firstResponseBody.set(reply1.body)

                    val second = (
                        "POST /command RTSP/1.0\r\n" +
                            "CSeq: 8\r\n" +
                            "Content-Length: 2\r\n" +
                            "\r\n" +
                            "hi"
                        ).toByteArray(Charsets.US_ASCII)
                    writeFrame(output, clientRead, 2, second)
                    val reply2 = messageReader.readResponse()!!
                    responses.add(reply2.statusCode to reply2.headers)
                }
            } catch (t: Throwable) {
                serverError.set(t)
            }
        }

        val events = CopyOnWriteArrayList<Pair<String, ByteArray>>()
        val latch = CountDownLatch(2)
        val channel = EventChannel(
            host = "127.0.0.1",
            port = server.localPort,
            sharedSecret = sharedSecret,
            onEvent = { line, body ->
                events.add(line to body)
                latch.countDown()
            }
        )
        try {
            assertTrue(channel.start())
            assertTrue("event callbacks did not arrive", latch.await(4, TimeUnit.SECONDS))
            serverThread.join(4000)
        } finally {
            channel.close()
            server.close()
        }
        assertNull(serverError.get())
        assertEquals(2, events.size)
        assertEquals("POST /command RTSP/1.0", events[0].first)
        assertEquals("abcd", String(events[0].second, Charsets.US_ASCII))
        assertEquals("POST /command RTSP/1.0", events[1].first)
        assertEquals("hi", String(events[1].second, Charsets.US_ASCII))

        assertEquals(2, responses.size)
        val (status1, headers1) = responses[0]
        assertEquals(200, status1)
        assertEquals("7", headers1["cseq"])
        assertEquals("0", headers1["content-length"])
        assertEquals("0", headers1["audio-latency"])
        assertEquals("AirTunes/950.7.1", headers1["server"])
        assertEquals(0, firstResponseBody.get()!!.size)

        val (status2, headers2) = responses[1]
        assertEquals(200, status2)
        assertEquals("8", headers2["cseq"])
        assertEquals("0", headers2["audio-latency"])
        assertNull(headers2["server"])
        assertEquals(2, channel.eventsSeen)
        assertFalse(channel.isRunning)
    }

    @Test
    fun startFailsWhenPortIsClosed() {
        val probe = ServerSocket(0, 1, loopback)
        val port = probe.localPort
        probe.close()
        val channel = EventChannel("127.0.0.1", port, sharedSecret)
        try {
            assertFalse(channel.start())
            assertFalse(channel.isRunning)
        } finally {
            channel.close()
        }
    }
}
