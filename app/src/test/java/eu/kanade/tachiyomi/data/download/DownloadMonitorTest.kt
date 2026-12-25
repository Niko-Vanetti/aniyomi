package eu.kanade.tachiyomi.data.download

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DownloadMonitorTest {
    @Test
    fun reconnectResumesOnlyOncePerInterruption() = runBlocking {
        val events = mutableListOf<String>()
        monitorDownload(
            flowOf(null, null, "offline", "offline", "wifi", null, null, "offline", null),
            { true },
            { true },
            { events.add(if (it) "resume" else "start") },
            { events.add(it) },
        )
        assertEquals(listOf("start", "offline", "wifi", "resume", "offline", "resume"), events)
    }

    @Test
    fun offlineQueueWaitsForPermittedNetwork() = runBlocking {
        val starts = mutableListOf<Boolean>()
        monitorDownload(flowOf("offline", "wifi", null), { true }, { true }, { starts.add(it) }, {})
        assertEquals(listOf(false), starts)
    }

    @Test
    fun manualPauseCancelsWaitingObserver() = runBlocking {
        var released = false
        val network = flow<String?> {
            try {
                emit("offline")
                awaitCancellation()
            } finally {
                released = true
            }
        }
        val worker = launch {
            monitorDownload(network, { true }, { false }, { error("unexpected restart") }, {})
        }
        yield()
        yield()
        worker.cancelAndJoin()
        assertTrue(released)
    }

    @Test
    fun completionReleasesNetworkObserver() = runBlocking {
        var released = false
        val network = flow<String?> {
            try {
                emit(null)
                awaitCancellation()
            } finally {
                released = true
            }
        }
        withTimeout(2_000) { monitorDownload(network, { true }, { false }, { true }, {}) }
        assertTrue(released)
    }
}
