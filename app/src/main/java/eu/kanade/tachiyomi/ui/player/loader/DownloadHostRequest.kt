package eu.kanade.tachiyomi.ui.player.loader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

private const val MAX_PARALLEL_REQUESTS = 12

// Longest wait for a free request slot. Only reached when every slot is held by a stuck extension.
private const val MAX_SLOT_WAIT_MS = 120_000L

// A legacy extension can block even after cancellation. Bound the number of blocking calls
// and cancel without joining them so one stuck extension cannot hold the queue indefinitely.
private val extensionRequests =
    CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(MAX_PARALLEL_REQUESTS))

/**
 * Runs an extension request with a timeout. The timeout starts when the request actually starts:
 * time spent waiting for a free slot behind other downloads doesn't count against the host,
 * otherwise several queued downloads made every host look dead and the episode failed.
 */
internal suspend fun <T> downloadHostRequest(timeoutMillis: Long = 30_000, request: suspend () -> T): T? {
    currentCoroutineContext().ensureActive()
    val started = CompletableDeferred<Unit>()
    val task = extensionRequests.async {
        started.complete(Unit)
        request()
    }
    return try {
        withTimeoutOrNull(MAX_SLOT_WAIT_MS) { started.await() } ?: return null
        withTimeoutOrNull(timeoutMillis) { task.await() }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw IOException("Video host cancelled the request", e)
    } finally {
        task.cancel()
    }
}
