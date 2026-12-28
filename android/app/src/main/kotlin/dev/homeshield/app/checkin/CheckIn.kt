package dev.homeshield.app.checkin

import android.content.Context
import android.os.Build
import android.util.Log
import dev.homeshield.app.BuildConfig
import dev.homeshield.app.audit.AndroidInstalledApps
import dev.homeshield.app.audit.buildAudit
import dev.homeshield.app.data.Enrolled
import dev.homeshield.app.data.ServerStore
import dev.homeshield.app.device.Read
import dev.homeshield.app.net.CallOutcome
import dev.homeshield.app.net.KeystoreDeviceKey
import dev.homeshield.app.net.PinnedHttps
import dev.homeshield.app.net.RequestSigner
import dev.homeshield.app.net.ServerApi
import dev.homeshield.app.notify.Notifications
import dev.homeshield.app.posture.AndroidPhoneState
import dev.homeshield.app.posture.PostureReport
import dev.homeshield.app.posture.PostureRunner
import dev.homeshield.app.work.CheckInWorker

/** Sends the phone's report to the server it is enrolled with. */
object CheckIn {
    private const val LOG_TAG = "homeshield"
    private val lock = Any()

    private fun nowSeconds() = System.currentTimeMillis() / 1000

    private class Current(val report: Report, val posture: PostureReport)

    private fun current(context: Context): Current {
        val phone = AndroidPhoneState(context)
        val posture = PostureRunner.run(phone)
        val audit = (buildAudit(AndroidInstalledApps(context)) as? Read.Ok)?.value
        val patch = (phone.securityPatch() as? Read.Ok)?.value
        return Current(buildReport(posture, audit, BuildConfig.VERSION_NAME, Build.VERSION.SDK_INT, patch, nowSeconds()), posture)
    }

    /**
     * Sends one report. May block for up to half a minute; call it off the
     * main thread. Returns null when the phone is not enrolled.
     */
    fun run(context: Context): CallOutcome? = synchronized(lock) {
        val app = context.applicationContext
        val store = ServerStore(app)
        val enrolled = store.enrolled() ?: return null
        val outcome = try {
            send(app, enrolled, store)
        } catch (e: Exception) {
            // The Keystore refused to sign, or something equally unexpected.
            CallOutcome.LocalFailure(e.javaClass.simpleName).also { store.recordFailure(System.currentTimeMillis(), describeCheckIn(it)) }
        }
        // A word and a number only, so the line is safe for the system log.
        Log.i(LOG_TAG, "check-in: ${logWord(outcome)}" + if (outcome is CallOutcome.Accepted) " interval=${store.history().intervalSeconds}" else "")
        outcome
    }

    private fun send(context: Context, enrolled: Enrolled, store: ServerStore): CallOutcome {
        val now = System.currentTimeMillis()
        val key = KeystoreDeviceKey.load(enrolled.strongBox)
        if (key == null) {
            store.recordFailure(now, "The device key is missing from this phone. Reset the enrollment and enroll again.")
            return CallOutcome.Refused
        }
        val current = current(context)
        val api = ServerApi(PinnedHttps(enrolled.pin), RequestSigner(key::sign, ::nowSeconds), enrolled.serverUrl, ::nowSeconds)
        val outcome = api.checkIn(enrolled.deviceId, current.report.toBytes())
        if (outcome is CallOutcome.Accepted) {
            val before = store.history().intervalSeconds
            val interval = nextIntervalSeconds(outcome.intervalSeconds)
            store.recordSuccess(now, describeCheckIn(outcome), interval, current.report.changeDigest())
            if (interval != before) CheckInWorker.schedule(context, interval, replace = true)
        } else {
            store.recordFailure(now, describeCheckIn(outcome))
        }
        updateNotices(context, enrolled, store, current.posture)
        return outcome
    }

    /**
     * Called after each background look at the phone. Raises or clears the
     * phone's own warnings, and asks for a check-in at once if what the
     * server would be told has changed since the last accepted report.
     */
    fun afterLook(context: Context): Unit = synchronized(lock) {
        val app = context.applicationContext
        val store = ServerStore(app)
        val enrolled = store.enrolled() ?: return@synchronized
        val current = current(app)
        updateNotices(app, enrolled, store, current.posture)
        if (current.report.changeDigest() != store.history().lastSentDigest) {
            Log.i(LOG_TAG, "check-in: asked for, the report changed")
            CheckInWorker.requestNow(app)
        }
    }

    /**
     * Runs [block] while no check-in or look is in progress. A reset uses it, so that a check-in
     * that was already running cannot write its result back after the enrollment is gone.
     */
    fun <T> whileIdle(block: () -> T): T = synchronized(lock, block)

    private fun updateNotices(context: Context, enrolled: Enrolled, store: ServerStore, posture: PostureReport) {
        val wanted = protectionNotices(posture.results, store.history(), enrolled.enrolledAtMillis, System.currentTimeMillis())
        val changes = noticeChanges(store.shownNotices(), wanted)
        changes.cancel.forEach { Notifications.cancelProtection(context, it) }
        // A notice that could not be shown (notifications off) is not recorded, so it is tried again.
        val raised = changes.raise.filter { Notifications.protection(context, it) }.map { it.id }
        store.saveShownNotices((store.shownNotices() - changes.cancel) + raised)
    }
}
