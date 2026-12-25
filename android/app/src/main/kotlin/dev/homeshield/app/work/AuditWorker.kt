package dev.homeshield.app.work

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import dev.homeshield.app.audit.NewAppCheck
import java.util.concurrent.TimeUnit

/**
 * Every 15 minutes, the shortest period Android allows, looks for newly
 * installed apps and raises a notification for them. Needs no network.
 * Android may run it later than asked when the phone is idle.
 */
class AuditWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        NewAppCheck.run(applicationContext)
        return Result.success()
    }

    companion object {
        private const val UNIQUE_NAME = "audit"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<AuditWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
