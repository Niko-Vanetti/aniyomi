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

    @Test
    fun startsOneTransferPerSourceAndFillsWithOtherSources() {
        // Items are (source, episode). Five slots, but one transfer per source.
        val items = sequenceOf("a" to 1, "a" to 2, "a" to 3, "b" to 1, "c" to 1, "b" to 2)
        val selected = items.selectDownloads(5, perGroup = 1, group = { it.first }) { false }
        assertEquals(listOf("a" to 1, "b" to 1, "c" to 1), selected)
    }

    @Test
    fun perSourceLimitKeepsRunningTransfers() {
        val items = sequenceOf("a" to 1, "a" to 2, "a" to 3)
        val running = setOf("a" to 1, "a" to 2)
        val selected = items.selectDownloads(5, perGroup = 1, group = { it.first }) { it in running }
        assertEquals(listOf("a" to 1, "a" to 2), selected)
    }

    @Test
    fun perSourceLimitRespectsTotalLimit() {
        val items = sequenceOf("a" to 1, "b" to 1, "c" to 1, "d" to 1)
        val selected = items.selectDownloads(2, perGroup = 1, group = { it.first }) { false }
        assertEquals(listOf("a" to 1, "b" to 1), selected)
    }
}
