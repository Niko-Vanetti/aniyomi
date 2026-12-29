package eu.kanade.tachiyomi.data.mangayomi

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The two kinds of titles both apps have. Mangayomi also has novels, which stay there. */
enum class MediaKind(val wire: String) {
    MANGA("MANGA"),
    ANIME("ANIME"),
    ;

    companion object {
        fun of(wire: String) = entries.find { it.wire == wire }
    }
}

/*
 * The rows of Mangayomi's sync protocol (`docs/sync.md` there). Each row is stored whole on the
 * other side, so every field it has is kept here, even those Aniyomi has no use for: leaving one
 * out of an update would erase it on the PC.
 */

@Serializable
data class WireCategory(
    val clientId: Long,
    val name: String,
    val forItemType: String,
    val pos: Long? = null,
    val hide: Boolean = false,
    val shouldUpdate: Boolean = true,
    val updatedAt: Long,
)

@Serializable
data class WireTitle(
    val clientId: Long,
    val source: String? = null,
    val sourceId: Long? = null,
    val link: String? = null,
    val itemType: String,
    val name: String? = null,
    val imageUrl: String? = null,
    val description: String? = null,
    val author: String? = null,
    val artist: String? = null,
    val status: String = "UNKNOWN",
    val genre: List<String> = emptyList(),
    val lang: String? = null,
    val lastUpdate: Long? = null,
    val favorite: Boolean = false,
    val dateAdded: Long? = null,
    val lastRead: Long? = null,
    val isLocalArchive: Boolean = false,
    val customCoverFromTracker: String? = null,
    val smartUpdateDays: Long? = null,
    val categoryClientIds: List<Long> = emptyList(),
    val updatedAt: Long,
)

@Serializable
data class WireItem(
    val clientId: Long,
    val mangaClientId: Long,
    val name: String? = null,
    val url: String? = null,
    val scanlator: String? = null,
    val dateUpload: Long? = null,
    val isFiller: Boolean = false,
    val thumbnailUrl: String? = null,
    val description: String? = null,
    val downloadSize: Long? = null,
    val duration: Long? = null,
    val isRead: Boolean = false,
    val isBookmarked: Boolean = false,
    val lastPageRead: String? = null,
    val updatedAt: Long,
)

@Serializable
data class WireHistory(
    val clientId: Long,
    val mangaClientId: Long,
    val chapterClientId: Long,
    val itemType: String,
    val date: Long? = null,
    val readingTimeSeconds: Long = 0,
    val updatedAt: Long,
)

@Serializable
data class WireDeleted(val categories: List<Long>)

@Serializable
data class SyncRequest(
    val since: Long,
    val cursors: Map<String, String?>? = null,
    val categories: List<WireCategory> = emptyList(),
    val manga: List<WireTitle> = emptyList(),
    val chapters: List<WireItem> = emptyList(),
    val histories: List<WireHistory> = emptyList(),
    val deleted: WireDeleted? = null,
)

@Serializable
data class SyncResponse(
    val categories: List<WireCategory> = emptyList(),
    val manga: List<WireTitle> = emptyList(),
    val chapters: List<WireItem> = emptyList(),
    val histories: List<WireHistory> = emptyList(),
    val tombstones: Map<String, List<Long>> = emptyMap(),
    val hasMore: Boolean = false,
    val syncedAt: Long? = null,
    val cursors: Map<String, String?>? = null,
    val mangaClientIdRemap: Map<String, Long> = emptyMap(),
    val chapterClientIdRemap: Map<String, Long> = emptyMap(),
)

val syncJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    explicitNulls = false
    encodeDefaults = true
}

/** Longest texts Mangayomi takes: one value over its limit has the whole request refused. */
object WireLimits {
    const val LINK = 65536

    fun fit(row: WireCategory) = row.copy(name = row.name.clip(200))

    fun fit(row: WireTitle) = row.copy(
        name = row.name?.clip(500),
        imageUrl = row.imageUrl?.takeIf { it.length <= LINK },
        description = row.description?.clip(10000),
        author = row.author?.clip(500),
        artist = row.artist?.clip(500),
        genre = row.genre.map { it.clip(100) },
        categoryClientIds = row.categoryClientIds.take(200),
    )

    fun fit(row: WireItem) = row.copy(
        name = row.name?.clip(500),
        scanlator = row.scanlator?.clip(200),
        thumbnailUrl = row.thumbnailUrl?.takeIf { it.length <= LINK },
        description = row.description?.clip(5000),
    )

    private fun String.clip(max: Int): String = when {
        length <= max -> this
        this[max - 1].isHighSurrogate() -> substring(0, max - 1)
        else -> substring(0, max)
    }
}
