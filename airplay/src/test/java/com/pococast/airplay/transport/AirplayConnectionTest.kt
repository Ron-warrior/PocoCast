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

import com.pococast.airplay.crypto.HapCrypto
import com.pococast.airplay.rtsp.RtspMessages
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class AirplayConnectionTest {

    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")

    private fun rawChunk(input: BufferedInputStream): ByteArray? {
        val buffer = ByteArray(4096)
        val count = input.read(buffer)
        return if (count < 0) null else buffer.copyOf(count)
    }

    @Test
    fun plaintextPostsReuseOneConnectionAndCarryHeaders() {
        val server = ServerSocket(0, 5, loopback)
        val errors = AtomicReference<Throwable?>(null)
        val seen = CopyOnWriteArrayList<Pair<HttpRequest, Map<String, String>>>()
        val worker = thread {
            try {
                server.accept().use { socket ->
                    val input = BufferedInputStream(socket.getInputStream())
                    val output = BufferedOutputStream(socket.getOutputStream())
                    val reader = HttpMessageReader { rawChunk(input) }
                    val first = reader.readRequest()!!
                    seen.add(first to first.headers)
                    output.write("HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\none".toByteArray(Charsets.US_ASCII))
                    output.flush()
                    val second = reader.readRequest()!!
                    seen.add(second to second.headers)
                    output.write("HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\ntwo".toByteArray(Charsets.US_ASCII))
                    output.flush()
                }
            } catch (t: Throwable) {
                errors.set(t)
            }
        }

        val connection = AirplayConnection.connect("127.0.0.1", server.localPort, 3000)
        try {
            val first = connection.post(
                "/pair-setup",
                byteArrayOf(1, 2, 3),
                linkedMapOf("Content-Type" to "application/octet-stream", "X-Apple-HKP" to "3")
            )
            assertEquals(200, first.statusCode)
            assertArrayEquals("one".toByteArray(), first.body)

            val second = connection.post("/pair-verify", byteArrayOf(9), linkedMapOf("X-Apple-HKP" to "3"))
            assertEquals(200, second.statusCode)
            assertArrayEquals("two".toByteArray(), second.body)
            assertFalse(connection.isEncrypted)
        } finally {
            connection.close()
            server.close()
            worker.join(3000)
        }
        assertNull(errors.get())
        assertEquals(2, seen.size)
        val first = seen[0].first
        assertEquals("POST", first.method)
        assertEquals("/pair-setup", first.target)
        assertEquals("HTTP/1.1", first.protocol)
        assertEquals("127.0.0.1", first.header("host"))
        assertEquals("3", first.header("content-length"))
        assertEquals("application/octet-stream", first.header("content-type"))
        assertEquals("3", first.header("x-apple-hkp"))
        assertArrayEquals(byteArrayOf(1, 2, 3), first.body)
        assertEquals("/pair-verify", seen[1].first.target)
        assertEquals("1", seen[1].first.header("content-length"))
    }

    @Test
    fun upgradeSwitchesToHapEncryptedRequests() {
        val sharedSecret = ByteArray(32) { (0x55 + it).toByte() }
        val server = ServerSocket(0, 5, loopback)
        val errors = AtomicReference<Throwable?>(null)
        val encryptedRequest = AtomicReference<HttpRequest?>(null)
        val worker = thread {
            try {
                server.accept().use { socket ->
                    val input = BufferedInputStream(socket.getInputStream())
                    val output = BufferedOutputStream(socket.getOutputStream())
                    val plainReader = HttpMessageReader { rawChunk(input) }
                    val plainRequest = plainReader.readRequest()!!
                    check(plainRequest.target == "/pair-verify") { "unexpected plain request ${plainRequest.target}" }
                    output.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray(Charsets.US_ASCII))
                    output.flush()

                    val (clientWrite, clientRead) = HapCrypto.deriveControlKeys(sharedSecret)
                    // Server writes with the client's read key and reads with the client's write key.
                    val hap = HapChannel(input, output, clientRead, clientWrite)
                    val encryptedReader = HttpMessageReader { hap.read() }
                    val request = encryptedReader.readRequest()!!
                    encryptedRequest.set(request)
                    val body = "payload".toByteArray(Charsets.US_ASCII)
                    val response = "RTSP/1.0 200 OK\r\n" +
                        "CSeq: ${request.header("cseq")}\r\n" +
                        "Content-Type: application/x-apple-binary-plist\r\n" +
                        "Content-Length: ${body.size}\r\n\r\n"
                    hap.send(response.toByteArray(Charsets.US_ASCII) + body)
                }
            } catch (t: Throwable) {
                errors.set(t)
            }
        }

        val connection = AirplayConnection.connect("127.0.0.1", server.localPort, 3000)
        try {
            assertThrows(IllegalStateException::class.java) {
                connection.request("GET", "/info")
            }
            val plain = connection.post("/pair-verify", byteArrayOf(1), emptyMap())
            assertEquals(200, plain.statusCode)
            assertFalse(connection.isEncrypted)

            connection.upgrade(sharedSecret)
            assertTrue(connection.isEncrypted)
            assertThrows(IllegalStateException::class.java) {
                connection.post("/pair-setup", ByteArray(0), emptyMap())
            }

            val response = connection.request(
                "SETUP",
                "rtsp://127.0.0.1/1234",
                "RTSP/1.0",
                linkedMapOf("CSeq" to "1", "Content-Type" to RtspMessages.BPLIST_CONTENT_TYPE),
                "body-bytes".toByteArray(Charsets.US_ASCII)
            )
            assertEquals(200, response.statusCode)
            assertEquals("1", response.header("cseq"))
            assertArrayEquals("payload".toByteArray(), response.body)
        } finally {
            connection.close()
            server.close()
            worker.join(3000)
        }
        assertNull(errors.get())
        val request = encryptedRequest.get()!!
        assertEquals("SETUP", request.method)
        assertEquals("rtsp://127.0.0.1/1234", request.target)
        assertEquals("RTSP/1.0", request.protocol)
        assertEquals("1", request.header("cseq"))
        assertEquals("application/x-apple-binary-plist", request.header("content-type"))
        assertEquals("10", request.header("content-length"))
        assertArrayEquals("body-bytes".toByteArray(Charsets.US_ASCII), request.body)
    }

    @Test
    fun requestIsNotEncryptedUntilUpgrade() {
        val server = ServerSocket(0, 1, loopback)
        val worker = thread {
            runCatching {
                server.accept().use { socket ->
                    // Hold the connection briefly while the client checks state.
                    socket.soTimeout = 2000
                    socket.getInputStream().read()
                }
            }
        }
        val connection = AirplayConnection.connect("127.0.0.1", server.localPort, 2000)
        try {
            assertFalse(connection.isEncrypted)
            assertThrows(IllegalStateException::class.java) {
                connection.request("POST", "/command", body = byteArrayOf(1))
            }
        } finally {
            connection.close()
            server.close()
            worker.join(2000)
        }
    }

    @Test
    fun connectToClosedPortThrowsIOException() {
        val probe = ServerSocket(0, 1, loopback)
        val port = probe.localPort
        probe.close()
        assertThrows(IOException::class.java) {
            AirplayConnection.connect("127.0.0.1", port, 500)
        }
    }
}
