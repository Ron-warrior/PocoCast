package com.pococast

import android.content.Context

/**
 * The small bits of memory that make the app feel less like a blank form:
 * the last few links someone cast, and the TV they sent it to. Kept in its own
 * file so clearing the switches in Extras does not wipe it.
 */
object Recents {

    private const val FILE = "pococast-recents"
    private const val KEY_LINKS = "links"
    private const val KEY_HOST = "tv_host"
    private const val KEY_NAME = "tv_name"
    private const val KEEP = 6

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun links(context: Context): List<String> =
        prefs(context).getString(KEY_LINKS, "").orEmpty()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

    /** Newest first, duplicates moved up instead of repeated. */
    fun remember(context: Context, url: String) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        val next = (listOf(trimmed) + links(context).filterNot { it == trimmed }).take(KEEP)
        prefs(context).edit().putString(KEY_LINKS, next.joinToString("\n")).apply()
        Diag.log("history: remembered a link (" + next.size + " kept)")
    }

    fun forget(context: Context) {
        prefs(context).edit().remove(KEY_LINKS).apply()
        Diag.log("history: cleared")
    }

    fun rememberTv(context: Context, host: String, name: String) {
        prefs(context).edit().putString(KEY_HOST, host).putString(KEY_NAME, name).apply()
    }

    /** Last TV as host to name, or null if nothing has been cast yet. */
    fun lastTv(context: Context): Pair<String, String>? {
        val host = prefs(context).getString(KEY_HOST, null)?.trim().orEmpty()
        if (host.isEmpty()) return null
        val name = prefs(context).getString(KEY_NAME, null)?.trim().orEmpty()
        return host to name.ifEmpty { host }
    }
}
