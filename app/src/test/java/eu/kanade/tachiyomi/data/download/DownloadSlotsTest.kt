package eu.kanade.tachiyomi.data.download

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DownloadSlotsTest {
    @Test
    fun fiveEpisodesFromOneSourceCanStartTogether() {
        val episodes = (1..6).map { "LatAnime" to it }
        assertEquals(episodes.take(5), episodes.asSequence().selectDownloads(5) { false })
    }

    private val queue = (1..6).asSequence()

    @Test
    fun respectsQueueOrderAndLimit() {
        for (limit in 1..5) {
            assertEquals((1..limit).toList(), queue.selectDownloads(limit) { false })
        }
    }

    @Test
    fun loweringLimitKeepsActiveTransfersWithoutStartingMore() {
        assertEquals(listOf(2, 4), queue.selectDownloads(1) { it == 2 || it == 4 })
    }

    @Test
    fun increasingLimitFillsFreeSlots() {
        assertEquals(listOf(2, 1, 3), queue.selectDownloads(3) { it == 2 })
    }
}
