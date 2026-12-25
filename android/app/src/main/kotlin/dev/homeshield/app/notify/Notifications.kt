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

/** The app's own notifications. They are raised on the phone; no server is involved. */
object Notifications {
    const val CHANNEL_NEW_APPS = "new_apps"

    /** Tells [MainActivity] which tab to show when a notification is tapped. */
    const val EXTRA_TAB = "dev.homeshield.app.tab"
    const val TAB_APPS = "apps"

    /** Safe to call on every start: creating a channel that exists does nothing. */
    fun createChannels(context: Context) {
        val channel = NotificationChannel(CHANNEL_NEW_APPS, "New apps", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Tells you when an app is installed on this phone."
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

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
