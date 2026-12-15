package eu.kanade.tachiyomi.data.download.manga

import kotlinx.coroutines.ensureActive
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/**
 * Bounds a single image response. The read budget excludes waiting on the local download
 * limiter and writing bytes to disk.
 */
internal class MangaImageSource(
    delegate: Source,
    private val downloadContext: CoroutineContext,
    private var remainingReadNanos: Long = TimeUnit.MINUTES.toNanos(5),
    private val nanoTime: () -> Long = System::nanoTime,
) : ForwardingSource(delegate) {

    override fun read(sink: Buffer, byteCount: Long): Long {
        downloadContext.ensureActive()
        if (remainingReadNanos <= 0) throw SocketTimeoutException("Timed out while reading a chapter image")

        val started = nanoTime()
        val timeout = timeout()
        val previousDeadline = if (timeout.hasDeadline()) timeout.deadlineNanoTime() else null
        val readBudget = minOf(remainingReadNanos, TimeUnit.SECONDS.toNanos(30))
        val deadline = if (previousDeadline == null) {
            started + readBudget
        } else {
            started + minOf(readBudget, previousDeadline - started)
        }
        timeout.deadlineNanoTime(deadline)

        return try {
            super.read(sink, byteCount)
        } finally {
            remainingReadNanos -= nanoTime() - started
            if (previousDeadline == null) {
                timeout.clearDeadline()
            } else {
                timeout.deadlineNanoTime(previousDeadline)
            }
        }
    }
}
