package eu.kanade.tachiyomi.data.download

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DownloadSlotsTest {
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
