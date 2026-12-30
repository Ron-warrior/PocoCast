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

package com.pococast.airplay.pairing

import com.pococast.airplay.transport.HttpCodec
import com.pococast.airplay.transport.HttpMessageReader
import com.pococast.airplay.transport.HttpResponse
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Minimal persistent HTTP client used only by the pairing tests. Keeping it
 * independent of the transport module lets the pairing layer be tested on its
 * own against [FakePairingServer].
 */
class RawPairingIo(
    host: String,
    port: Int,
    timeoutMs: Int = 5000
) : PairingIo, Closeable {
    private val socket = Socket().apply {
        tcpNoDelay = true
        soTimeout = timeoutMs
        connect(InetSocketAddress(host, port), timeoutMs)
    }
    private val input = BufferedInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()
    private val reader = HttpMessageReader {
        val buf = ByteArray(8192)
        val n = input.read(buf)
        if (n < 0) null else buf.copyOf(n)
    }

    override fun post(path: String, body: ByteArray, headers: Map<String, String>): HttpResponse {
        val request = HttpCodec.encodeRequest("POST", path, "HTTP/1.1", headers, body)
        output.write(request)
        output.flush()
        return reader.readResponse() ?: throw IOException("connection closed before response")
    }

    override fun close() {
        runCatching { socket.close() }
    }
}
