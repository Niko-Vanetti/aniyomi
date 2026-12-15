package eu.kanade.tachiyomi.data.download.anime

import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.TimeUnit

/** Files are private, excluded from backup and keyed by the queue item, not the expiring URL. */
internal class ResumableVideo(
    private val trace: (String) -> Unit = { android.util.Log.d("TransferCheck", it) },
    private val retryDelay: Long = 2_000L,
) {
    private val mutex = Mutex()
    private var partial: File? = null
    private var length = 0L
    private var tag: String? = null
    private var asset: String? = null

    private var metadata: File? = null

    fun attach(directory: File, episodeId: Long) {
        if (metadata != null) return
        val info = File(directory, "episode-$episodeId.info")
        val file = File(directory, "episode-$episodeId.mp4")
        metadata = info
        partial = file
        if (!file.exists()) return
        try {
            DataInputStream(info.inputStream()).use {
                length = it.readLong()
                tag = it.readUTF().ifEmpty { null }
                asset = it.readUTF()
            }
            if (file.length() > length || length <= 0L) discard()
        } catch (_: IOException) {
            discard()
        }
    }

    internal fun checkpoint(total: Long, etag: String?, identity: String) {
        val info = checkNotNull(metadata)
        val next = File(info.parentFile, info.name + ".new")
        DataOutputStream(next.outputStream()).use {
            it.writeLong(total)
            it.writeUTF(etag.orEmpty())
            it.writeUTF(identity)
        }
        Files.move(next.toPath(), info.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        length = total
        tag = etag
        asset = identity
    }

    internal fun savedBytes() = partial?.length() ?: 0L

    fun discard() {
        metadata?.delete()
        partial?.delete()
        length = 0L
        tag = null
        asset = null
    }

    suspend fun fetch(
        directory: File,
        client: OkHttpClient,
        url: String,
        headers: Headers,
        onProgress: (Long, Long) -> Unit,
    ): File? {
        var failures = 0
        while (true) {
            val before = savedBytes()
            try {
                val result = fetchRange(directory, client, url, headers, failures > 0, onProgress)
                if (result == null || result.length() == length) return result
                // A server can cap a valid range before EOF. Continue from its end.
                check(result.length() > before)
                failures = 0
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                val saved = savedBytes()
                trace("file=${partial?.name} saved=$saved retry=$failures reason=${error.javaClass.simpleName}")
                if (saved == 0L) return null
                if (saved > before) failures = 0
                if (failures >= 2) throw error
                delay(retryDelay shl failures++)
            }
        }
    }

    private suspend fun verifyPrefix(client: OkHttpClient, request: Request, file: File, count: Int) {
        val probe = request.newBuilder().removeHeader("If-Range")
            .header("Range", "bytes=0-${count - 1}").build()
        client.newCall(probe).await().use { response ->
            val range = parseRange(response.code, response.header("Content-Range"), 0L)
            if (range == null || range.total != length || range.end + 1 < count) reject("prefix-range")
            val prefix = ByteArray(count)
            RandomAccessFile(file, "r").use { it.readFully(prefix) }
            if (!prefix.contentEquals(response.body.source().readByteArray(count.toLong()))) reject("prefix")
        }
    }

    private fun reject(reason: String): Nothing {
        trace("file=${partial?.name} rejected=$reason saved=${savedBytes()}")
        throw IOException("Cannot verify partial video ($reason)")
    }

    private suspend fun fetchRange(
        directory: File,
        client: OkHttpClient,
        url: String,
        headers: Headers,
        retry: Boolean,
        onProgress: (Long, Long) -> Unit,
    ): File? = coroutineScope {
        mutex.withLock {
            val saved = checkNotNull(partial)
            val previous = savedBytes()
            // Signed URLs can rotate. Check the overlap before joining a refreshed response.
            val offset = (previous - OVERLAP).coerceAtLeast(0)
            if (previous > 0L && previous == length) {
                onProgress(previous, length)
                return@withLock saved
            }
            val request = Request.Builder().url(url).headers(headers)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=$offset-")
                .apply { if (!retry) tag?.let { header("If-Range", it) } }
                .build()
            val call = client.newCall(request)
            val cancellation = launch {
                try {
                    awaitCancellation()
                } finally {
                    call.cancel()
                }
            }
            try {
                call.await().use { response ->
                    trace("file=${saved.name} status=${response.code} saved=$previous offset=$offset")
                    fun invalid(reason: String): File? {
                        if (previous > 0L) reject(reason)
                        return null
                    }
                    val range = parseRange(response.code, response.header("Content-Range"), offset)
                        ?: return@withLock invalid("range-${response.code}")
                    val total = range.total
                    val remoteTag = response.header("ETag")?.takeIf { it.startsWith('"') }
                    val identity = response.request.url.let { it.host + "/" + it.pathSegments.last() }
                    if (previous > 0L) {
                        if (total != length) reject("size")
                        if (tag != null && remoteTag != null && tag != remoteTag) reject("etag")
                        if (range.end < previous) reject("no-progress")
                        if (asset != identity || tag != remoteTag) {
                            // A CDN redirect is not by itself evidence of a different video.
                            // Check both ends of the saved data before accepting the new location.
                            if (offset > 0) verifyPrefix(client, request, saved, OVERLAP.toInt())
                            trace("file=${saved.name} metadata-changed prefix-checked")
                        }
                    }
                    if (total > (directory.usableSpace + previous - 256L * 1024 * 1024) / 2) {
                        return@withLock invalid("space")
                    }
                    val source = response.body.source()
                    source.timeout().timeout(30, TimeUnit.SECONDS)
                    val context = currentCoroutineContext()
                    runInterruptible(Dispatchers.IO) {
                        if (offset == 0L && (!source.request(12) || !source.rangeEquals(4, MP4_SIGNATURE))) {
                            return@runInterruptible invalid("signature")
                        }
                        val file = saved
                        if (previous == 0L) checkpoint(total, remoteTag, identity)
                        RandomAccessFile(file, "rw").use { output ->
                            if (output.length() != previous) reject("local-size")
                            if (previous > 0L) {
                                val overlap = ByteArray((previous - offset).toInt())
                                output.seek(offset)
                                output.readFully(overlap)
                                if (!overlap.contentEquals(source.readByteArray(overlap.size.toLong()))) {
                                    reject("overlap")
                                }
                            }
                            trace("file=${file.name} verified=$previous total=$total")
                            var written = previous
                            onProgress(written, total)
                            val buffer = ByteArray(64 * 1024)
                            while (written <= range.end) {
                                context.ensureActive()
                                val count = source.read(buffer, 0, minOf(range.end + 1 - written, buffer.size.toLong()).toInt())
                                if (count <= 0) throw IOException("Incomplete video response")
                                output.write(buffer, 0, count)
                                written += count
                                onProgress(written, total)
                            }
                        }
                        file
                    }
                }
            } finally {
                cancellation.cancel()
                call.cancel()
            }
        }
    }

    companion object {
        private const val OVERLAP = 64L * 1024
        private val MP4_SIGNATURE = okio.ByteString.of(102, 116, 121, 112)
        private val RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""")

        internal data class ResponseRange(val end: Long, val total: Long)

        internal fun parseRange(code: Int, header: String?, offset: Long): ResponseRange? {
            if (code != 206 || header == null) return null
            val (start, end, size) = RANGE.matchEntire(header)?.destructured ?: return null
            val total = size.toLongOrNull() ?: return null
            val last = end.toLongOrNull() ?: return null
            if (start.toLongOrNull() != offset || last !in offset until total) return null
            return ResponseRange(last, total)
        }
    }
}
