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
 * Picks the sender backend and forwards casting calls to it.
 *
 * The backend follows the "Use the built-in AirPlay sender" switch in Extras
 * (`sender.builtin`, off by default). Changing the switch stops the old
 * backend and starts a fresh one, so a cast never mixes the two senders.
 */
class CastController {

    private var backend: CastBackend? = null
    private var backendBuiltIn: Boolean? = null

    val devices: List<CastDevice>
        get() = backend?.devices ?: emptyList()

    private fun backendFor(context: Context): CastBackend {
        val builtIn = Prefs.isOn(context, "sender.builtin")
        val current = backend
        if (current != null && backendBuiltIn == builtIn) return current
        current?.let {
            runCatching { it.stopDiscovery() }
            runCatching { it.stop() }
        }
        val app = context.applicationContext
        val next: CastBackend = if (builtIn) BuiltInCastBackend(app) else LegacyCastBackend(app)
        backend = next
        backendBuiltIn = builtIn
        Diag.log("sender: backend=" + if (builtIn) "builtin" else "airsonic")
        return next
    }

    fun startDiscovery(context: Context, onChanged: () -> Unit, onError: (String) -> Unit) {
        backendFor(context).startDiscovery(onChanged, onError)
    }

    fun stopDiscovery() {
        backend?.stopDiscovery()
    }

    fun cast(
        context: Context,
        target: CastDevice,
        raw: String,
        say: (String) -> Unit,
        askPin: () -> String?
    ) {
        backendFor(context).cast(context, target, raw, say, askPin)
    }

    fun stop() {
        backend?.stop()
    }

    fun about(): String = backend?.about() ?: "backend: none"
}
