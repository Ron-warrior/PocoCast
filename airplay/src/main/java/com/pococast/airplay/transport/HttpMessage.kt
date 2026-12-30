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

import java.io.ByteArrayOutputStream
import java.io.IOException

/** A parsed HTTP or RTSP request. Header names are lower-case. */
data class HttpRequest(
    val method: String,
    val target: String,
    val protocol: String,
    val headers: Map<String, String>,
    val body: ByteArray
) {
    val requestLine: String get() = "$method $target $protocol"

    fun header(name: String): String? = headers[name.lowercase()]
}

/** A parsed HTTP or RTSP response. Header names are lower-case. */
data class HttpResponse(
    val statusCode: Int,
    val statusLine: String,
    val headers: Map<String, String>,
    val body: ByteArray
) {
    fun header(name: String): String? = headers[name.lowercase()]
    val isSuccess: Boolean get() = statusCode in 200..299
}

/** Serialises requests. The caller supplies Content-Type when a body needs one. */
object HttpCodec {
    fun encodeRequest(
        method: String,
        target: String,
        protocol: String = "HTTP/1.1",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0)
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val text = StringBuilder()
        text.append(method).append(' ').append(target).append(' ').append(protocol).append("\r\n")
        var hasLength = false
        for ((name, value) in headers) {
            if (name.equals("content-length", ignoreCase = true)) hasLength = true
            text.append(name).append(": ").append(value).append("\r\n")
        }
        if (!hasLength && body.isNotEmpty()) {
            text.append("Content-Length: ").append(body.size).append("\r\n")
        } else if (!hasLength && method.uppercase() in METHODS_WITH_EMPTY_BODY) {
            text.append("Content-Length: 0\r\n")
        }
        text.append("\r\n")
        out.write(text.toString().toByteArray(Charsets.US_ASCII))
        out.write(body)
        return out.toByteArray()
    }

    private val METHODS_WITH_EMPTY_BODY = setOf("POST", "PUT")
}

/**
 * Pulls complete HTTP/RTSP messages off a chunk source.
 *
 * [nextChunk] returns the next batch of plaintext bytes (one decrypted HAP
 * frame, or whatever a raw socket read returned) or `null` at end of stream.
 * Bytes that belong to a following message stay buffered.
 */
class HttpMessageReader(private val nextChunk: () -> ByteArray?) {
    private val buffer = ByteArrayOutputStream()
    private var eof = false

    fun readResponse(): HttpResponse? {
        val head = readHead() ?: return null
        val lines = head.split("\r\n")
        val statusLine = lines.firstOrNull().orEmpty()
        val match = STATUS_LINE.find(statusLine)
            ?: throw IOException("bad response status line: $statusLine")
        val response = parseHeaders(lines.drop(1))
        val statusCode = match.groupValues[1].toInt()
        // 204/304 responses never carry a body, even if a stray Content-Length is present.
        val body = if (statusCode == 204 || statusCode == 304) {
            ByteArray(0)
        } else {
            readBody(response["transfer-encoding"], response["content-length"])
        }
        return HttpResponse(statusCode, statusLine, response, body)
    }

    fun readRequest(): HttpRequest? {
        val head = readHead() ?: return null
        val lines = head.split("\r\n")
        val requestLine = lines.firstOrNull().orEmpty()
        val parts = requestLine.split(' ')
        if (parts.size != 3) throw IOException("bad request line: $requestLine")
        val headers = parseHeaders(lines.drop(1))
        val body = readBody(headers["transfer-encoding"], headers["content-length"])
        return HttpRequest(parts[0], parts[1], parts[2], headers, body)
    }

    /** Reads header block through the first CRLFCRLF and returns it without the terminator. */
    private fun readHead(): String? {
        while (true) {
            val bytes = buffer.toByteArray()
            val end = indexOfHeaderEnd(bytes)
            if (end >= 0) {
                val head = String(bytes, 0, end, Charsets.ISO_8859_1)
                replaceBuffer(bytes, end + 4, bytes.size)
                return head
            }
            if (!fill()) {
                if (bytes.isEmpty()) return null
                throw IOException("connection closed in HTTP headers")
            }
        }
    }

    private fun readBody(transferEncoding: String?, contentLength: String?): ByteArray {
        if (transferEncoding != null && transferEncoding.contains("chunked", ignoreCase = true)) {
            return readChunked()
        }
        val length = contentLength?.trim()?.toIntOrNull() ?: 0
        if (length < 0) throw IOException("negative Content-Length")
        while (buffer.size() < length) {
            if (!fill()) throw IOException("connection closed in HTTP body ($length expected)")
        }
        val bytes = buffer.toByteArray()
        val body = bytes.copyOfRange(0, length)
        replaceBuffer(bytes, length, bytes.size)
        return body
    }

    private fun readChunked(): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine() ?: throw IOException("connection closed in chunk header")
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IOException("bad chunk size: $sizeLine")
            if (size == 0) {
                // Consume optional trailers up to the empty line.
                while (true) {
                    val trailer = readAsciiLine() ?: break
                    if (trailer.isEmpty()) break
                }
                return out.toByteArray()
            }
            while (buffer.size() < size + 2) {
                if (!fill()) throw IOException("connection closed in chunk body")
            }
            val bytes = buffer.toByteArray()
            if (bytes[size] != '\r'.code.toByte() || bytes[size + 1] != '\n'.code.toByte()) {
                throw IOException("chunk missing CRLF")
            }
            out.write(bytes, 0, size)
            replaceBuffer(bytes, size + 2, bytes.size)
        }
    }

    private fun readAsciiLine(): String? {
        while (true) {
            val bytes = buffer.toByteArray()
            val end = indexOfCrlf(bytes)
            if (end >= 0) {
                val line = String(bytes, 0, end, Charsets.ISO_8859_1)
                replaceBuffer(bytes, end + 2, bytes.size)
                return line
            }
            if (!fill()) {
                if (bytes.isEmpty()) return null
                throw IOException("connection closed in line")
            }
        }
    }

    private fun fill(): Boolean {
        if (eof) return false
        var emptyReads = 0
        while (true) {
            val chunk = nextChunk()
            if (chunk == null) {
                eof = true
                return false
            }
            if (chunk.isNotEmpty()) {
                buffer.write(chunk)
                return true
            }
            // An empty chunk is not end of stream; ask again, but fail instead
            // of spinning forever if the source never makes progress.
            if (++emptyReads >= MAX_EMPTY_READS) {
                throw IOException("no progress while reading HTTP message")
            }
        }
    }

    private fun replaceBuffer(source: ByteArray, from: Int, to: Int) {
        buffer.reset()
        if (from < to) buffer.write(source, from, to - from)
    }

    private fun parseHeaders(lines: List<String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (line in lines) {
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            out[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        return out
    }

    private fun indexOfHeaderEnd(b: ByteArray): Int {
        for (i in 0..b.size - 4) {
            if (b[i] == CR && b[i + 1] == LF && b[i + 2] == CR && b[i + 3] == LF) return i
        }
        return -1
    }

    private fun indexOfCrlf(b: ByteArray): Int {
        for (i in 0..b.size - 2) {
            if (b[i] == CR && b[i + 1] == LF) return i
        }
        return -1
    }

    private companion object {
        const val CR = '\r'.code.toByte()
        const val LF = '\n'.code.toByte()
        const val MAX_EMPTY_READS = 8
        val STATUS_LINE = Regex("""^(?:HTTP|RTSP)/\d\.\d\s+(\d{3})""")
    }
}
