package eu.kanade.tachiyomi.data.mangayomi

import data.Chapters
import data.Mangas
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import kotlinx.coroutines.flow.first
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.items.chapter.service.ChapterRecognition
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.source.local.entries.manga.LocalMangaSource
import java.util.Date

class MangaLibrary(
    private val handler: MangaDatabaseHandler,
    private val sourceManager: MangaSourceManager,
) : LocalLibrary {

    override val kind = MediaKind.MANGA

    override suspend fun installedSources(): List<LocalSource> {
        sourceManager.isInitialized.first { it }
        return sourceManager.getCatalogueSources().filterNot { it.id == LocalMangaSource.ID }.map { it.toLocal() }
    }

    override suspend fun source(id: Long) = sourceManager.getOrStub(id).toLocal().takeIf { it.name.isNotBlank() }

    private fun MangaSource.toLocal() = LocalSource(id, name, lang)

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
            handler.awaitList { mangasQueries.getFavorites() } +
                handler.awaitList { mangasQueries.getReadMangaNotInLibrary() }
            )
            .filterNot { it.source == LocalMangaSource.ID }
            .map { it.toLocal() }

    override suspend fun title(id: Long) = handler.awaitOneOrNull { mangasQueries.getMangaById(id) }?.toLocal()

    private suspend fun Mangas.toLocal() = LocalTitle(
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
        categories = handler.awaitList { categoriesQueries.getCategoriesByMangaId(_id) }
            .map { it.id }.filter { it > 0 }.toSet(),
    )

    override suspend fun titleUrls(sourceId: Long) = handler.awaitList { mangasQueries.getAllManga() }
        .filter { it.source == sourceId }
        .map { it.url to it._id }

    override suspend fun items(titleId: Long): List<LocalItem> {
        val history = handler.awaitList { historyQueries.getHistoryByMangaId(titleId) }.associateBy { it.chapter_id }
        // Chapters of groups the user hides count too: 0 asks for all of them.
        return handler.awaitList { chaptersQueries.getChaptersByMangaId(titleId, 0) }.map {
            it.toLocal(history[it._id]?.last_read?.time, history[it._id]?.time_read ?: 0)
        }
    }

    private fun Chapters.toLocal(openedAt: Long?, timeSpent: Long) = LocalItem(
        id = _id,
        url = url,
        name = name,
        scanlator = scanlator,
        summary = null,
        preview = null,
        filler = false,
        dateUpload = date_upload,
        sourceOrder = source_order,
        progress = Progress.of(read, last_page_read),
        bookmark = bookmark,
        duration = 0,
        openedAt = openedAt?.takeIf { it > 0 },
        secondsSpent = timeSpent / 1000,
        modifiedAt = last_modified_at * 1000,
    )

    override suspend fun addTitle(title: LocalTitle): Long = handler.await(inTransaction = true) {
        mangasQueries.insert(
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
            chapterFlags = 0,
            coverLastModified = 0,
            dateAdded = title.dateAdded,
            updateStrategy = UpdateStrategy.ALWAYS_UPDATE,
            version = 0,
        )
        mangasQueries.selectLastInsertedRowId().executeAsOne()
    }

    override suspend fun apply(titleId: Long, change: TitleChange): Map<String, Long> =
        handler.await(inTransaction = true) {
            change.favorite?.let { favorite ->
                mangasQueries.update(
                    source = null, url = null, artist = null, author = null, description = null, genre = null,
                    title = null, status = null, thumbnailUrl = null, favorite = favorite, lastUpdate = null,
                    nextUpdate = null, initialized = null, viewer = null, chapterFlags = null,
                    coverLastModified = null, dateAdded = null, updateStrategy = null, calculateInterval = null,
                    version = null, isSyncing = null, mangaId = titleId,
                )
            }
            change.categories?.let { categories ->
                mangas_categoriesQueries.deleteMangaCategoryByMangaId(titleId)
                categories.forEach { mangas_categoriesQueries.insert(titleId, it) }
            }
            for (item in change.items) {
                if (item.progress != null || item.bookmark != null) {
                    chaptersQueries.update(
                        mangaId = null, url = null, name = null, scanlator = null,
                        read = item.progress?.done, bookmark = item.bookmark,
                        lastPageRead = item.progress?.position, chapterNumber = null, sourceOrder = null,
                        dateFetch = null, dateUpload = null, version = null, isSyncing = null, chapterId = item.id,
                    )
                }
                item.openedAt?.let { historyQueries.upsert(item.id, Date(it), 0) }
            }
            if (change.newItems.isEmpty()) return@await emptyMap()

            val title = mangasQueries.getMangaById(titleId).executeAsOne().title
            change.newItems.associate { item ->
                chaptersQueries.insert(
                    mangaId = titleId,
                    url = item.url,
                    name = item.name,
                    scanlator = item.scanlator,
                    read = item.progress.done,
                    bookmark = item.bookmark,
                    lastPageRead = item.progress.position,
                    chapterNumber = ChapterRecognition.parseChapterNumber(title, item.name),
                    sourceOrder = item.sourceOrder,
                    dateFetch = System.currentTimeMillis(),
                    dateUpload = item.dateUpload,
                    version = 0,
                )
                val id = chaptersQueries.selectLastInsertedRowId().executeAsOne()
                item.openedAt?.let { historyQueries.upsert(id, Date(it), item.secondsSpent * 1000) }
                item.url to id
            }
        }
}
