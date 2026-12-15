package eu.kanade.tachiyomi.data.download.anime

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnimeDownloadIntegrityTest {
    @Test
    fun rejectsVideosThatEndedPrematurely() {
        assertFalse(hasCompleteAnimeDuration(1415.72f, 30.97f))
        assertFalse(hasCompleteAnimeDuration(1508.18f, 930.91f))
    }

    @Test
    fun requiresMeasurableDurations() {
        assertFalse(hasCompleteAnimeDuration(0f, 1508.18f))
        assertFalse(hasCompleteAnimeDuration(Float.NaN, 1508.18f))
        assertFalse(hasCompleteAnimeDuration(1508.18f, null))
        assertFalse(hasCompleteAnimeDuration(1508.18f, Float.POSITIVE_INFINITY))
    }

    @Test
    fun allowsSmallContainerRoundingDifferences() {
        assertTrue(hasCompleteAnimeDuration(1415.72f, 1415.62f))
        assertTrue(hasCompleteAnimeDuration(1508.18f, 1508.18f))
        assertFalse(hasCompleteAnimeDuration(1508.18f, 1507.17f))
        assertFalse(hasCompleteAnimeDuration(10f, 9.5f))
    }
}
