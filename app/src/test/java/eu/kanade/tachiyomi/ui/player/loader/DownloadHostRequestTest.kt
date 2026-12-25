package eu.kanade.tachiyomi.ui.player.loader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DownloadHostRequestTest {
    @Test
    fun blockedServerDoesNotDelayTheNextRequestUntilItReturns() = runBlocking {
        val release = CountDownLatch(1)
        try {
            val result = withTimeout(3_000) {
                downloadHostRequest(200) { release.await(5, TimeUnit.SECONDS) }
            }
            assertNull(result)
            assertEquals("next", downloadHostRequest { "next" })
            assertEquals(1L, release.count)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun serverCancellationAndFailureLeaveOtherRequestsAvailable() = runBlocking {
        for (error in listOf(CancellationException(), IOException())) {
            val failure = runCatching { downloadHostRequest<Unit> { throw error } }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals("next", downloadHostRequest { "next" })
        }
    }

    @Test
    fun userCancellationReachesTheExtension() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val job = launch {
            downloadHostRequest<Unit> {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
        }
        withTimeout(5_000) {
            started.await()
            job.cancelAndJoin()
            stopped.await()
        }
        assertTrue(job.isCancelled)
    }

    @Test
    fun waitingForAFreeSlotDoesNotCountAgainstTheTimeout() = runBlocking {
        val release = CountDownLatch(1)
        val busy = (1..12).map {
            launch(Dispatchers.IO) {
                downloadHostRequest(5_000) { release.await(5, TimeUnit.SECONDS) }
            }
        }
        try {
            // Let the 12 blocking requests take every slot, then queue one more behind them.
            Thread.sleep(200)
            val queued = async(Dispatchers.IO) {
                downloadHostRequest(300) { "ok" }
            }
            Thread.sleep(600)
            release.countDown()
            assertEquals("ok", withTimeout(5_000) { queued.await() })
        } finally {
            release.countDown()
            busy.forEach { it.cancelAndJoin() }
        }
    }
}
