package dev.homeshield.app.work

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import dev.homeshield.app.audit.NewAppCheck
import dev.homeshield.app.checkin.CheckIn
import java.util.concurrent.TimeUnit

/**
 * Every 15 minutes, the shortest period Android allows, looks at the phone:
 * newly installed apps get a notification, and on an enrolled phone the
 * posture checks run, the phone's own warnings are raised or cleared, and a
 * check-in is asked for if the report has changed. Needs no network itself.
 * Android may run it later than asked when the phone is idle.
 */
class AuditWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        NewAppCheck.run(applicationContext)
        // On an enrolled phone: the phone's own warnings, and a check-in if the report changed.
        CheckIn.afterLook(applicationContext)
        return Result.success()
    }

    companion object {
        private const val UNIQUE_NAME = "audit"

        /** The same look, once, now. Used when the app comes to the front. */
        fun runOnce(context: Context) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork("$UNIQUE_NAME-once", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<AuditWorker>().build())
        }

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<AuditWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
