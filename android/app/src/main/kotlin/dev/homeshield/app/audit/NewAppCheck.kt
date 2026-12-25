package dev.homeshield.app.audit

import android.content.Context
import android.util.Log
import dev.homeshield.app.device.Read
import dev.homeshield.app.notify.Notifications

/**
 * Looks for apps installed since the last look and tells the owner. Called
 * by the background job every 15 minutes, and at once when an app is
 * installed while homeshield is open.
 */
object NewAppCheck {
    private const val LOG_TAG = "homeshield"
    private val lock = Any()

    /** May block; call it off the main thread. Returns the packages that were new. */
    fun run(context: Context): Set<String> = synchronized(lock) {
        val phone = AndroidInstalledApps(context)
        val store = SnapshotStore(context)
        val current = when (val read = phone.packageNames()) {
            is Read.Ok -> read.value
            is Read.Refused -> {
                Log.i(LOG_TAG, "new-app check: the app list could not be read")
                return emptySet()
            }
        }
        val outcome = NewApps.compare(store.load(), current)
        if (outcome !is NewApps.Outcome.Compared) {
            Log.i(LOG_TAG, "new-app check: the app list looks incomplete, so it was not compared")
            return emptySet()
        }
        store.save(outcome.store)
        var notified = false
        if (outcome.added.isNotEmpty()) {
            // The full audit is needed only now, to say where each new app came from.
            val snapshot = (buildAudit(phone) as? Read.Ok)?.value
            val notice = if (snapshot != null) NewApps.notice(outcome.added, snapshot) else null
            notified = notice != null && Notifications.newApps(context, notice)
        }
        // Counts only, so the line is safe for the system log.
        Log.i(LOG_TAG, "new-app check: apps=${current.size} new=${outcome.added.size} notified=$notified")
        outcome.added
    }
}
