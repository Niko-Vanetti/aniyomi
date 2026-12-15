package eu.kanade.tachiyomi.data.download.anime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ResumableVideoTest {
    @Test
    fun restartRecoversOnlyTheMatchingEpisode(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        val first = ResumableVideo()
        first.attach(dir, 17)
        first.checkpoint(200, null, "example.com/episode.mp4")
        dir.resolve("episode-17.mp4").writeBytes(ByteArray(89))
        val restored = ResumableVideo()
        restored.attach(dir, 17)
        assertEquals(89L, restored.savedBytes())
        val other = ResumableVideo()
        other.attach(dir, 18)
        assertEquals(0L, other.savedBytes())
        restored.discard()
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test
    fun rejectsTruncatedCheckpoint(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        dir.resolve("episode-17.info").writeBytes(ByteArray(3))
        dir.resolve("episode-17.mp4").writeBytes(ByteArray(89))
        val restored = ResumableVideo()
        restored.attach(dir, 17)
        assertEquals(0L, restored.savedBytes())
    }

    @Test
    fun acceptsOnlyRequestedRangeToEndOfFile() {
        assertEquals(ResumableVideo.Companion.ResponseRange(99, 100), ResumableVideo.parseRange(206, "bytes 20-99/100", 20))
        assertEquals(ResumableVideo.Companion.ResponseRange(99, 100), ResumableVideo.parseRange(206, "bytes 0-99/100", 0))
    }

    @Test
    fun rejectsIgnoredInvalidAndMisalignedRanges() {
        assertNull(ResumableVideo.parseRange(200, "bytes 0-99/100", 0))
        assertNull(ResumableVideo.parseRange(206, "bytes 0-99/100", 10))
        assertEquals(98L, ResumableVideo.parseRange(206, "bytes 10-98/100", 10)?.end)
        assertNull(ResumableVideo.parseRange(206, "bytes 10-99/*", 10))
        assertNull(ResumableVideo.parseRange(416, null, 100))
    }
}
