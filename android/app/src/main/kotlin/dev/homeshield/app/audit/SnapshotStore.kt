package dev.homeshield.app.audit

import android.content.Context
import androidx.core.content.edit

/**
 * Remembers which apps were installed at the last look, so the next look can
 * tell what is new. Package names only, in the app's private storage, which
 * is excluded from backups. Nothing here is sent anywhere.
 */
class SnapshotStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Null until the first look has been stored. */
    fun load(): Set<String>? =
        if (prefs.contains(KEY)) prefs.getStringSet(KEY, emptySet())!!.toSet() else null

    fun save(packages: Set<String>) {
        // commit, not apply: the worker's process may end right after this call.
        prefs.edit(commit = true) { putStringSet(KEY, packages) }
    }

    private companion object {
        const val PREFS = "audit"
        const val KEY = "packages"
    }
}
