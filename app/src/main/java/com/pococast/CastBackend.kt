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

import android.content.Context

/**
 * One AirPlay receiver as the UI sees it, independent of which sender backend
 * found it. The built-in backend fills [model] from the DNS-SD TXT record; the
 * legacy backend also keeps the full [txtRecords] map.
 */
data class CastDevice(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val model: String = "",
    val txtRecords: Map<String, String> = emptyMap()
)

/**
 * Everything [CastController] needs from a sender implementation.
 *
 * There are two: [LegacyCastBackend] wraps the AirSonic library fetched by
 * `scripts/bootstrap.sh`, and [BuiltInCastBackend] uses the GPL-3.0 `:airplay`
 * module in this repository. Casting calls block on the caller's worker
 * thread, so implementations may use plain sockets and sleeps.
 */
interface CastBackend {
    val devices: List<CastDevice>

    fun startDiscovery(onChanged: () -> Unit, onError: (String) -> Unit)
    fun stopDiscovery()

    /** Pairs with [target] if needed and casts [raw]. [askPin] blocks for the PIN. */
    fun cast(
        context: Context,
        target: CastDevice,
        raw: String,
        say: (String) -> Unit,
        askPin: () -> String?
    )

    fun stop()

    /** Context block for the diagnostics report. */
    fun about(): String
}
