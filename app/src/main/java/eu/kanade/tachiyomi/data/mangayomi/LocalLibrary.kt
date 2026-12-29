package eu.kanade.tachiyomi.data.mangayomi

/** How far into an episode or chapter: milliseconds, or pages counted from 0. */
data class Progress(val done: Boolean, val position: Long) {
    companion object {
        /** A finished item has no position: each app keeps its own idea of one. */
        fun of(done: Boolean, position: Long) = Progress(done, if (done) 0 else position.coerceAtLeast(0))
    }
}

data class LocalCategory(val id: Long, val name: String, val hidden: Boolean)

data class LocalTitle(
    val id: Long,
    val sourceId: Long,
    val url: String,
    val name: String,
    val author: String?,
    val artist: String?,
    val description: String?,
    val genre: List<String>,
    /** One of the protocol's statuses. */
    val status: String,
    val cover: String?,
    val favorite: Boolean,
    val dateAdded: Long,
    val categories: Set<Long>,
)

data class LocalItem(
    val id: Long,
    val url: String,
    val name: String,
    val scanlator: String?,
    val summary: String?,
    val preview: String?,
    val filler: Boolean,
    val dateUpload: Long,
    val sourceOrder: Long,
    val progress: Progress,
    val bookmark: Boolean,
    /** Milliseconds, 0 when not known. */
    val duration: Long,
    /** When it was last opened, null when it is not in the history. */
    val openedAt: Long?,
    val secondsSpent: Long,
    val modifiedAt: Long,
) {
    val hasState get() = progress.done || progress.position > 0 || bookmark || openedAt != null
}

/** A change to one item: a null field stays as it is. */
data class ItemChange(
    val id: Long,
    val progress: Progress? = null,
    val bookmark: Boolean? = null,
    val duration: Long? = null,
    val openedAt: Long? = null,
)

/** A change to one title: a null field stays as it is. */
data class TitleChange(
    val favorite: Boolean? = null,
    val categories: Set<Long>? = null,
    val items: List<ItemChange> = emptyList(),
    val newItems: List<LocalItem> = emptyList(),
) {
    val isEmpty get() = this == TitleChange()
}

data class LocalSource(val id: Long, val name: String, val lang: String)

/** One half of Aniyomi's library: its anime or its manga, each in a database of its own. */
interface LocalLibrary {
    val kind: MediaKind

    /** Sources that can be opened on this device. */
    suspend fun installedSources(): List<LocalSource>

    /** Name and language of a source, even one no longer installed. */
    suspend fun source(id: Long): LocalSource?

    suspend fun categories(): List<LocalCategory>
    suspend fun addCategory(name: String, hidden: Boolean): Long
    suspend fun updateCategory(category: LocalCategory)
    suspend fun removeCategory(id: Long)

    /** Titles worth sharing: those in the library or with something watched or read. */
    suspend fun titles(): List<LocalTitle>
    suspend fun title(id: Long): LocalTitle?

    /** The titles of a source, as `address to id`, whether or not they are in the library. */
    suspend fun titleUrls(sourceId: Long): List<Pair<String, Long>>
    suspend fun items(titleId: Long): List<LocalItem>

    suspend fun addTitle(title: LocalTitle): Long

    /** All of it or none, and gives the ids of the new items by their address. */
    suspend fun apply(titleId: Long, change: TitleChange): Map<String, Long>
}
