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

package com.pococast.airplay.discovery

/**
 * DNS-SD TXT helpers for `_airplay._tcp` services.
 *
 * Apple TV advertises `model` (for example `AppleTV14,1`), `osvers`, `deviceid`
 * (the receiver's Wi-Fi MAC), `features` (two comma-separated hex bitfields),
 * `srcvers` and a few optional keys. Values are plain strings; one-letter
 * aliases (`am`, `osv`, `ft`) appear on some third-party receivers, so the
 * lookups fall back to them.
 */
object AirplayTxt {

    /** Copies a map of nullable strings into a clean, non-null TXT map. */
    fun parseTxt(attributes: Map<String, String?>?): Map<String, String> {
        if (attributes == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((rawKey, rawValue) in attributes) {
            val key = rawKey.trim().trimEnd('.')
            if (key.isEmpty()) continue
            out[key] = rawValue?.trim().orEmpty()
        }
        return out
    }

    /** Converts Android's byte-valued TXT map into strings. */
    fun parseTxtBytes(attributes: Map<String, ByteArray>?): Map<String, String> {
        if (attributes == null) return emptyMap()
        val text = LinkedHashMap<String, String?>()
        for ((key, value) in attributes) {
            text[key] = value.toString(Charsets.UTF_8)
        }
        return parseTxt(text)
    }

    fun modelOf(txt: Map<String, String>): String =
        txt["model"]?.takeIf { it.isNotBlank() }
            ?: txt["am"]?.takeIf { it.isNotBlank() }
            ?: ""

    fun osVersionOf(txt: Map<String, String>): String =
        txt["osvers"]?.takeIf { it.isNotBlank() }
            ?: txt["osv"]?.takeIf { it.isNotBlank() }
            ?: ""

    fun deviceIdOf(txt: Map<String, String>): String =
        txt["deviceid"]?.takeIf { it.isNotBlank() }
            ?: txt["mac"]?.takeIf { it.isNotBlank() }
            ?: ""

    fun featuresOf(txt: Map<String, String>): String =
        txt["features"]?.takeIf { it.isNotBlank() }
            ?: txt["ft"]?.takeIf { it.isNotBlank() }
            ?: ""

    /**
     * True when the TXT model names Apple TV hardware. The service name is a
     * secondary hint only: people rename their Apple TVs, so the model wins.
     */
    fun isAppleTv(txt: Map<String, String>, name: String = ""): Boolean {
        val model = modelOf(txt)
        if (model.startsWith("AppleTV", ignoreCase = true)) return true
        if (model.isEmpty() && name.contains("Apple TV", ignoreCase = true)) return true
        return false
    }
}
