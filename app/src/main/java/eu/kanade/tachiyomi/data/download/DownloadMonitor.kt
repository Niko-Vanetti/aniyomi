package eu.kanade.tachiyomi.data.download

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Null permits transfers. A non-null reason suspends them until the next eligible network. */
internal suspend fun monitorDownload(
    network: Flow<String?>,
    hasItems: () -> Boolean,
    running: () -> Boolean,
    start: (resume: Boolean) -> Boolean,
    waitForNetwork: (String) -> Unit,
) = coroutineScope {
    val waiting = AtomicBoolean(true)
    val monitor = launch {
        var started = false
        network.distinctUntilChanged().takeWhile { reason ->
            if (!hasItems()) return@takeWhile false
            if (reason != null) {
                waiting.set(true)
                waitForNetwork(reason)
            } else {
                if (!start(started)) return@takeWhile false
                started = true
                waiting.set(false)
            }
            true
        }.collect {}
    }
    try {
        while (monitor.isActive && hasItems() && (waiting.get() || running())) delay(250)
    } finally {
        monitor.cancel()
    }
}
