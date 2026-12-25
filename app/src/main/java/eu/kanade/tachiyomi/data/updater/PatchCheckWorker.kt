package eu.kanade.tachiyomi.data.updater

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.util.system.workManager
import java.io.IOException
import java.util.concurrent.TimeUnit

class PatchCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!NotificationManagerCompat.from(applicationContext).areNotificationsEnabled()) {
            return Result.success()
        }
        return try {
            AppUpdateChecker().checkForUpdate(applicationContext)
            Result.success()
        } catch (_: IOException) {
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }

    companion object {
        fun schedule(context: Context) {
            val check = PeriodicWorkRequestBuilder<PatchCheckWorker>(12, TimeUnit.HOURS)
                .setInitialDelay(12, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            context.workManager.enqueueUniquePeriodicWork("patch-check", ExistingPeriodicWorkPolicy.KEEP, check)
        }
    }
}
