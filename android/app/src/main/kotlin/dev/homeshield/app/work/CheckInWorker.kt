package dev.homeshield.app.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import dev.homeshield.app.checkin.CheckIn
import dev.homeshield.app.checkin.worthRetrying
import java.util.concurrent.TimeUnit

/**
 * Sends the report to the server: on a schedule the server sets (an hour by
 * default), and once, soon, whenever the report has changed. Runs only with
 * a network connection. Android may run it later than asked on an idle phone.
 */
class CheckInWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val outcome = CheckIn.run(applicationContext) ?: return Result.success()
        // Retried with a growing delay while the server cannot be reached; give up after a few
        // tries and leave it to the next scheduled run.
        return if (worthRetrying(outcome) && runAttemptCount < MAX_TRIES) Result.retry() else Result.success()
    }

    companion object {
        private const val PERIODIC = "checkin"
        private const val NOW = "checkin-now"
        private const val MAX_TRIES = 4

        private val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** [replace] is set when the interval changed; otherwise an existing schedule is left alone. */
        fun schedule(context: Context, intervalSeconds: Long, replace: Boolean) {
            val request = PeriodicWorkRequestBuilder<CheckInWorker>(intervalSeconds, TimeUnit.SECONDS)
                .setConstraints(connected)
                .build()
            val policy = if (replace) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, policy, request)
        }

        /** One check-in as soon as Android allows. A request already waiting is kept, not doubled. */
        fun requestNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<CheckInWorker>()
                .setConstraints(connected)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).run {
                cancelUniqueWork(PERIODIC)
                cancelUniqueWork(NOW)
            }
        }
    }
}
