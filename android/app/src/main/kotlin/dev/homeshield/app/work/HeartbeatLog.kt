package dev.homeshield.app.work

import android.content.Context
import androidx.core.content.edit

/**
 * Records when the hourly background job ran, so Diagnostics can show how
 * often Android really lets it run. Timestamps only; nothing else is stored.
 */
object HeartbeatLog {
    private const val PREFS = "heartbeat"
    private const val KEY = "runs"
    const val MAX_ENTRIES = 200

    fun record(context: Context, nowEpochSeconds: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = append(prefs.getString(KEY, "") ?: "", nowEpochSeconds, MAX_ENTRIES)
        prefs.edit { putString(KEY, updated) }
    }

    fun read(context: Context): List<Long> =
        parse(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: "")

    /** Pure: adds [now] to the stored list and keeps the newest [max] entries. */
    fun append(stored: String, now: Long, max: Int): String =
        (parse(stored) + now).takeLast(max).joinToString(",")

    /** Pure: tolerant of empty or damaged input. */
    fun parse(stored: String): List<Long> =
        stored.split(',').mapNotNull { it.trim().toLongOrNull() }
}
