package eu.kanade.tachiyomi.data.mangayomi

import dataanime.Animes
import dataanime.Episodes
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.FetchType
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.domain.items.episode.service.EpisodeRecognition
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.source.local.entries.anime.LocalAnimeSource
import java.util.Date

class AnimeLibrary(
    private val handler: AnimeDatabaseHandler,
    private val sourceManager: AnimeSourceManager,
) : LocalLibrary {

    override val kind = MediaKind.ANIME

    override suspend fun installedSources(): List<LocalSource> {
        sourceManager.isInitialized.first { it }
        return sourceManager.getAll().filterNot { it.id == LocalAnimeSource.ID }.map { it.toLocal() }
    }

    override suspend fun source(id: Long) = sourceManager.getOrStub(id).toLocal().takeIf { it.name.isNotBlank() }

    private fun AnimeSource.toLocal() = LocalSource(id, name, lang)

    override suspend fun categories() = handler.awaitList { categoriesQueries.getCategories() }
        .filter { it.id > 0 }
        .map { LocalCategory(it.id, it.name, it.hidden != 0L) }

    override suspend fun addCategory(name: String, hidden: Boolean): Long = handler.await(inTransaction = true) {
        val order = categoriesQueries.getCategories().executeAsList().maxOfOrNull { it.order } ?: -1
        categoriesQueries.insert(name, order + 1, 0)
        val id = categoriesQueries.selectLastInsertedRowId().executeAsOne()
        if (hidden) categoriesQueries.update(name = null, order = null, flags = null, hidden = 1, categoryId = id)
        id
    }

    override suspend fun updateCategory(category: LocalCategory) = handler.await {
        categoriesQueries.update(
            name = category.name,
            order = null,
            flags = null,
            hidden = if (category.hidden) 1 else 0,
            categoryId = category.id,
        )
        Unit
    }

    override suspend fun removeCategory(id: Long) = handler.await {
        categoriesQueries.delete(id)
        Unit
    }

    override suspend fun titles(): List<LocalTitle> =
        (
            handler.awaitList { animesQueries.getFavorites() } +
                handler.awaitList { animesQueries.getWatchedAnimeNotInLibrary() }
            )
            .filterNot { it.source == LocalAnimeSource.ID }
            .map { it.toLocal() }

    override suspend fun title(id: Long) = handler.awaitOneOrNull { animesQueries.getAnimeById(id) }?.toLocal()

    private suspend fun Animes.toLocal() = LocalTitle(
        id = _id,
        sourceId = source,
        url = url,
        name = title,
        author = author,
        artist = artist,
        description = description,
        genre = genre.orEmpty(),
        status = Statuses.toWire(status),
        cover = thumbnail_url,
        favorite = favorite,
        dateAdded = date_added,
        categories = handler.awaitList { categoriesQueries.getCategoriesByAnimeId(_id) }
            .map { it.id }.filter { it > 0 }.toSet(),
    )

    override suspend fun titleUrls(sourceId: Long) = handler.awaitList { animesQueries.getAllAnime() }
        .filter { it.source == sourceId }
        .map { it.url to it._id }

    override suspend fun items(titleId: Long): List<LocalItem> {
        val history = handler.awaitList { animehistoryQueries.getHistoryByAnimeId(titleId) }
            .associate { it.episode_id to it.last_seen?.time }
        return handler.awaitList { episodesQueries.getEpisodesByAnimeId(titleId) }
            .map { it.toLocal(history[it._id]) }
    }

    private fun Episodes.toLocal(openedAt: Long?) = LocalItem(
        id = _id,
        url = url,
        name = name,
        scanlator = scanlator,
        summary = summary,
        preview = preview_url,
        filler = fillermark,
        dateUpload = date_upload,
        sourceOrder = source_order,
        progress = Progress.of(seen, last_second_seen),
        bookmark = bookmark,
        duration = total_seconds,
        openedAt = openedAt?.takeIf { it > 0 },
        secondsSpent = 0,
        modifiedAt = last_modified_at * 1000,
    )

    override suspend fun addTitle(title: LocalTitle): Long = handler.await(inTransaction = true) {
        animesQueries.insert(
            source = title.sourceId,
            url = title.url,
            artist = title.artist,
            author = title.author,
            description = title.description,
            genre = title.genre,
            title = title.name,
            status = Statuses.toLocal(title.status),
            thumbnailUrl = title.cover,
            favorite = title.favorite,
            lastUpdate = 0,
            nextUpdate = 0,
            calculateInterval = 0,
            // Its page asks the source for the details the first time it is opened.
            initialized = false,
            viewerFlags = 0,
            episodeFlags = 0,
            coverLastModified = 0,
            dateAdded = title.dateAdded,
            updateStrategy = AnimeUpdateStrategy.ALWAYS_UPDATE,
            version = 0,
            fetchType = FetchType.Episodes,
            parentId = null,
            seasonFlags = 0,
            seasonNumber = -1.0,
            seasonSourceOrder = 0,
            backgroundUrl = null,
            backgroundLastModified = 0,
            memo = NO_MEMO,
        )
        animesQueries.selectLastInsertedRowId().executeAsOne()
    }

    override suspend fun apply(titleId: Long, change: TitleChange): Map<String, Long> =
        handler.await(inTransaction = true) {
            change.favorite?.let { favorite ->
                animesQueries.update(
                    source = null, url = null, artist = null, author = null, description = null, genre = null,
                    title = null, status = null, thumbnailUrl = null, favorite = favorite, lastUpdate = null,
                    nextUpdate = null, initialized = null, viewer = null, episodeFlags = null,
                    coverLastModified = null, dateAdded = null, updateStrategy = null, calculateInterval = null,
                    version = null, isSyncing = null, fetchType = null, parentId = null, seasonFlags = null,
                    seasonNumber = null, seasonSourceOrder = null, backgroundUrl = null,
                    backgroundLastModified = null, memo = null, animeId = titleId,
                )
            }
            change.categories?.let { categories ->
                animes_categoriesQueries.deleteAnimeCategoryByAnimeId(titleId)
                categories.forEach { animes_categoriesQueries.insert(titleId, it) }
            }
            for (item in change.items) {
                if (item.progress != null || item.bookmark != null || item.duration != null) {
                    episodesQueries.update(
                        animeId = null, url = null, name = null, scanlator = null,
                        seen = item.progress?.done, bookmark = item.bookmark,
                        lastSecondSeen = item.progress?.position, totalSeconds = item.duration,
                        episodeNumber = null, sourceOrder = null, dateFetch = null, dateUpload = null,
                        version = null, isSyncing = null, summary = null, previewUrl = null, fillermark = null,
                        memo = null, episodeId = item.id,
                    )
                }
                item.openedAt?.let { animehistoryQueries.upsert(item.id, Date(it)) }
            }
            if (change.newItems.isEmpty()) return@await emptyMap()

            val title = animesQueries.getAnimeById(titleId).executeAsOne().title
            change.newItems.associate { item ->
                episodesQueries.insert(
                    animeId = titleId,
                    url = item.url,
                    name = item.name,
                    scanlator = item.scanlator,
                    seen = item.progress.done,
                    bookmark = item.bookmark,
                    lastSecondSeen = item.progress.position,
                    totalSeconds = item.duration,
                    episodeNumber = EpisodeRecognition.parseEpisodeNumber(title, item.name),
                    sourceOrder = item.sourceOrder,
                    dateFetch = System.currentTimeMillis(),
                    dateUpload = item.dateUpload,
                    version = 0,
                    summary = item.summary,
                    previewUrl = item.preview,
                    fillermark = item.filler,
                    memo = NO_MEMO,
                )
                val id = episodesQueries.selectLastInsertedRowId().executeAsOne()
                item.openedAt?.let { animehistoryQueries.upsert(id, Date(it)) }
                item.url to id
            }
        }

    private companion object {
        val NO_MEMO = JsonObject(emptyMap())
    }
}
