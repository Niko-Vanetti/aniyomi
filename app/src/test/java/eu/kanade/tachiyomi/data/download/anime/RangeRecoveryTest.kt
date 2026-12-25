package eu.kanade.tachiyomi.data.download.anime

import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

class RangeRecoveryTest {
    private fun resume(dir: File, server: ByteArray, ignoreFirst: Boolean): File? {
        var attempts = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val bounds = request.header("Range")!!.substringAfter('=').split('-')
            val start = bounds.first().toInt()
            val end = minOf(start + 79999, bounds.last().toIntOrNull() ?: server.lastIndex, server.lastIndex)
            val ignored = ignoreFirst && attempts++ == 0
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (ignored) 200 else 206).message("test")
                .header("Content-Range", "bytes $start-$end/${server.size}")
                .body(server.copyOfRange(start, end + 1).toResponseBody()).build()
        }.build()
        val video = ResumableVideo({}, 0)
        video.attach(dir, 8)
        return runBlocking {
            video.fetch(dir, client, "https://new.example/video.mp4", Headers.Builder().build()) { _, _ -> }
        }
    }

    private fun save(dir: File, data: ByteArray): File {
        val video = ResumableVideo()
        video.attach(dir, 8)
        video.checkpoint(data.size.toLong(), null, "old.example/video.mp4")
        return dir.resolve("episode-8.mp4").apply { writeBytes(data.copyOf(120000)) }
    }

    @Test
    fun continuesAfterIgnoredRangeRedirectAndCappedResponse(@TempDir dir: File) {
        val data = ByteArray(190000) { it.toByte() }
        save(dir, data)
        assertArrayEquals(data, resume(dir, data, true)!!.readBytes())
    }

    @Test
    fun changedPrefixOrOverlapNeverDestroysPartial(@TempDir dir: File) {
        val data = ByteArray(190000)
        val partial = save(dir, data)
        for (position in listOf(100, 110000)) {
            val changed = data.copyOf().apply { this[position] = 7 }
            assertThrows(IOException::class.java) { resume(dir, changed, false) }
            assertArrayEquals(data.copyOf(120000), partial.readBytes())
        }
    }
}
