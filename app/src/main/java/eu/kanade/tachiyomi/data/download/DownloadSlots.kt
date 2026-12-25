package eu.kanade.tachiyomi.data.download

// Keep transfers in progress when the limit drops. Fill free slots in queue order.
internal fun <T> Sequence<T>.selectDownloads(limit: Int, running: (T) -> Boolean): List<T> {
    val (active, waiting) = partition(running)
    return active + waiting.take((limit.coerceIn(1, 5) - active.size).coerceAtLeast(0))
}
