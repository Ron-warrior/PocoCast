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

package com.pococast.airplay

/**
 * One AirPlay receiver found on the local network via mDNS `_airplay._tcp`.
 *
 * [txtRecords] keeps the raw DNS-SD TXT entries (`model`, `osvers`, `deviceid`,
 * `features`, `srcvers`, ...) because the pairing and diagnostics code may need
 * values this model does not promote to its own fields.
 */
data class AirplayDevice(
    val name: String,
    val host: String,
    val port: Int,
    val model: String = "",
    val osVersion: String = "",
    val deviceId: String = "",
    val featuresRaw: String = "",
    val txtRecords: Map<String, String> = emptyMap()
) {
    val id: String get() = "$host:$port"

    /** True for Apple TV hardware (`model` starts with `AppleTV`, e.g. AppleTV14,1). */
    val isAppleTv: Boolean get() = model.startsWith("AppleTV", ignoreCase = true)
}
