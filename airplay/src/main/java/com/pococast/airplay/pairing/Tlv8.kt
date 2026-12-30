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

import java.io.ByteArrayOutputStream

/**
 * TLV8 (type, length, value) encoding used by HomeKit Accessory Protocol
 * pairing messages. Each entry is one type byte, one length byte (0..255) and
 * the value. Values longer than 255 bytes are split across consecutive entries
 * with the same type; [decode] joins those fragments back in order.
 *
 * Type numbers follow pyatv's `pyatv/auth/hap_tlv8.py` (MIT).
 */
object Tlv8 {
    const val METHOD = 0x00
    const val IDENTIFIER = 0x01
    const val SALT = 0x02
    const val PUBLIC_KEY = 0x03
    const val PROOF = 0x04
    const val ENCRYPTED_DATA = 0x05
    const val STATE = 0x06
    const val SEQ_NO = 0x06
    const val ERROR = 0x07
    const val BACKOFF = 0x08
    const val SIGNATURE = 0x0A
    const val NAME = 0x11
    const val FLAGS = 0x13

    fun encode(entries: List<Pair<Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((type, value) in entries) {
            if (value.isEmpty()) {
                out.write(type and 0xFF)
                out.write(0)
                continue
            }
            var offset = 0
            while (offset < value.size) {
                val chunk = minOf(255, value.size - offset)
                out.write(type and 0xFF)
                out.write(chunk)
                out.write(value, offset, chunk)
                offset += chunk
            }
        }
        return out.toByteArray()
    }

    /**
     * Decodes TLV8 bytes into type -> joined value. A truncated trailing entry
     * is ignored, matching pyatv's tolerant reader.
     */
    fun decode(data: ByteArray): Map<Int, ByteArray> {
        val buckets = LinkedHashMap<Int, ByteArrayOutputStream>()
        var pos = 0
        while (pos + 2 <= data.size) {
            val type = data[pos].toInt() and 0xFF
            val length = data[pos + 1].toInt() and 0xFF
            pos += 2
            if (pos + length > data.size) break
            val bucket = buckets.getOrPut(type) { ByteArrayOutputStream() }
            bucket.write(data, pos, length)
            pos += length
        }
        val out = LinkedHashMap<Int, ByteArray>()
        for ((type, value) in buckets) out[type] = value.toByteArray()
        return out
    }
}
