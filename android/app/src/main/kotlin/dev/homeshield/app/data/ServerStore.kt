package dev.homeshield.app.data

import android.content.Context
import androidx.core.content.edit
import dev.homeshield.app.enroll.PIN_BYTES
import dev.homeshield.app.enroll.decodeBase64Url
import dev.homeshield.app.enroll.encodeBase64Url
import dev.homeshield.app.net.Hs1

/** What the phone remembers about its server. None of it is secret: the key itself is in the Keystore. */
data class Enrolled(
    val serverUrl: String,
    val pin: ByteArray,
    val deviceId: String,
    val name: String,
    val enrolledAtMillis: Long,
    val strongBox: Boolean,
)

/** How the last check-ins went, for the Server screen and the "check-ins are failing" notice. */
data class CheckInHistory(
    val lastSuccessMillis: Long?,
    val lastAttemptMillis: Long?,
    /** A sentence for the screen about the last attempt. */
    val lastMessage: String?,
    val lastAttemptOk: Boolean,
    val intervalSeconds: Long,
    /** The digest of the last report the server accepted; see `Report.changeDigest`. */
    val lastSentDigest: String?,
)

/**
 * Stored in the app's private storage, which is excluded from backups. A
 * commit, not an apply, wherever a background job writes: its process may
 * end right after.
 */
class ServerStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("server", Context.MODE_PRIVATE)

    fun enrolled(): Enrolled? {
        val url = prefs.getString(URL, null) ?: return null
        val pin = prefs.getString(PIN, null)?.let(::decodeBase64Url) ?: return null
        val deviceId = prefs.getString(DEVICE_ID, null)?.takeIf(Hs1::validDeviceId) ?: return null
        if (pin.size != PIN_BYTES) return null
        return Enrolled(
            url, pin, deviceId,
            name = prefs.getString(NAME, "").orEmpty(),
            enrolledAtMillis = prefs.getLong(ENROLLED_AT, 0),
            strongBox = prefs.getBoolean(STRONGBOX, false),
        )
    }

    /** False too when what is stored is damaged: the app then offers to enroll again, and never uses half an enrollment. */
    fun isEnrolled(): Boolean = enrolled() != null

    fun saveEnrollment(enrolled: Enrolled, intervalSeconds: Long) {
        prefs.edit(commit = true) {
            clear()
            putString(URL, enrolled.serverUrl)
            putString(PIN, encodeBase64Url(enrolled.pin))
            putString(DEVICE_ID, enrolled.deviceId)
            putString(NAME, enrolled.name)
            putLong(ENROLLED_AT, enrolled.enrolledAtMillis)
            putBoolean(STRONGBOX, enrolled.strongBox)
            putLong(INTERVAL, intervalSeconds)
        }
    }

    fun history(): CheckInHistory = CheckInHistory(
        lastSuccessMillis = prefs.getLong(LAST_SUCCESS, 0).takeIf { it > 0 },
        lastAttemptMillis = prefs.getLong(LAST_ATTEMPT, 0).takeIf { it > 0 },
        lastMessage = prefs.getString(LAST_MESSAGE, null),
        lastAttemptOk = prefs.getBoolean(LAST_OK, false),
        intervalSeconds = prefs.getLong(INTERVAL, DEFAULT_INTERVAL_SECONDS),
        lastSentDigest = prefs.getString(LAST_DIGEST, null),
    )

    fun recordSuccess(nowMillis: Long, message: String, intervalSeconds: Long, digest: String) {
        prefs.edit(commit = true) {
            putLong(LAST_SUCCESS, nowMillis)
            putLong(LAST_ATTEMPT, nowMillis)
            putString(LAST_MESSAGE, message)
            putBoolean(LAST_OK, true)
            putLong(INTERVAL, intervalSeconds)
            putString(LAST_DIGEST, digest)
        }
    }

    fun recordFailure(nowMillis: Long, message: String) {
        prefs.edit(commit = true) {
            putLong(LAST_ATTEMPT, nowMillis)
            putString(LAST_MESSAGE, message)
            putBoolean(LAST_OK, false)
        }
    }

    /** The IDs of the protection notices currently showing, so each is raised once. */
    fun shownNotices(): Set<String> = prefs.getStringSet(NOTICES, emptySet())!!.toSet()

    fun saveShownNotices(ids: Set<String>) {
        prefs.edit(commit = true) { putStringSet(NOTICES, ids) }
    }

    fun clear() {
        prefs.edit(commit = true) { clear() }
    }

    companion object {
        const val DEFAULT_INTERVAL_SECONDS = 3600L
        private const val URL = "server_url"
        private const val PIN = "pin"
        private const val DEVICE_ID = "device_id"
        private const val NAME = "name"
        private const val ENROLLED_AT = "enrolled_at"
        private const val STRONGBOX = "strongbox"
        private const val INTERVAL = "interval_seconds"
        private const val LAST_SUCCESS = "last_success"
        private const val LAST_ATTEMPT = "last_attempt"
        private const val LAST_MESSAGE = "last_message"
        private const val LAST_OK = "last_ok"
        private const val LAST_DIGEST = "last_digest"
        private const val NOTICES = "notices"
    }
}
