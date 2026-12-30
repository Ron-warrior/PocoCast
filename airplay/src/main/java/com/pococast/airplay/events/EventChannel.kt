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

package com.pococast.airplay.events

import com.pococast.airplay.crypto.HapCrypto
import com.pococast.airplay.transport.HapChannel
import com.pococast.airplay.transport.HttpMessageReader
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * AirPlay 2 event channel.
 *
 * The first SETUP response publishes an `eventPort`. The sender opens a
 * second TCP connection to that port, encrypts it with HAP frames using keys
 * derived from `Events-Salt`, and acknowledges every request the receiver
 * pushes (status events, buffer-stream negotiation) with an empty `200 OK`.
 * Skipping this channel can leave the receiver holding back the RECORD
 * response, so the session never starts playing.
 *
 * Key directions are reversed relative to the control connection because the
 * receiver acts as the client on this socket: we send with
 * `Events-Read-Encryption-Key` and receive with `Events-Write-Encryption-Key`
 * (see [HapCrypto.deriveEventKeys]).
 */
class EventChannel(
    private val host: String,
    private val port: Int,
    sharedSecret: ByteArray,
    private val onEvent: (firstLine: String, body: ByteArray) -> Unit = { _, _ -> },
    private val log: (String) -> Unit = {}
) : Closeable {

    private val writeKey: ByteArray
    private val readKey: ByteArray

    init {
        val keys = HapCrypto.deriveEventKeys(sharedSecret)
        writeKey = keys.first
        readKey = keys.second
    }

    private var socket: Socket? = null
    private var channel: HapChannel? = null
    private var reader: HttpMessageReader? = null
    private var worker: Thread? = null

    @Volatile
    private var running = false

    /** Number of receiver requests acknowledged since [start]. */
    @Volatile
    var eventsSeen: Int = 0
        private set

    val isRunning: Boolean get() = running

    /**
     * Connects to `host:port` and starts the acknowledge loop. Returns false
     * when the connection cannot be established; the caller may continue (the
     * event channel is helpful but not always reachable).
     */
    fun start(): Boolean {
        if (running) return true
        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            s.soTimeout = 0
            val input = BufferedInputStream(s.getInputStream())
            val output = BufferedOutputStream(s.getOutputStream())
            val hap = HapChannel(input, output, writeKey, readKey)
            val messageReader = HttpMessageReader { hap.read() }
            socket = s
            channel = hap
            reader = messageReader
            eventsSeen = 0
            running = true
            worker = thread(name = "airplay-events", isDaemon = true) {
                serveLoop(hap, messageReader)
            }
            log("event channel connected to $host:$port")
            true
        } catch (e: Exception) {
            log("event channel connect failed: ${e.message}")
            close()
            false
        }
    }

    private fun serveLoop(hap: HapChannel, messageReader: HttpMessageReader) {
        try {
            while (running) {
                val request = messageReader.readRequest() ?: break
                eventsSeen++
                runCatching { onEvent(request.requestLine, request.body) }
                    .onFailure { log("event callback failed: ${it.message}") }
                val response = buildResponse(request.headers["server"], request.headers["cseq"])
                hap.send(response.toByteArray(Charsets.US_ASCII))
            }
        } catch (e: Exception) {
            if (running) log("event channel closed: ${e.message}")
        } finally {
            running = false
        }
    }

    private fun buildResponse(server: String?, cseq: String?): String = buildString {
        append("RTSP/1.0 200 OK\r\n")
        append("Content-Length: 0\r\n")
        append("Audio-Latency: 0\r\n")
        if (server != null) append("Server: ").append(server).append("\r\n")
        if (cseq != null) append("CSeq: ").append(cseq).append("\r\n")
        append("\r\n")
    }

    override fun close() {
        running = false
        runCatching { channel?.close() }
        runCatching { socket?.close() }
        channel = null
        socket = null
        reader = null
        worker?.let { runCatching { it.join(500) } }
        worker = null
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5000
    }
}
