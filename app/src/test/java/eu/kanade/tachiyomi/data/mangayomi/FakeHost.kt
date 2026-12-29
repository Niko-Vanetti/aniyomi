package eu.kanade.tachiyomi.data.mangayomi

/** What Mangayomi answers a sync request with: a small copy of its `SyncEngine`, page size included. */
class FakeHost(private val clock: () -> Long, private val pageSize: Int = 4) {
    private class Row(val value: Any, val updatedAt: Long, val receivedAt: Long, val deleted: Boolean = false)

    private val rows = mapOf(
        "categories" to LinkedHashMap<Long, Row>(),
        "manga" to LinkedHashMap(),
        "chapters" to LinkedHashMap(),
        "histories" to LinkedHashMap(),
    )
    private var lastStamp = 0L
    private fun stamp(): Long {
        lastStamp = maxOf(clock(), lastStamp + 1)
        return lastStamp
    }

    private fun store(entity: String, id: Long, updatedAt: Long, value: Any): Boolean {
        val stored = rows.getValue(entity)[id]
        if (stored != null && updatedAt <= stored.updatedAt) return false
        rows.getValue(entity)[id] = Row(value, updatedAt, stamp())
        return true
    }

    private fun live(entity: String, id: Long) = rows.getValue(entity)[id]?.deleted == false

    fun delete(entity: String, id: Long) {
        val old = rows.getValue(entity)[id] ?: return
        rows.getValue(entity)[id] = Row(old.value, clock(), stamp(), deleted = true)
    }

    fun handle(request: SyncRequest): SyncResponse {
        val applied = HashSet<Long>()
        request.categories.forEach { if (store("categories", it.clientId, it.updatedAt, it)) applied += it.clientId }
        request.manga.forEach { if (store("manga", it.clientId, it.updatedAt, it)) applied += it.clientId }
        request.chapters.filter { live("manga", it.mangaClientId) }
            .forEach { if (store("chapters", it.clientId, it.updatedAt, it)) applied += it.clientId }
        request.histories.filter { live("manga", it.mangaClientId) && live("chapters", it.chapterClientId) }
            .forEach { if (store("histories", it.clientId, it.updatedAt, it)) applied += it.clientId }
        request.deleted?.categories?.forEach { delete("categories", it) }

        var hasMore = false
        val cursors = HashMap<String, String?>()
        fun page(entity: String): List<Any> {
            val after = request.cursors?.get(entity)?.toLong() ?: request.since
            val news = rows.getValue(entity).values.filter { !it.deleted && it.receivedAt > after }
                .sortedBy { it.receivedAt }
            val more = news.size > pageSize
            hasMore = hasMore || more
            cursors[entity] = if (more) "${news[pageSize - 1].receivedAt}" else null
            return news.take(pageSize).map { it.value }
        }
        val categories = page("categories").map { it as WireCategory }.filterNot { it.clientId in applied }
        val titles = page("manga").map { it as WireTitle }.filterNot { it.clientId in applied }
        val items = page("chapters").map { it as WireItem }.filterNot { it.clientId in applied }
        val histories = page("histories").map { it as WireHistory }.filterNot { it.clientId in applied }
        val deletedAfter = request.cursors?.get("tombstones")?.toLong() ?: request.since
        return SyncResponse(
            categories,
            titles,
            items,
            histories,
            tombstones = rows.mapValues { (_, all) ->
                all.filterValues { it.deleted && it.receivedAt > deletedAfter }.keys.toList()
            },
            hasMore = hasMore,
            syncedAt = if (hasMore) null else stamp(),
            cursors = cursors,
        )
    }
}
