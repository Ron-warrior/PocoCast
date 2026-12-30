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
import com.pococast.airplay.pairing.PairingIo
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * One TCP connection to an AirPlay receiver.
 *
 * HAP pairing runs over plain HTTP on this connection, and the receiver binds
 * the pairing state to the TCP stream (M1 and M3 must use the same socket).
 * After pair-verify (or transient / one-time pair-setup) the caller hands the
 * shared secret to [upgrade]; from then on every byte goes through a
 * [HapChannel] with keys derived from `Control-Salt`, and RTSP/HTTP requests
 * use [request]. Once encrypted, the plaintext [post] method is refused so a
 * caller cannot accidentally leak a request.
 *
 * [request] is intentionally not synchronized: the session layer serialises
 * requests because a single encrypted stream must carry one response per
 * request, in order.
 */
class AirplayConnection private constructor(private val socket: Socket) : PairingIo, Closeable {

    private val hostAddress: String = socket.inetAddress.hostAddress ?: "0.0.0.0"
    private val input = BufferedInputStream(socket.getInputStream())
    private val output = BufferedOutputStream(socket.getOutputStream())
    private val plainReader = HttpMessageReader { readRawChunk() }

    private var channel: HapChannel? = null
    private var encryptedReader: HttpMessageReader? = null

    @Volatile
    private var closed = false

    val localAddress: InetAddress get() = socket.localAddress

    var soTimeoutMs: Int
        get() = socket.soTimeout
        set(value) {
            socket.soTimeout = value
        }

    val isEncrypted: Boolean get() = channel != null

    /**
     * Sends one plaintext HTTP POST (used for `/pair-pin-start`, `/pair-setup`
     * and `/pair-verify`) and waits for its response. Exceptions propagate:
     * retrying a pairing step on a fresh socket would lose the pairing state.
     */
    override fun post(path: String, body: ByteArray, headers: Map<String, String>): HttpResponse {
        check(!isEncrypted) { "connection is already encrypted" }
        check(!closed) { "connection is closed" }
        val merged = LinkedHashMap<String, String>()
        merged["Host"] = hostAddress
        for ((name, value) in headers) {
            if (name.equals("Host", ignoreCase = true) || name.equals("Content-Length", ignoreCase = true)) continue
            merged[name] = value
        }
        merged["Content-Length"] = body.size.toString()
        val wire = HttpCodec.encodeRequest("POST", path, "HTTP/1.1", merged, body)
        output.write(wire)
        output.flush()
        return plainReader.readResponse() ?: throw IOException("connection closed before response to $path")
    }

    /**
     * Switches the existing TCP connection to HAP encryption with the control
     * channel keys derived from [sharedSecret] (the raw X25519 shared secret
     * from pair-verify, or the SRP session key from transient / one-time
     * pair-setup). Must be called exactly once, after the last plaintext
     * response has been read.
     */
    fun upgrade(sharedSecret: ByteArray) {
        check(!isEncrypted) { "connection is already encrypted" }
        check(!closed) { "connection is closed" }
        val (writeKey, readKey) = HapCrypto.deriveControlKeys(sharedSecret)
        val hap = HapChannel(input, output, writeKey, readKey)
        channel = hap
        encryptedReader = HttpMessageReader { hap.read() }
    }

    /**
     * Sends one RTSP or HTTP request over the encrypted channel and returns
     * the matching response. Throws [IOException] if the peer closes the
     * connection or sends a malformed message.
     */
    fun request(
        method: String,
        target: String,
        protocol: String = "RTSP/1.0",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0)
    ): HttpResponse {
        val hap = channel ?: throw IllegalStateException("connection is not encrypted")
        val reader = encryptedReader ?: throw IllegalStateException("connection is not encrypted")
        val wire = HttpCodec.encodeRequest(method, target, protocol, headers, body)
        hap.send(wire)
        return reader.readResponse() ?: throw IOException("connection closed before response to $method $target")
    }

    private fun readRawChunk(): ByteArray? {
        val buffer = ByteArray(8192)
        val count = input.read(buffer)
        return if (count < 0) null else if (count == 0) ByteArray(0) else buffer.copyOf(count)
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { channel?.close() }
        runCatching { input.close() }
        runCatching { output.close() }
        runCatching { socket.close() }
    }

    companion object {
        /** Opens a TCP connection to [host]:[port] with [timeoutMs] connect/read timeout. */
        fun connect(host: String, port: Int, timeoutMs: Int = 5000): AirplayConnection {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                return AirplayConnection(socket)
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw e
            }
        }
    }
}
