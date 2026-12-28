package dev.homeshield.app.enroll

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.homeshield.app.checkin.CheckIn
import dev.homeshield.app.checkin.NOTICE_CHECKIN_FAILING
import dev.homeshield.app.checkin.NOTICE_LOCKDOWN_OFF
import dev.homeshield.app.checkin.NOTICE_VPN_DOWN
import dev.homeshield.app.checkin.logWord
import dev.homeshield.app.checkin.nextIntervalSeconds
import dev.homeshield.app.data.Enrolled
import dev.homeshield.app.data.ServerStore
import dev.homeshield.app.net.CallOutcome
import dev.homeshield.app.net.Hs1
import dev.homeshield.app.net.KeystoreDeviceKey
import dev.homeshield.app.net.PinnedHttps
import dev.homeshield.app.net.RequestSigner
import dev.homeshield.app.net.ServerApi
import dev.homeshield.app.notify.Notifications
import dev.homeshield.app.work.CheckInWorker

/** Enrolls this phone with a server, once, and undoes it on request. */
object Enrollment {
    private const val LOG_TAG = "homeshield"
    private var window: EnrollmentWindow? = null

    /** What the last link that arrived led to, for the Server screen to show once. */
    @Volatile
    var linkMessage: String? = null

    /**
     * The one window for the whole app. It lives in memory only: if Android
     * ends the app, a waiting link and its one-time code are gone, and the
     * owner taps Enroll again.
     */
    @Synchronized
    fun window(context: Context): EnrollmentWindow {
        val store = ServerStore(context.applicationContext)
        return window ?: EnrollmentWindow(SystemClock::elapsedRealtime, store::isEnrolled).also { window = it }
    }

    /** A link arrived, from the camera, a browser or the paste field. Never logs the link. */
    fun offer(context: Context, text: String): EnrollmentWindow.Offer {
        val offer = window(context).offer(text)
        linkMessage = when (offer) {
            is EnrollmentWindow.Offer.Accepted -> null
            is EnrollmentWindow.Offer.Refused -> offer.why.message
            is EnrollmentWindow.Offer.Bad -> offer.reason
        }
        Log.i(LOG_TAG, "enrollment link: " + when (offer) {
            is EnrollmentWindow.Offer.Accepted -> "accepted"
            is EnrollmentWindow.Offer.Refused -> "ignored"
            is EnrollmentWindow.Offer.Bad -> "not usable"
        })
        return offer
    }

    /**
     * The owner compared the fingerprint and confirmed. Makes the device
     * key, sends it to the server, and keeps the key only if the server
     * accepted it. May block; call it off the main thread.
     */
    fun enroll(context: Context, link: EnrollLink): CallOutcome {
        val app = context.applicationContext
        fun nowSeconds() = System.currentTimeMillis() / 1000
        val outcome = try {
            // The challenge ties the hardware's statement about the key to this one link.
            val key = KeystoreDeviceKey.create(Hs1.sha256(decodeBase64Url(link.token)!!))
            val api = ServerApi(PinnedHttps(link.pin), RequestSigner(key::sign, ::nowSeconds), link.serverUrl, ::nowSeconds)
            val outcome = api.enroll(link.token, key)
            if (outcome is CallOutcome.Accepted) {
                val interval = nextIntervalSeconds(outcome.intervalSeconds)
                ServerStore(app).saveEnrollment(
                    Enrolled(link.serverUrl, link.pin, outcome.deviceId!!, link.name, System.currentTimeMillis(), key.strongBox),
                    interval,
                )
            }
            outcome
        } catch (e: Exception) {
            // The Keystore could not make or use the key. The request is signed before it is sent, so nothing went out.
            CallOutcome.LocalFailure(e.javaClass.simpleName)
        }
        if (outcome is CallOutcome.Accepted) {
            // The phone is enrolled from here on, whatever happens to the scheduling:
            // the key must not be deleted, and the app schedules again at its next start.
            try {
                CheckInWorker.schedule(app, nextIntervalSeconds(outcome.intervalSeconds), replace = true)
                CheckInWorker.requestNow(app)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "enroll: scheduling failed (${e.javaClass.simpleName})")
            }
        } else {
            KeystoreDeviceKey.delete()
        }
        Log.i(LOG_TAG, "enroll: ${logWord(outcome)}")
        return outcome
    }

    /** Deletes the device key and everything remembered about the server. The server is not told. */
    fun reset(context: Context) {
        val app = context.applicationContext
        CheckInWorker.cancel(app)
        // Waits for a check-in that is already running (at most about half a minute), so it cannot
        // write its result, or schedule more work, after the enrollment is gone. May block.
        CheckIn.whileIdle {
            KeystoreDeviceKey.delete()
            ServerStore(app).clear()
            CheckInWorker.cancel(app)
            for (id in listOf(NOTICE_VPN_DOWN, NOTICE_LOCKDOWN_OFF, NOTICE_CHECKIN_FAILING)) Notifications.cancelProtection(app, id)
        }
        Log.i(LOG_TAG, "enroll: reset")
    }
}
