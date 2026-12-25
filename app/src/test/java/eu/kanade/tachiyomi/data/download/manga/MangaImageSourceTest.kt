package eu.kanade.tachiyomi.data.download.manga

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import okio.Buffer
import okio.Source
import okio.Timeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.net.SocketTimeoutException
import kotlin.coroutines.EmptyCoroutineContext

class MangaImageSourceTest {

    @Test
    fun `expires a response that keeps producing bytes past its read budget`() {
        var now = 0L
        val response = TestSource {
            now += 4
            1L
        }
        val image = MangaImageSource(response, EmptyCoroutineContext, 8) { now }

        assertEquals(1L, image.read(Buffer(), 1))
        assertEquals(1L, image.read(Buffer(), 1))
        assertThrows(SocketTimeoutException::class.java) { image.read(Buffer(), 1) }
        assertFalse(response.timeout().hasDeadline())
    }

    @Test
    fun `time between reads does not count toward the budget`() {
        var now = 0L
        val response = TestSource {
            now++
            1L
        }
        val image = MangaImageSource(response, EmptyCoroutineContext, 3) { now }

        assertEquals(1L, image.read(Buffer(), 1))
        now += 100
        assertEquals(1L, image.read(Buffer(), 1))
    }

    @Test
    fun `preserves the existing deadline and propagates cancellation`() {
        val job = Job()
        val response = TestSource { 1L }
        val image = MangaImageSource(response, job, 8) { 0L }
        response.timeout().deadlineNanoTime(3)

        assertEquals(1L, image.read(Buffer(), 1))
        assertEquals(3L, response.timeout().deadlineNanoTime())
        job.cancel()
        assertThrows(CancellationException::class.java) { image.read(Buffer(), 1) }
    }

    private class TestSource(private val readByteCount: () -> Long) : Source {
        private val timeout = Timeout()

        override fun read(sink: Buffer, byteCount: Long): Long = readByteCount()
        override fun timeout(): Timeout = timeout
        override fun close() = Unit
    }
}
