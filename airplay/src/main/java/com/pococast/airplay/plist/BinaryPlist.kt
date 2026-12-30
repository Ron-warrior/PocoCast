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

package com.pococast.airplay.plist

import java.io.ByteArrayOutputStream

/**
 * Minimal Apple binary property list (`bplist00`) encoder and decoder.
 *
 * AirPlay request bodies (SETUP, /command, /play) are binary plists and
 * Android has no plist API. Supported values: null, Boolean, Int/Long, Float,
 * Double, String (ASCII and UTF-16), ByteArray, List and Map with String keys.
 *
 * Encoding emits children before their parents and points the trailer at the
 * root, which keeps the writer simple while remaining valid for Python's
 * `plistlib` and Apple's receivers. The decoder validates every offset and
 * length from the trailer before allocating, because response bodies come from
 * another device on the network.
 */
object BinaryPlist {

    fun encode(value: Any?): ByteArray {
        val objects = ArrayList<Obj>()
        val root = add(value, objects)
        val out = ByteArrayOutputStream()
        out.write("bplist00".toByteArray(Charsets.US_ASCII))

        val offsets = IntArray(objects.size)
        for (i in objects.indices) {
            offsets[i] = out.size()
            objects[i].write(out, refSize = byteWidth(objects.size))
        }
        val offsetTableStart = out.size()
        val offsetSize = byteWidth((offsets.maxOrNull() ?: 0) + 1)
        for (offset in offsets) writeSized(out, offset.toLong(), offsetSize)

        val trailer = ByteArray(32)
        trailer[6] = offsetSize.toByte()
        trailer[7] = byteWidth(objects.size).toByte()
        writeLong(trailer, 8, objects.size.toLong())
        writeLong(trailer, 16, root.toLong())
        writeLong(trailer, 24, offsetTableStart.toLong())
        out.write(trailer)
        return out.toByteArray()
    }

    fun decode(data: ByteArray): Any? {
        require(data.size >= 40) { "plist too short" }
        require(String(data, 0, 8, Charsets.US_ASCII) == "bplist00") { "not a bplist00 file" }
        val trailerStart = data.size - 32
        val offsetSize = data[trailerStart + 6].toInt() and 0xFF
        val refSize = data[trailerStart + 7].toInt() and 0xFF
        val numObjects = readLong(data, trailerStart + 8)
        val topObject = readLong(data, trailerStart + 16)
        val offsetTable = readLong(data, trailerStart + 24)

        require(offsetSize in 1..8 && refSize in 1..8) { "bad plist trailer widths" }
        require(numObjects in 1..(data.size - 8).toLong()) { "bad plist object count: $numObjects" }
        require(topObject in 0 until numObjects) { "bad plist top object: $topObject" }
        require(offsetTable >= 8) { "bad plist offset table position: $offsetTable" }
        require(offsetTable + numObjects * offsetSize <= trailerStart.toLong()) {
            "plist offset table out of bounds"
        }

        val offsets = IntArray(numObjects.toInt())
        for (i in offsets.indices) {
            val at = offsetTable + i.toLong() * offsetSize
            val offset = readSized(data, at.toInt(), offsetSize)
            require(offset >= 8 && offset < trailerStart.toLong()) { "bad plist object offset: $offset" }
            offsets[i] = offset.toInt()
        }
        return Decoder(data, offsets, refSize).readObject(topObject.toInt())
    }

    // ---- encoding ----

    private fun add(value: Any?, out: ArrayList<Obj>): Int {
        when (value) {
            null -> out.add(Obj.Null)
            is Boolean -> out.add(Obj.Bool(value))
            is Int -> out.add(Obj.IntObj(value.toLong()))
            is Long -> out.add(Obj.IntObj(value))
            is Short -> out.add(Obj.IntObj(value.toLong()))
            is Byte -> out.add(Obj.IntObj(value.toLong()))
            is Float -> out.add(Obj.Real32(value))
            is Double -> out.add(Obj.Real64(value))
            is String -> out.add(Obj.Str(value))
            is ByteArray -> out.add(Obj.DataObj(value.copyOf()))
            is Map<*, *> -> {
                val keyRefs = IntArray(value.size)
                val valueRefs = IntArray(value.size)
                var i = 0
                for ((k, v) in value) {
                    require(k is String) { "plist dictionaries need String keys" }
                    keyRefs[i] = add(k, out)
                    valueRefs[i] = add(v, out)
                    i++
                }
                out.add(Obj.Dict(keyRefs, valueRefs))
            }
            is List<*> -> {
                val refs = IntArray(value.size)
                for (i in value.indices) refs[i] = add(value[i], out)
                out.add(Obj.Arr(refs))
            }
            is Array<*> -> {
                val refs = IntArray(value.size)
                for (i in value.indices) refs[i] = add(value[i], out)
                out.add(Obj.Arr(refs))
            }
            else -> throw IllegalArgumentException("unsupported plist value: ${value::class.java.name}")
        }
        return out.size - 1
    }

    private sealed class Obj {
        abstract fun write(out: ByteArrayOutputStream, refSize: Int)

        object Null : Obj() {
            override fun write(out: ByteArrayOutputStream, refSize: Int) {
                out.write(0x00)
            }
        }

        class Bool(val value: Boolean) : Obj() {
            override fun write(out: ByteArrayOutputStream, refSize: Int) {
                out.write(if (value) 0x09 else 0x08)
            }
        }

        class IntObj(val value: Long) : Obj() {
            override fun write(out: ByteArrayOutputStream, refSize: Int) {
                val v = value
                if (v < 0) {
                    out.write(0x13)
                    writeSized(out, v, 8)
                } else if (v <= 0xFFL) {
                    out.write(0x10)
                    writeSized(out, v, 1)
                } else if (v <= 0xFFFFL) {
                    out.write(0x11)
                    writeSized(out, v, 2)
                } else if (v <= 0xFFFFFFFFL) {
                    out.write(0x12)
                    writeSized(out, v, 4)
                } else {
                    out.write(0x13)
                    writeSized(out, v, 8)
                }
            }
        }

        class Real32(val value: Float) : Obj() {
            override fun write(out: ByteArrayOutputStream, refSize: Int) {
                out.write(0x22)
                writeSized(out, java.lang.Float.floatToRawIntBits(value).toLong() and 0xFFFFFFFFL, 4)
            }
        }

        class Real64(val value: Double) : Obj() {
            override fun write(out: ByteArrayOutputStream, refSize: Int) {
                out.write(0x23)
                writeSized(out, java.lang.Double.doubleToRawLongBits(value), 8)
            }
        }

        class Str(val value: String) : Obj() {
            override fun write(out: ByteArrayOutputStream, refSize: Int) {
                if (value.all { it.code < 0x80 }) {
                    writeCountMarker(0x50, value.length, out)
                    out.write(value.toByteArray(Charsets.US_ASCII))
                } else {
                    val chars = value.toCharArray()
                    writeCountMarker(0x60, chars.size, out)
                    for (c in chars) {
                        out.write((c.code shr 8) and 0xFF)
                        out.write(c.code and 0xFF)
                    }
                }
            }
        }

        class DataObj(val value: ByteArray) : Obj() {
            override fun write(out: ByteArrayOutputStream, refSize: Int) {
                writeCountMarker(0x40, value.size, out)
                out.write(value)
            }
        }

        class Arr(val refs: IntArray) : Obj() {
            override fun write(out: ByteArrayOutputStream, refSize: Int) {
                writeCountMarker(0xA0, refs.size, out)
                for (ref in refs) writeSized(out, ref.toLong(), refSize)
            }
        }

        class Dict(val keyRefs: IntArray, val valueRefs: IntArray) : Obj() {
            override fun write(out: ByteArrayOutputStream, refSize: Int) {
                writeCountMarker(0xD0, keyRefs.size, out)
                for (ref in keyRefs) writeSized(out, ref.toLong(), refSize)
                for (ref in valueRefs) writeSized(out, ref.toLong(), refSize)
            }
        }
    }

    private fun writeCountMarker(nibble: Int, count: Int, out: ByteArrayOutputStream) {
        if (count < 15) {
            out.write(nibble or count)
            return
        }
        out.write(nibble or 0x0F)
        val marker: Int
        val width: Int
        when {
            count <= 0xFF -> { marker = 0x10; width = 1 }
            count <= 0xFFFF -> { marker = 0x11; width = 2 }
            else -> { marker = 0x12; width = 4 }
        }
        out.write(marker)
        writeSized(out, count.toLong(), width)
    }

    private fun writeSized(out: ByteArrayOutputStream, value: Long, width: Int) {
        for (i in width - 1 downTo 0) out.write(((value ushr (8 * i)) and 0xFF).toInt())
    }

    private fun writeLong(buf: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) buf[offset + i] = ((value ushr (8 * (7 - i))) and 0xFF).toByte()
    }

    private fun byteWidth(maxValue: Int): Int = when {
        maxValue <= 0xFF -> 1
        maxValue <= 0xFFFF -> 2
        maxValue <= 0xFFFFFF -> 3
        else -> 4
    }

    // ---- decoding ----

    private class Decoder(
        private val data: ByteArray,
        private val offsets: IntArray,
        private val refSize: Int
    ) {
        private var depth = 0

        fun readObject(index: Int): Any? {
            require(index in offsets.indices) { "plist object reference out of range: $index" }
            require(++depth <= 64) { "plist nesting too deep" }
            try {
                return readInner(index)
            } finally {
                depth--
            }
        }

        private fun readInner(index: Int): Any? {
            var pos = offsets[index]
            require(pos in 8 until data.size - 32) { "plist object offset out of range: $pos" }
            val marker = data[pos].toInt() and 0xFF
            val type = marker and 0xF0
            val nibble = marker and 0x0F
            pos++
            return when (type) {
                0x00 -> when (nibble) {
                    0x00 -> null
                    0x08 -> false
                    0x09 -> true
                    else -> throw IllegalArgumentException("unsupported plist marker 0x%02x".format(marker))
                }
                0x10 -> {
                    require(nibble <= 3) { "unsupported plist integer width" }
                    val width = 1 shl nibble
                    require(pos + width <= data.size - 32) { "plist integer out of bounds" }
                    if (width == 8) readSized(data, pos, 8) else readSized(data, pos, width)
                }
                0x20 -> when (nibble) {
                    2 -> {
                        require(pos + 4 <= data.size - 32) { "plist real out of bounds" }
                        java.lang.Float.intBitsToFloat(readSized(data, pos, 4).toInt()).toFloat()
                    }
                    3 -> {
                        require(pos + 8 <= data.size - 32) { "plist real out of bounds" }
                        java.lang.Double.longBitsToDouble(readSized(data, pos, 8))
                    }
                    else -> throw IllegalArgumentException("unsupported plist real width")
                }
                0x40 -> {
                    val (length, start) = readCount(nibble, pos)
                    require(length >= 0 && start + length <= data.size - 32) { "plist data out of bounds" }
                    data.copyOfRange(start, start + length)
                }
                0x50 -> {
                    val (length, start) = readCount(nibble, pos)
                    require(length >= 0 && start + length <= data.size - 32) { "plist string out of bounds" }
                    String(data, start, length, Charsets.US_ASCII)
                }
                0x60 -> {
                    val (length, start) = readCount(nibble, pos)
                    require(length >= 0 && start.toLong() + 2L * length <= (data.size - 32).toLong()) {
                        "plist string out of bounds"
                    }
                    String(data, start, length * 2, Charsets.UTF_16BE)
                }
                0xA0, 0xC0 -> {
                    val (length, start) = readCount(nibble, pos)
                    require(length >= 0 && start.toLong() + length.toLong() * refSize <= (data.size - 32).toLong()) {
                        "plist array out of bounds"
                    }
                    val list = ArrayList<Any?>(length)
                    for (i in 0 until length) {
                        val ref = readSized(data, start + i * refSize, refSize)
                        require(ref < offsets.size) { "plist array reference out of range" }
                        list.add(readObject(ref.toInt()))
                    }
                    list
                }
                0xD0 -> {
                    val (length, start) = readCount(nibble, pos)
                    val valuesStart = start.toLong() + length.toLong() * refSize
                    require(length >= 0 && valuesStart + length.toLong() * refSize <= (data.size - 32).toLong()) {
                        "plist dictionary out of bounds"
                    }
                    val map = LinkedHashMap<String, Any?>()
                    for (i in 0 until length) {
                        val keyRef = readSized(data, start + i * refSize, refSize)
                        val valRef = readSized(data, (valuesStart + i.toLong() * refSize).toInt(), refSize)
                        require(keyRef < offsets.size && valRef < offsets.size) { "plist dictionary reference out of range" }
                        val key = readObject(keyRef.toInt()) as? String
                            ?: throw IllegalArgumentException("plist dictionary key is not a string")
                        map[key] = readObject(valRef.toInt())
                    }
                    map
                }
                else -> throw IllegalArgumentException("unsupported plist object type 0x%02x".format(marker))
            }
        }

        /** Reads an inline count nibble, or the integer object that follows 0x?F. */
        private fun readCount(nibble: Int, pos: Int): Pair<Int, Int> {
            if (nibble != 0x0F) return nibble to pos
            require(pos < data.size - 32) { "plist count marker out of bounds" }
            val marker = data[pos].toInt() and 0xFF
            require(marker and 0xF0 == 0x10) { "plist count is not an integer" }
            val width = 1 shl (marker and 0x0F)
            require(width <= 4) { "plist count too large" }
            require(pos + 1 + width <= data.size - 32) { "plist count out of bounds" }
            val count = readSized(data, pos + 1, width)
            require(count in 0..data.size.toLong()) { "plist count out of range: $count" }
            return count.toInt() to (pos + 1 + width)
        }
    }

    private fun readSized(data: ByteArray, offset: Int, width: Int): Long {
        var value = 0L
        for (i in 0 until width) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return value
    }

    private fun readLong(data: ByteArray, offset: Int): Long = readSized(data, offset, 8)
}
