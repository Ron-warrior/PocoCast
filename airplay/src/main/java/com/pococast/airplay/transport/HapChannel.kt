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
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * HomeKit Accessory Protocol (HAP) encrypted transport.
 *
 * Both the AirPlay control connection and the receiver event channel wrap
 * their TCP byte stream in this frame format (HAP specification, section
 * 5.2.2):
 *
 * ```
 * [2-byte little-endian plaintext length (1..1024)] [ChaCha20-Poly1305 ciphertext + 16-byte tag]
 * ```
 *
 * Each direction keeps its own frame counter starting at zero. The nonce is
 * `00000000 || counter (8-byte little-endian)`, and the two length bytes are
 * the AEAD additional authenticated data. Keys are derived by [HapCrypto]:
 * `Control-Salt` for the RTSP connection and `Events-Salt` with the key
 * directions swapped for the event channel.
 */
class HapChannel(
    private val input: InputStream,
    private val output: OutputStream,
    private val writeKey: ByteArray,
    private val readKey: ByteArray
) : Closeable {

    private var outCounter = 0L
    private var inCounter = 0L
    private var closed = false

    /** Encrypts [plaintext] in frames of at most 1024 bytes and flushes it. */
    @Synchronized
    fun send(plaintext: ByteArray) {
        var offset = 0
        while (offset < plaintext.size) {
            val length = minOf(MAX_FRAME, plaintext.size - offset)
            val lengthBytes = byteArrayOf(
                (length and 0xFF).toByte(),
                ((length shr 8) and 0xFF).toByte()
            )
            val chunk = plaintext.copyOfRange(offset, offset + length)
            val sealed = HapCrypto.seal(writeKey, HapCrypto.frameNonce(outCounter), chunk, lengthBytes)
            output.write(lengthBytes)
            output.write(sealed)
            outCounter++
            offset += length
        }
        output.flush()
    }

    /**
     * Reads and authenticates exactly one frame. Returns `null` on a clean end
     * of stream before the first length byte, and throws [IOException] on a
     * truncated frame, an invalid frame length, or an authentication failure.
     */
    fun read(): ByteArray? {
        val first = input.read()
        if (first == -1) return null
        val second = input.read()
        if (second == -1) throw EOFException("truncated HAP frame length")
        val lengthBytes = byteArrayOf(first.toByte(), second.toByte())
        val length = (first and 0xFF) or ((second and 0xFF) shl 8)
        if (length !in 1..MAX_FRAME) {
            throw IOException("invalid HAP frame length: $length")
        }
        val sealed = ByteArray(length + TAG_LENGTH)
        readFully(sealed, "HAP frame body")
        val nonce = HapCrypto.frameNonce(inCounter)
        val plain = try {
            HapCrypto.open(readKey, nonce, sealed, lengthBytes)
        } catch (e: Exception) {
            throw IOException("HAP frame authentication failed", e)
        }
        inCounter++
        return plain
    }

    private fun readFully(destination: ByteArray, what: String) {
        var offset = 0
        while (offset < destination.size) {
            val count = input.read(destination, offset, destination.size - offset)
            if (count == -1) {
                throw EOFException("truncated $what after $offset of ${destination.size} bytes")
            }
            offset += count
        }
    }

    /** Closes both streams quietly. The owning socket may still need closing. */
    override fun close() {
        if (closed) return
        closed = true
        runCatching { input.close() }
        runCatching { output.close() }
    }

    companion object {
        /** Maximum plaintext bytes in one HAP frame (HAP section 5.2.2). */
        const val MAX_FRAME = 1024
        const val TAG_LENGTH = 16
    }
}
