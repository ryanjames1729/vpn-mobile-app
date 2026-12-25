package dev.homeshield.app.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.homeshield.app.MainActivity
import dev.homeshield.app.R
import dev.homeshield.app.audit.NewApps
import dev.homeshield.app.checkin.NOTICE_CHECKIN_FAILING
import dev.homeshield.app.checkin.ProtectionNotice

/** The app's own notifications. They are raised on the phone; no server is involved. */
object Notifications {
    const val CHANNEL_NEW_APPS = "new_apps"

    /** Tells [MainActivity] which tab to show when a notification is tapped. */
    const val EXTRA_TAB = "dev.homeshield.app.tab"
    const val TAB_APPS = "apps"
    const val TAB_POSTURE = "posture"
    const val TAB_SERVER = "server"

    const val CHANNEL_PROTECTION = "protection"

    /** Safe to call on every start: creating a channel that exists does nothing. */
    fun createChannels(context: Context) {
        val channel = NotificationChannel(CHANNEL_NEW_APPS, "New apps", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Tells you when an app is installed on this phone."
        }
        val protection = NotificationChannel(CHANNEL_PROTECTION, "Protection warnings", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Tells you when the VPN is down, its kill switch is off, or reports are not reaching your server."
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(channel, protection))
    }

    /**
     * Raises one of the phone's own warnings. It stays until its cause is
     * gone; raising it again replaces it. Returns false when notifications
     * are not allowed.
     */
    fun protection(context: Context, notice: ProtectionNotice): Boolean {
        if (!allowed(context)) return false
        val tab = if (notice.id == NOTICE_CHECKIN_FAILING) TAB_SERVER else TAB_POSTURE
        val open = PendingIntent.getActivity(
            context,
            notice.id.hashCode(),
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_TAB, tab)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_PROTECTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notice.text))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            // Nothing in these is private: they name no app, address or person.
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        return try {
            NotificationManagerCompat.from(context).notify(notice.id, PROTECTION_ID, notification)
            true
        } catch (e: SecurityException) {
            false
        }
    }

    fun cancelProtection(context: Context, noticeId: String) {
        NotificationManagerCompat.from(context).cancel(noticeId, PROTECTION_ID)
    }

    private const val PROTECTION_ID = 1

    fun allowed(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()

    /**
     * Returns false when notifications are not allowed. The apps still show
     * under "Installed in the last 7 days" on the Apps screen.
     */
    fun newApps(context: Context, notice: NewApps.Notice): Boolean {
        if (!allowed(context)) return false
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_TAB, TAB_APPS)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = notice.lines.joinToString("\n")
        val notification = NotificationCompat.Builder(context, CHANNEL_NEW_APPS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(notice.title)
            .setContentText(notice.lines.first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            // App names are hidden on a locked screen when the phone is set to hide sensitive content.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL_NEW_APPS)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle("homeshield: a new app was installed")
                    .build(),
            )
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        return try {
            // A new id each time, so a second notice does not replace an unread first one.
            val id = (System.currentTimeMillis() / 1000 % Int.MAX_VALUE).toInt()
            NotificationManagerCompat.from(context).notify(id, notification)
            true
        } catch (e: SecurityException) {
            // The permission was taken away between the check and the call.
            false
        }
    }
}
