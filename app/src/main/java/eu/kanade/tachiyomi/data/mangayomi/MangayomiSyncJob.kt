package eu.kanade.tachiyomi.data.mangayomi

import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.util.system.workManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.TimeUnit

/** Syncs with Mangayomi once there is wifi, with the app closed. */
class MangayomiSyncJob(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {

    override suspend fun doWork(): Result {
        Injekt.get<MangayomiLink>().sync()
        // With the PC off there is nothing to insist on: the next run or opening the app will do.
        return Result.success()
    }

    companion object {
        private const val SOON = "MangayomiSync:soon"
        private const val PERIODIC = "MangayomiSync"

        private val onWifi = Constraints.Builder()
            .setRequiredNetworkRequest(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                NetworkType.UNMETERED,
            )
            .build()

        fun runSoon(context: Context) {
            val request = OneTimeWorkRequestBuilder<MangayomiSyncJob>()
                .setConstraints(onWifi)
                .setInitialDelay(5, TimeUnit.SECONDS)
                .build()
            context.workManager.enqueueUniqueWork(SOON, ExistingWorkPolicy.REPLACE, request)
        }

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<MangayomiSyncJob>(1, TimeUnit.HOURS)
                .setConstraints(onWifi)
                .build()
            context.workManager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun cancel(context: Context) {
            context.workManager.cancelUniqueWork(SOON)
            context.workManager.cancelUniqueWork(PERIODIC)
        }
    }
}
