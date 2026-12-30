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

package com.pococast

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale

/**
 * Serves one local file to the Apple TV over the LAN with HTTP Range support.
 *
 * The TV fetches a cast from a URL, so anything that had to be downloaded or
 * remuxed on the phone lives here. It listens on a random port with a random
 * path, answers only LAN and loopback clients, and closes each connection
 * after one response. Range requests are what let the TV seek and start
 * playing before the whole file has been sent.
 */
class LanMediaServer(
    private val file: File,
    private val mimeType: String,
    private val log: (String) -> Unit = {}
) {

    /** Random URL path, regenerated for every server. */
    val path: String = "/" + randomToken()

    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var clients: MutableSet<Socket> = Collections.synchronizedSet(HashSet())
    @Volatile private var running = false
    @Volatile private var boundPort = 0

    val port: Int get() = boundPort

    /** Binds a random port and starts accepting connections. Returns the port. */
    fun start(): Int {
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(0))
        server = socket
        boundPort = socket.localPort
        running = true
        log("media server listening on port $boundPort path=$path")
        acceptThread = Thread({ acceptLoop(socket) }, "pococast-media-accept").apply {
            isDaemon = true
            start()
        }
        return boundPort
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        synchronized(clients) {
            for (client in clients.toList()) runCatching { client.close() }
            clients.clear()
        }
        acceptThread = null
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (error: IOException) {
                if (running) log("accept failed: ${error.message}")
                break
            }
            if (!isLanClient(client.inetAddress)) {
                runCatching { client.close() }
                continue
            }
            clients.add(client)
            Thread({
                try {
                    handle(client)
                } catch (error: Throwable) {
                    if (running) log("request failed: ${error.message}")
                } finally {
                    clients.remove(client)
                    runCatching { client.close() }
                }
            }, "pococast-media-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(client: Socket) {
        client.soTimeout = 10_000
        val input = BufferedInputStream(client.getInputStream())
        val output = BufferedOutputStream(client.getOutputStream())
        val head = readHead(input) ?: return
        val lines = head.split("\r\n")
        val requestLine = lines.firstOrNull().orEmpty().split(' ')
        if (requestLine.size < 2) {
            respondEmpty(output, 400, "Bad Request")
            return
        }
        val method = requestLine[0]
        val target = requestLine[1].substringBefore('?')
        if (target != path) {
            respondEmpty(output, 404, "Not Found")
            return
        }
        if (method != "GET" && method != "HEAD") {
            respondEmpty(output, 405, "Method Not Allowed")
            return
        }

        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                    line.substring(colon + 1).trim()
            }
        }

        val total = file.length()
        val rangeHeader = headers["range"]
        val range = if (rangeHeader.isNullOrBlank()) null else parseRange(rangeHeader, total)
        if (!rangeHeader.isNullOrBlank() && range == null) {
            respondEmpty(output, 416, "Range Not Satisfiable", "Content-Range: bytes */$total\r\n")
            return
        }

        val start = range?.first ?: 0L
        val end = range?.second ?: (total - 1L)
        val length = if (total == 0L) 0L else end - start + 1L
        val partial = range != null
        val status = if (partial) "206 Partial Content" else "200 OK"
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        sb.append("Content-Type: ").append(mimeType).append("\r\n")
        sb.append("Content-Length: ").append(length).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        if (partial) sb.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(total).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        output.flush()

        if (method == "HEAD" || length == 0L) return

        log("TV requested offset=$start of ${total}B ($mimeType)")
        var sent = 0L
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buffer = ByteArray(64 * 1024)
            var remaining = length
            while (remaining > 0 && running) {
                val want = minOf(buffer.size.toLong(), remaining).toInt()
                val read = raf.read(buffer, 0, want)
                if (read < 0) break
                output.write(buffer, 0, read)
                sent += read
                remaining -= read
            }
            output.flush()
        }
        log("media stream closed after ${sent}B")
    }

    private fun respondEmpty(output: BufferedOutputStream, code: Int, reason: String, extra: String = "") {
        val text = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\n$extra" +
            "Connection: close\r\n\r\n"
        output.write(text.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    /** Returns (start, end) for a single byte range, or null when it cannot be served. */
    private fun parseRange(header: String, total: Long): Pair<Long, Long>? {
        val value = header.trim()
        if (!value.startsWith("bytes=", ignoreCase = true)) return null
        val spec = value.substring(6).trim()
        if (spec.isEmpty() || spec.contains(',')) return null
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        if (total <= 0L) return null
        val left = spec.substring(0, dash).trim()
        val right = spec.substring(dash + 1).trim()
        return if (left.isEmpty()) {
            // Suffix range: last N bytes.
            val suffix = right.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            val start = maxOf(0L, total - suffix)
            start to (total - 1L)
        } else {
            val start = left.toLongOrNull() ?: return null
            val requestedEnd = if (right.isEmpty()) total - 1L else (right.toLongOrNull() ?: return null)
            if (start < 0L || start >= total || requestedEnd < start) return null
            val end = minOf(requestedEnd, total - 1L)
            start to end
        }
    }

    private fun readHead(input: BufferedInputStream): String? {
        val bytes = java.io.ByteArrayOutputStream()
        var matched = 0
        while (bytes.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) break
            bytes.write(b)
            when {
                matched == 0 && b == CR -> matched = 1
                matched == 1 && b == LF -> matched = 2
                matched == 2 && b == CR -> matched = 3
                matched == 3 && b == LF -> {
                    val raw = bytes.toByteArray()
                    return String(raw, 0, raw.size - 4, Charsets.ISO_8859_1)
                }
                else -> matched = if (b == CR) 1 else 0
            }
        }
        return null
    }

    private fun isLanClient(address: InetAddress): Boolean {
        if (address.isLoopbackAddress) return true
        if (address is Inet4Address) return address.isSiteLocalAddress
        if (address is Inet6Address) {
            if (address.isLinkLocalAddress) return true
            val first = address.address[0].toInt() and 0xFF
            return (first and 0xFE) == 0xFC // unique local fc00::/7
        }
        return false
    }

    private fun randomToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val CR = '\r'.code
        const val LF = '\n'.code
        const val MAX_HEADER_BYTES = 16 * 1024
    }
}
