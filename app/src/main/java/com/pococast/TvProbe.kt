package com.pococast

import java.net.InetSocketAddress
import java.net.Socket

/**
 * Answers the question a failed cast always raises: is the TV even reachable?
 * A plain TCP connect to the AirPlay port, with a short timeout, because an
 * unreachable TV and a refusing TV look the same from inside the sender.
 */
object TvProbe {

    private const val AIRPLAY_PORT = 7000

    /** Runs on a background thread; returns a sentence to show the user. */
    fun check(host: String, port: Int = AIRPLAY_PORT, timeoutMs: Int = 1800): String {
        val started = System.currentTimeMillis()
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            val took = System.currentTimeMillis() - started
            Diag.log("probe: " + host + ":" + port + " answered in " + took + "ms")
            host + " answered on port " + port + " in " + took + "ms. The TV is reachable."
        }.getOrElse { t ->
            Diag.log("probe: " + host + ":" + port + " failed -- " + t.javaClass.simpleName)
            host + " did not answer on port " + port + " (" +
                (t.message ?: t.javaClass.simpleName) + "). TV asleep, on another network, " +
                "or AirPlay switched off."
        }
    }
}
