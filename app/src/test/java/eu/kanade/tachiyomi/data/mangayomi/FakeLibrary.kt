package eu.kanade.tachiyomi.data.mangayomi

class FakeLibrary(override val kind: MediaKind) : LocalLibrary {
    var sources = mutableListOf(LocalSource(100, "Latanime", "es"), LocalSource(200, "MetroSeries", "es"))
    val categories = linkedMapOf<Long, LocalCategory>()
    val titles = linkedMapOf<Long, LocalTitle>()
    val items = linkedMapOf<Long, MutableList<LocalItem>>()
    var writes = 0
    private var lastId = 0L

    fun title(
        url: String,
        favorite: Boolean = true,
        categories: Set<Long> = emptySet(),
        episodes: Int = 3,
        sourceId: Long = 100,
    ): Long {
        val id = ++lastId
        titles[id] = LocalTitle(
            id, sourceId, url, "Serie $url", null, null, null, emptyList(), "ONGOING", null, favorite, 5, categories,
        )
        items[id] =
            MutableList(episodes) { item(++lastId, "$url/ep-${it + 1}", "Episodio ${it + 1}", episodes - 1L - it) }
        return id
    }

    private fun item(id: Long, url: String, name: String, order: Long) = LocalItem(
        id, url, name, null, null, null, false, 0, order, Progress(false, 0), false, 0, null, 0, 0,
    )

    fun watch(titleId: Long, episode: Int, done: Boolean, position: Long, at: Long) = edit(titleId, episode) {
        it.copy(progress = Progress.of(done, position), openedAt = at, modifiedAt = at)
    }

    fun edit(titleId: Long, episode: Int, change: (LocalItem) -> LocalItem) {
        val list = items.getValue(titleId)
        val index = list.indexOfFirst { it.name == "Episodio $episode" }
        list[index] = change(list[index])
    }

    fun episode(titleId: Long, episode: Int) = items.getValue(titleId).first { it.name == "Episodio $episode" }
    fun byUrl(url: String) = titles.values.first { it.url == url }

    override suspend fun installedSources() = sources
    override suspend fun source(id: Long) = sources.find { it.id == id }
    override suspend fun categories() = categories.values.toList()
    override suspend fun addCategory(name: String, hidden: Boolean) =
        (++lastId).also { categories[it] = LocalCategory(it, name, hidden) }
    override suspend fun updateCategory(category: LocalCategory) {
        categories[category.id] = category
    }
    override suspend fun removeCategory(id: Long) {
        categories.remove(id)
        titles.replaceAll { _, title -> title.copy(categories = title.categories - id) }
    }
    override suspend fun titles() =
        titles.values.filter { it.favorite || items[it.id].orEmpty().any(LocalItem::hasState) }
    override suspend fun title(id: Long) = titles[id]
    override suspend fun titleUrls(sourceId: Long) =
        titles.values.filter { it.sourceId == sourceId }.map { it.url to it.id }
    override suspend fun items(titleId: Long) = items[titleId].orEmpty().toList()
    override suspend fun addTitle(title: LocalTitle): Long {
        val id = ++lastId
        titles[id] = title.copy(id = id)
        items[id] = mutableListOf()
        return id
    }
    override suspend fun apply(titleId: Long, change: TitleChange): Map<String, Long> {
        writes++
        val title = titles.getValue(titleId)
        titles[titleId] = title.copy(
            favorite = change.favorite ?: title.favorite,
            categories = change.categories ?: title.categories,
        )
        val list = items.getValue(titleId)
        for (edit in change.items) {
            val index = list.indexOfFirst { it.id == edit.id }
            val item = list[index]
            list[index] = item.copy(
                progress = edit.progress ?: item.progress,
                bookmark = edit.bookmark ?: item.bookmark,
                duration = edit.duration ?: item.duration,
                openedAt = edit.openedAt ?: item.openedAt,
            )
        }
        return change.newItems.associate { item ->
            val id = ++lastId
            list += item.copy(id = id)
            item.url to id
        }
    }
}
