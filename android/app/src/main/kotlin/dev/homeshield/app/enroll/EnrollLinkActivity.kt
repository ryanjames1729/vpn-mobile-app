package dev.homeshield.app.enroll

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.homeshield.app.MainActivity
import dev.homeshield.app.notify.Notifications

/**
 * Receives `homeshield://enroll` links, which is how a scanned QR code
 * reaches the app. It shows nothing itself: it hands the link to the
 * enrollment window, which ignores it unless the owner tapped "Enroll" in
 * the last 5 minutes, and opens the Server screen to show what happened.
 *
 * This activity is open to every app and web page on the phone. That is why
 * the link alone does nothing: see [EnrollmentWindow].
 */
class EnrollLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Enrollment.offer(this, intent?.dataString.orEmpty())
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(Notifications.EXTRA_TAB, Notifications.TAB_SERVER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}
