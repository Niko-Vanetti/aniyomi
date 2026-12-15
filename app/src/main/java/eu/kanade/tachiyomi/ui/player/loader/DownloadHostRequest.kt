package eu.kanade.tachiyomi.ui.player.loader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

// A legacy extension can block even after cancellation. Bound the number of blocking calls
// and cancel without joining them so one stuck extension cannot hold the queue indefinitely.
private val extensionRequests = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(12))

internal suspend fun <T> downloadHostRequest(timeoutMillis: Long = 30_000, request: suspend () -> T): T? {
    currentCoroutineContext().ensureActive()
    val task = extensionRequests.async { request() }
    return try {
        withTimeoutOrNull(timeoutMillis) { task.await() }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw IOException("Video host cancelled the request", e)
    } finally {
        task.cancel()
    }
}
