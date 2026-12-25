package eu.kanade.tachiyomi.data.download

// Keep transfers in progress when the limit drops. Fill free slots in queue order.
internal fun <T> Sequence<T>.selectDownloads(limit: Int, running: (T) -> Boolean): List<T> {
    val (active, waiting) = partition(running)
    return active + waiting.take((limit.coerceIn(1, 5) - active.size).coerceAtLeast(0))
}

/**
 * Like [selectDownloads], but starts at most [perGroup] transfers per group. Video hosts often
 * throttle or reject several connections from the same client, so parallel slots are spread
 * across different sources instead of hammering one. Transfers already running are kept.
 */
internal fun <T, K> Sequence<T>.selectDownloads(
    limit: Int,
    perGroup: Int,
    group: (T) -> K,
    running: (T) -> Boolean,
): List<T> {
    val max = limit.coerceIn(1, 5)
    val items = toList()
    val selected = items.filter(running).toMutableList()
    val counts = selected.groupingBy(group).eachCount().toMutableMap()
    for (item in items) {
        if (selected.size >= max) break
        if (running(item)) continue
        val key = group(item)
        val count = counts[key] ?: 0
        if (count >= perGroup.coerceAtLeast(1)) continue
        selected += item
        counts[key] = count + 1
    }
    return selected
}
