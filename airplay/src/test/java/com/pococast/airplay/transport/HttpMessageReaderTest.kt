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
import java.io.IOException

class HttpMessageReaderTest {

    private fun reader(vararg chunks: ByteArray): HttpMessageReader {
        val queue = ArrayDeque<ByteArray>()
        chunks.forEach { queue.addLast(it) }
        return HttpMessageReader { queue.removeFirstOrNull() }
    }

    private fun ascii(text: String): ByteArray = text.toByteArray(Charsets.ISO_8859_1)

    @Test
    fun readsContentLengthResponseByteByByte() {
        val wire = ascii(
            "HTTP/1.1 200 OK\r\n" +
                "Content-Length: 5\r\n" +
                "X-Test: yes\r\n" +
                "\r\n" +
                "hello"
        )
        val chunks = wire.map { byteArrayOf(it) }.toTypedArray()
        val reader = reader(*chunks)

        val response = reader.readResponse()!!
        assertEquals(200, response.statusCode)
        assertEquals("HTTP/1.1 200 OK", response.statusLine)
        assertEquals("yes", response.header("X-Test"))
        assertEquals("5", response.headers["content-length"])
        assertArrayEquals(ascii("hello"), response.body)
    }

    @Test
    fun keepsLeftoverBytesForNextMessage() {
        val wire = ascii(
            "HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\none" +
                "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 3\r\n\r\ntwo" +
                "RTSP/1.0 204 No Content\r\nCSeq: 9\r\n\r\n"
        )
        val reader = reader(wire)
        val first = reader.readResponse()!!
        val second = reader.readResponse()!!
        val third = reader.readResponse()!!
        assertEquals(200, first.statusCode)
        assertArrayEquals(ascii("one"), first.body)
        assertEquals(500, second.statusCode)
        assertArrayEquals(ascii("two"), second.body)
        assertEquals(204, third.statusCode)
        assertEquals("9", third.header("cseq"))
        assertNull(reader.readResponse())
    }

    @Test
    fun decodesChunkedResponseWithTrailers() {
        val wire = ascii(
            "HTTP/1.1 200 OK\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "\r\n" +
                "4;ext=1\r\nWiki\r\n" +
                "5\r\npedia\r\n" +
                "0\r\nX-Trailer: done\r\n\r\n"
        )
        val reader = reader(wire.copyOfRange(0, 20), wire.copyOfRange(20, wire.size))
        val response = reader.readResponse()!!
        assertEquals(200, response.statusCode)
        assertArrayEquals(ascii("Wikipedia"), response.body)
    }

    @Test
    fun readsRequestWithBody() {
        val wire = ascii(
            "POST /command HTTP/1.1\r\n" +
                "CSeq: 7\r\n" +
                "Content-Type: application/x-apple-binary-plist\r\n" +
                "Content-Length: 4\r\n" +
                "\r\n" +
                "abcd"
        )
        val reader = reader(wire)
        val request = reader.readRequest()!!
        assertEquals("POST", request.method)
        assertEquals("/command", request.target)
        assertEquals("HTTP/1.1", request.protocol)
        assertEquals("7", request.header("cseq"))
        assertArrayEquals(ascii("abcd"), request.body)
    }

    @Test
    fun noBodyWhenContentLengthMissing() {
        val reader = reader(ascii("RTSP/1.0 200 OK\r\nCSeq: 3\r\n\r\n"))
        val response = reader.readResponse()!!
        assertEquals(200, response.statusCode)
        assertEquals(0, response.body.size)
    }

    @Test
    fun cleanEofReturnsNull() {
        val reader = reader()
        assertNull(reader.readResponse())
        assertNull(reader.readRequest())
    }

    @Test
    fun truncatedBodyThrows() {
        val reader = reader(ascii("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nshort"))
        assertThrows(IOException::class.java) { reader.readResponse() }
    }

    @Test
    fun truncatedHeadersThrow() {
        val reader = reader(ascii("HTTP/1.1 200 OK\r\nContent-Type: text/plain"))
        assertThrows(IOException::class.java) { reader.readResponse() }
    }

    @Test
    fun malformedStatusLineThrows() {
        val reader = reader(ascii("NOT-HTTP\r\n\r\n"))
        assertThrows(IOException::class.java) { reader.readResponse() }
    }

    @Test
    fun badChunkSizeThrows() {
        val reader = reader(ascii("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n"))
        assertThrows(IOException::class.java) { reader.readResponse() }
    }

    @Test
    fun encodeRequestAddsContentLengthAndKeepsHeaderOrder() {
        val wire = HttpCodec.encodeRequest(
            "POST",
            "/play",
            "HTTP/1.1",
            linkedMapOf("User-Agent" to "AirPlay/550.10", "Content-Type" to "application/x-apple-binary-plist"),
            ascii("abc")
        )
        val text = String(wire, Charsets.ISO_8859_1)
        assertTrue(text.startsWith("POST /play HTTP/1.1\r\n"))
        assertTrue(text.contains("User-Agent: AirPlay/550.10\r\n"))
        assertTrue(text.contains("Content-Type: application/x-apple-binary-plist\r\n"))
        assertTrue(text.contains("Content-Length: 3\r\n"))
        assertTrue(text.endsWith("\r\n\r\nabc"))
    }

    @Test
    fun encodeRequestDoesNotDuplicateExplicitContentLength() {
        val wire = HttpCodec.encodeRequest(
            "PUT",
            "/x",
            "RTSP/1.0",
            linkedMapOf("Content-Length" to "0"),
            ByteArray(0)
        )
        val text = String(wire, Charsets.ISO_8859_1)
        assertEquals(1, Regex("Content-Length:", RegexOption.IGNORE_CASE).findAll(text).count())
    }

    @Test
    fun encodeEmptyPostAddsZeroContentLength() {
        val wire = HttpCodec.encodeRequest("POST", "/feedback", "RTSP/1.0", emptyMap(), ByteArray(0))
        val text = String(wire, Charsets.ISO_8859_1)
        assertTrue(text.contains("Content-Length: 0\r\n"))
    }
}
