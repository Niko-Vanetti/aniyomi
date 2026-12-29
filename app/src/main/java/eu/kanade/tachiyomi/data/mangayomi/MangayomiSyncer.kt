package eu.kanade.tachiyomi.data.mangayomi

import tachiyomi.domain.items.chapter.service.ChapterRecognition
import tachiyomi.domain.items.episode.service.EpisodeRecognition
import java.security.SecureRandom

/** What a sync did, for the user to see. */
data class SyncSummary(
    /** Titles changed on this device. */
    val received: Int,
    /** Titles, episodes and chapters sent to the PC. */
    val sent: Int,
    /** Library titles of the PC from a source this device does not have, as `title (source)`. */
    val unmatched: List<String>,
    /** Titles kept although the PC removed them: too many at once to be on purpose. */
    val kept: Int,
)

/**
 * Keeps this library and the one of Mangayomi in step, over the sync protocol Mangayomi already
 * speaks between its own devices.
 *
 * Mangayomi stores whole rows and the newest wins, so sending one blindly could undo progress made
 * on the PC. Here everything new from the PC is taken first, each value is merged against the last
 * version both sides had, and only then is the result sent.
 */
class MangayomiSyncer(
    private val store: LinkStore,
    private val libraries: List<LocalLibrary>,
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> Long = ::randomClientId,
    private val send: suspend (SyncRequest) -> SyncResponse,
) {
    private var received = 0
    private var sent = 0
    private var kept = 0

    suspend fun sync(): SyncSummary {
        forgetLinkIfLibraryWasReplaced()
        exchange()
        // Sending brings back what changed on the PC meanwhile, hence more than one round.
        for (round in 1..MAX_ROUNDS) {
            val outgoing = Outgoing()
            libraries.forEach { mergeLibrary(it, outgoing) }
            if (outgoing.isEmpty) break
            push(outgoing)
        }
        return SyncSummary(received, sent, unmatched(), kept)
    }

    /**
     * After a reinstall or a wiped database, titles missing here were not removed by anyone: start
     * over, as when just linked, instead of taking them for changes.
     */
    private suspend fun forgetLinkIfLibraryWasReplaced() {
        for (library in libraries) {
            val linked = store.titles().filter { it.wire.itemType == library.kind.wire && !it.gone }
            if (linked.isNotEmpty() && linked.none { library.linkedTitle(it) != null }) {
                store.clear()
                return
            }
        }
    }

    // region Talking to the PC

    private suspend fun exchange(rows: SyncRequest? = null, commit: () -> Unit = {}) {
        val since = store.since
        val first = send(rows?.copy(since = since) ?: SyncRequest(since))
        store.transaction {
            commit()
            receive(first)
            if (!first.hasMore) first.syncedAt?.let { store.since = it }
        }
        if (!first.hasMore) return

        // The host starts an entity over once it reached its end while others still have pages, so
        // the finished ones are asked for nothing. Changes made meanwhile are taken next time:
        // hence the time to go on from is the one before the first page.
        val nothing = CURSORS.associateWith { END }
        val start = send(SyncRequest(since, cursors = nothing)).syncedAt ?: return
        var cursors: Map<String, String?>? = null
        do {
            val page = send(SyncRequest(since, cursors = cursors))
            store.transaction { receive(page) }
            cursors = CURSORS.associateWith { page.cursors?.get(it) ?: END }
        } while (page.hasMore)
        store.since = start
    }

    private fun receive(page: SyncResponse) {
        page.mangaClientIdRemap.forEach { (from, to) -> adoptTitleId(from.toLong(), to) }
        page.chapterClientIdRemap.forEach { (from, to) -> adoptItemId(from.toLong(), to) }

        store.receiveCategories(page.categories)
        store.receiveTitles(page.manga)
        store.receiveItems(page.chapters)
        store.receiveHistories(page.histories)

        val gone = page.tombstones
        val goneCategories = gone["categories"].orEmpty().toSet()
        store.categories().filter { it.wire.clientId in goneCategories }
            .forEach { store.putCategory(it.copy(gone = true)) }
        gone["manga"].orEmpty().mapNotNull(store::title).filterNot { it.gone }
            .forEach { store.putTitle(it.copy(gone = true, localState = null)) }
        store.putItems(gone["chapters"].orEmpty().mapNotNull(store::item).map { it.copy(gone = true) })
        store.discardReceivedRows(
            titles = gone["manga"].orEmpty(),
            items = gone["chapters"].orEmpty(),
            histories = gone["histories"].orEmpty(),
        )
    }

    /** The PC already had this title under another id: go by that one from now on. */
    private fun adoptTitleId(from: Long, to: Long) {
        val title = store.title(from) ?: return
        val items = store.items(from)
        store.removeTitle(from)
        if (store.title(to) != null) return
        store.putTitle(title.copy(wire = title.wire.copy(clientId = to)))
        store.putItems(
            items.map {
                it.copy(
                    wire = it.wire.copy(mangaClientId = to),
                    history = it.history?.copy(mangaClientId = to),
                )
            },
        )
    }

    private fun adoptItemId(from: Long, to: Long) {
        val item = store.item(from) ?: return
        store.removeItem(from)
        if (store.item(to) != null) return
        store.putItems(
            listOf(
                item.copy(
                    wire = item.wire.copy(clientId = to),
                    history = item.history?.copy(chapterClientId = to),
                ),
            ),
        )
    }

    private suspend fun push(outgoing: Outgoing) {
        exchange(
            SyncRequest(
                since = 0,
                categories = outgoing.categories.map { it.wire },
                deleted = outgoing.deletedCategories.takeIf { it.isNotEmpty() }?.let(::WireDeleted),
            ),
        ) {
            outgoing.categories.forEach(store::putCategory)
            outgoing.deletedCategories.forEach(store::removeCategory)
        }
        // Parents first: the host drops what belongs to a title or chapter it does not know.
        outgoing.titles.chunked(TITLES_AT_ONCE).forEach { titles ->
            exchange(SyncRequest(since = 0, manga = titles.map { it.wire })) { titles.forEach(store::putTitle) }
        }
        outgoing.items.chunked(ROWS_AT_ONCE).forEach { items ->
            exchange(SyncRequest(since = 0, chapters = items.map { it.wire })) { store.putItems(items) }
        }
        outgoing.histories.chunked(ROWS_AT_ONCE).forEach { histories ->
            // The host may have given the chapter another id just now.
            val rows = histories.mapNotNull { (localId, history) ->
                val item = store.item(history.chapterClientId)
                    ?: store.itemOf(history.mangaClientId, localId)
                    ?: return@mapNotNull null
                history.copy(chapterClientId = item.wire.clientId, mangaClientId = item.wire.mangaClientId)
            }
            exchange(SyncRequest(since = 0, histories = rows)) {
                store.putItems(rows.mapNotNull { row -> store.item(row.chapterClientId)?.copy(history = row) })
            }
        }
        // Only now, with everything of theirs sent, are these titles in step.
        store.transaction {
            val linked = store.titles().associateBy { it.wire.itemType to it.localId }
            outgoing.settled.forEach { (key, state) ->
                linked[key]?.takeUnless { it.gone }?.let { store.putTitle(it.copy(localState = state)) }
            }
        }
        sent += outgoing.titles.size + outgoing.items.size
    }

    private class Outgoing {
        val categories = mutableListOf<LinkedCategory>()
        val deletedCategories = mutableListOf<Long>()
        val titles = mutableListOf<LinkedTitle>()
        val items = mutableListOf<LinkedItem>()

        /** With the local id of the episode or chapter. */
        val histories = mutableListOf<Pair<Long, WireHistory>>()

        /** State of each title once all of this is sent, by kind and local id. */
        val settled = mutableMapOf<Pair<String, Long>, Int>()

        val size get() = categories.size + deletedCategories.size + titles.size + items.size + histories.size
        val isEmpty get() = size == 0
    }

    // endregion

    // region Merging

    private suspend fun mergeLibrary(library: LocalLibrary, outgoing: Outgoing) {
        val categories = mergeCategories(library, outgoing)
        LibraryMerge(library, categories, outgoing).run()
    }

    /** Gives the local id of each category of the PC, by its id there. */
    private suspend fun mergeCategories(library: LocalLibrary, outgoing: Outgoing): Map<Long, Long> {
        val kind = library.kind.wire
        val locals = library.categories().associateByTo(LinkedHashMap()) { it.id }
        val links = store.categories().filter { it.wire.forItemType == kind }.associateBy { it.wire.clientId }
        // None left while there were some: the library was wiped, not tidied up.
        val wiped = locals.isEmpty() && links.isNotEmpty()
        val news = store.receivedCategories().filter { it.forItemType == kind }.associateBy { it.clientId }

        val byClientId = LinkedHashMap<Long, Long>()
        for (id in links.keys + news.keys) {
            val link = links[id]
            if (link != null && link.gone && id !in news) {
                if (link.localId in locals) {
                    library.removeCategory(link.localId)
                    locals.remove(link.localId)
                }
                store.removeCategory(id)
                continue
            }
            val base = link?.wire?.takeUnless { wiped || link.gone }
            val remote = news[id] ?: link!!.wire
            val local = link?.localId?.let(locals::get) ?: locals.values.find { it.name == remote.name.trim() }

            if (local == null) {
                if (base != null && (id !in news || remote.name == base.name)) {
                    outgoing.deletedCategories += id
                } else {
                    val localId = library.addCategory(remote.name.trim(), remote.hide)
                    locals[localId] = LocalCategory(localId, remote.name.trim(), remote.hide)
                    store.putCategory(LinkedCategory(remote, localId))
                    byClientId[id] = localId
                }
                continue
            }

            val merged = local.copy(
                name = merge(base?.name?.trim(), local.name, remote.name.trim()) { remote.name.trim() },
                hidden = merge(base?.hide, local.hidden, remote.hide) { remote.hide },
            )
            if (merged != local) library.updateCategory(merged)
            locals[local.id] = merged
            byClientId[id] = local.id
            store.putCategory(LinkedCategory(remote, local.id))
            if (merged.name != remote.name.trim() || merged.hidden != remote.hide) {
                val row = remote.copy(name = merged.name, hide = merged.hidden, updatedAt = after(remote.updatedAt))
                outgoing.categories += LinkedCategory(WireLimits.fit(row), local.id)
            }
        }

        var position = (links.values.map { it.wire } + news.values).maxOfOrNull { it.pos ?: 0 } ?: -1
        for (local in locals.values.filterNot { it.id in byClientId.values }) {
            val row = WireCategory(newId(), local.name, kind, ++position, local.hidden, updatedAt = now())
            outgoing.categories += LinkedCategory(WireLimits.fit(row), local.id)
            byClientId[row.clientId] = local.id
        }
        store.discardReceivedCategories(kind)
        return byClientId
    }

    /** One pass over all the titles of [library], sharing what is looked up once. */
    private inner class LibraryMerge(
        private val library: LocalLibrary,
        private val categories: Map<Long, Long>,
        private val outgoing: Outgoing,
    ) {
        private val kind = library.kind
        private lateinit var matcher: SourceMatcher
        private val addresses = HashMap<Long, Map<String, Long>>()

        /** Titles whose removal on the PC is not followed. */
        private var protected = emptySet<Long>()

        suspend fun run() {
            matcher = SourceMatcher(library.installedSources())
            val locals = library.titles().associateBy { it.id }
            followRemovals(locals)

            val news = store.titlesWithNews()
            for (link in links()) {
                val id = link.wire.clientId
                if (id in news || link.gone) continue
                val local = locals[link.localId]?.takeIf { it.isStill(link) } ?: library.linkedTitle(link)
                if (local == null || stateOf(local, library.items(local.id)) != link.localState) mergeTitle(id)
            }
            for (id in news) {
                val type = (store.receivedTitle(id) ?: store.title(id)?.wire)?.itemType
                when {
                    type == kind.wire -> mergeTitle(id)
                    // A novel, or rows left behind by a title deleted since.
                    type == null || MediaKind.of(type) == null -> store.discardReceived(id)
                }
            }

            val linked = links().mapTo(HashSet()) { it.localId }
            val names = pcSourceNames()
            locals.values.filterNot { it.id in linked }.forEach { sendNew(it, names) }
        }

        private fun links() = store.titles().filter { it.wire.itemType == kind.wire }

        private suspend fun followRemovals(locals: Map<Long, LocalTitle>) {
            val links = links()
            val removed = links.filter { it.gone && it.localState == null }
            val taken = links.filter { link ->
                !link.gone && link.wire.favorite && store.receivedTitle(link.wire.clientId)?.favorite == false
            }
            val affected = (removed + taken).filter { locals[it.localId]?.favorite == true }
            if (affected.size > maxOf(MASS_REMOVAL, locals.values.count { it.favorite } / 4)) {
                kept += affected.size
                protected = taken.mapTo(HashSet()) { it.wire.clientId }
                // Unknown again, so they are sent to the PC as new.
                removed.forEach { store.removeTitle(it.wire.clientId) }
                return
            }
            for (link in removed) {
                if (locals[link.localId]?.favorite == true) {
                    library.apply(link.localId, TitleChange(favorite = false))
                    received++
                }
                store.putTitle(link.copy(wire = link.wire.copy(favorite = false), localState = 0))
            }
            // Added to the library again after the PC deleted it.
            links.filter { it.gone && it.localState != null && locals[it.localId]?.favorite == true }
                .forEach { store.removeTitle(it.wire.clientId) }
        }

        private suspend fun mergeTitle(id: Long) {
            val known = store.title(id)
            if (known?.gone == true && store.receivedTitle(id) == null) return store.discardReceived(id)
            var local = known?.let { library.linkedTitle(it) }
            // Gone from this device's database: back to the inbox, as if it had just arrived.
            if (known != null && local == null) store.transaction { returnToInbox(known) }
            val link = known?.takeIf { local != null }

            val remote = store.receivedTitle(id) ?: link?.wire ?: return
            if (remote.isLocalArchive || remote.link.isNullOrBlank()) return store.discardReceived(id)
            val histories = store.receivedHistories(id).groupBy { it.chapterClientId }
                .mapValues { (_, rows) -> rows.maxBy { it.date ?: 0 } }

            var isNewHere = false
            if (local == null) {
                val source = matcher.find(remote.source, remote.lang) ?: return
                val here = addressesOf(source.id)[addressKey(remote.link)]
                if (here != null && links().any { it.localId == here && !it.gone }) return store.discardReceived(id)
                local = here?.let { library.title(it) }
                if (local == null) {
                    if (!remote.favorite && histories.isEmpty()) return
                    local = addTitle(remote, source)
                    isNewHere = true
                }
            }

            val base = link?.wire?.takeUnless { id in protected }
            val favorite = merge(base?.favorite, local.favorite, remote.favorite) { true }
            val remoteCategories = remote.categoryClientIds.mapNotNull(categories::get).toSet()
            val merged = mergeSets(
                base?.categoryClientIds?.mapNotNull(categories::get)?.toSet(),
                local.categories,
                remoteCategories,
            )
            val items = ItemMerge(id, library.items(local.id), histories, isNewHere)

            val change = TitleChange(
                favorite = favorite.takeIf { it != local.favorite },
                categories = merged.takeIf { it != local.categories },
                items = items.changes,
                newItems = items.additions.map { it.second },
            )
            val newIds = if (change.isEmpty) emptyMap() else library.apply(local.id, change)
            if (!change.isEmpty || isNewHere) received++

            // Until the PC has the merged version, the base is the one it has.
            store.transaction {
                store.putTitle(LinkedTitle(remote, local.id, local.url))
                store.putItems(items.links)
                store.putItems(items.additions.map { (row, item) -> row.copy(localId = newIds[item.url]) })
                store.discardReceived(id)
            }

            val after = items.after +
                items.additions.mapNotNull { (_, item) ->
                    newIds[item.url]?.let { item.copy(id = it) }
                }
            val lastOpened = after.maxOfOrNull { it.openedAt ?: 0 } ?: 0
            val newRow = remote.copy(
                favorite = favorite,
                categoryClientIds = remote.categoryClientIds.filter { categories[it]?.let(merged::contains) ?: true } +
                    (merged - remoteCategories).mapNotNull(::categoryOnPc),
                lastRead = maxOf(remote.lastRead ?: 0, lastOpened).takeIf { it > 0 } ?: remote.lastRead,
            )
            val sending = newRow != remote || items.outgoing.isNotEmpty() || items.outgoingHistories.isNotEmpty()
            val state = stateOf(local.copy(favorite = favorite, categories = merged), after)
            if (newRow != remote) {
                val row = WireLimits.fit(newRow.copy(updatedAt = after(remote.updatedAt)))
                outgoing.titles += LinkedTitle(row, local.id, local.url)
            }
            outgoing.items += items.outgoing
            outgoing.histories += items.outgoingHistories
            if (sending) {
                outgoing.settled[kind.wire to local.id] = state
            } else {
                store.putTitle(LinkedTitle(remote, local.id, local.url, state))
            }
        }

        private fun categoryOnPc(localId: Long) = categories.entries.firstOrNull { it.value == localId }?.key

        private fun returnToInbox(link: LinkedTitle) {
            val id = link.wire.clientId
            val items = store.items(id).filterNot { it.gone }
            val newItems = store.receivedItems(id).mapTo(HashSet()) { it.clientId }
            val newHistories = store.receivedHistories(id).mapTo(HashSet()) { it.clientId }
            if (store.receivedTitle(id) == null) store.receiveTitles(listOf(link.wire))
            store.receiveItems(items.map { it.wire }.filterNot { it.clientId in newItems })
            store.receiveHistories(items.mapNotNull { it.history }.filterNot { it.clientId in newHistories })
            store.removeTitle(id)
        }

        private suspend fun addressesOf(sourceId: Long) = addresses.getOrPut(sourceId) {
            library.titleUrls(sourceId).associate { (url, id) -> addressKey(url) to id }
        }

        private suspend fun addTitle(remote: WireTitle, source: LocalSource): LocalTitle {
            val title = LocalTitle(
                id = 0,
                sourceId = source.id,
                url = localAddress(remote.link!!, source.id),
                name = remote.name.orEmpty(),
                author = remote.author,
                artist = remote.artist,
                description = remote.description,
                genre = remote.genre,
                status = remote.status,
                cover = remote.imageUrl,
                favorite = false,
                dateAdded = remote.dateAdded ?: now(),
                categories = emptySet(),
            )
            return title.copy(id = library.addTitle(title)).also { addresses.remove(source.id) }
        }

        /** Extensions here keep addresses without their domain, unless this source shows otherwise. */
        private suspend fun localAddress(url: String, sourceId: Long): String {
            if (!url.startsWith("http://") && !url.startsWith("https://")) return url
            val absolute = library.titleUrls(sourceId).any { (known, _) -> known.startsWith("http") }
            return if (absolute) url else withoutDomain(url)
        }

        /** The names the PC gives its sources: a new title has to use the same to be opened there. */
        private fun pcSourceNames(): Map<Pair<String, String?>, WireTitle> =
            (store.titles().map { it.wire } + store.receivedTitles())
                .filter { it.itemType == kind.wire && it.source != null }
                .associateBy { SourceMatcher.plain(it.source!!) to it.lang }

        private suspend fun sendNew(local: LocalTitle, names: Map<Pair<String, String?>, WireTitle>) {
            val source = library.source(local.sourceId) ?: return
            if (local.url.isBlank() || local.url.length > WireLimits.LINK) return
            val onPc = names[SourceMatcher.plain(source.name) to source.lang]
            val items = library.items(local.id)
            val id = newId()
            val time = now()
            val row = WireTitle(
                clientId = id,
                source = (onPc?.source ?: source.name).take(200),
                sourceId = onPc?.sourceId,
                link = local.url,
                itemType = kind.wire,
                name = local.name,
                imageUrl = local.cover,
                description = local.description,
                author = local.author,
                artist = local.artist,
                status = local.status,
                genre = local.genre,
                lang = source.lang.take(20),
                favorite = local.favorite,
                dateAdded = local.dateAdded,
                lastRead = items.maxOfOrNull { it.openedAt ?: 0 }?.takeIf { it > 0 },
                categoryClientIds = local.categories.mapNotNull(::categoryOnPc),
                updatedAt = time,
            )
            outgoing.titles += LinkedTitle(WireLimits.fit(row), local.id, local.url)
            // Oldest first, the order Mangayomi keeps them in.
            items.sortedByDescending { it.sourceOrder }.forEach { outgoing.addNewItem(id, it, time) }
            outgoing.settled[kind.wire to local.id] = stateOf(local, items)
        }

        private fun Outgoing.addNewItem(titleId: Long, item: LocalItem, time: Long) {
            val row = newRow(titleId, item, time) ?: return
            items += LinkedItem(row, item.id)
            newHistory(row, item, time)?.let { histories += item.id to it }
        }

        private fun newRow(titleId: Long, item: LocalItem, time: Long): WireItem? {
            if (item.url.isBlank() || item.url.length > WireLimits.LINK) return null
            return WireLimits.fit(
                WireItem(
                    clientId = newId(),
                    mangaClientId = titleId,
                    name = item.name,
                    url = item.url,
                    scanlator = item.scanlator,
                    dateUpload = item.dateUpload.takeIf { it > 0 },
                    isFiller = item.filler,
                    thumbnailUrl = item.preview,
                    description = item.summary,
                    duration = item.duration.takeIf { it > 0 },
                    isBookmarked = item.bookmark,
                    lastPageRead = "",
                    updatedAt = time,
                ).withProgress(kind, item.progress),
            )
        }

        private fun newHistory(row: WireItem, item: LocalItem, time: Long, known: WireHistory? = null) =
            item.openedAt?.let { openedAt ->
                WireHistory(
                    clientId = known?.clientId ?: newId(),
                    mangaClientId = row.mangaClientId,
                    chapterClientId = row.clientId,
                    itemType = kind.wire,
                    date = openedAt,
                    readingTimeSeconds = maxOf(known?.readingTimeSeconds ?: 0, item.secondsSpent),
                    updatedAt = if (known == null) time else after(known.updatedAt),
                )
            }

        /** The episodes or chapters of one title, paired with those of the PC and merged. */
        private inner class ItemMerge(
            titleId: Long,
            locals: List<LocalItem>,
            private val newHistories: Map<Long, WireHistory>,
            isNewHere: Boolean,
        ) {
            val changes = mutableListOf<ItemChange>()
            val additions = mutableListOf<Pair<LinkedItem, LocalItem>>()

            /** What the PC has, paired with what is here. */
            val links = mutableListOf<LinkedItem>()
            val outgoing = mutableListOf<LinkedItem>()
            val outgoingHistories = mutableListOf<Pair<Long, WireHistory>>()

            /** The local items once [changes] are made. */
            val after = mutableListOf<LocalItem>()

            private val byId = locals.associateBy { it.id }
            private val byAddress = locals.associateBy { addressKey(it.url) }
            private val byName = locals.groupBy { it.name.trim().lowercase() }
                .mapNotNull { (name, items) -> items.singleOrNull()?.let { name to it } }.toMap()
            private val paired = HashSet<Long>()

            init {
                val known = store.items(titleId).associateBy { it.wire.clientId }
                val news = store.receivedItems(titleId).associateBy { it.clientId }
                val ids = (known.keys + news.keys).sortedBy { known[it]?.gone == true && it !in news }
                // By address first: a name may be shared by an episode the PC has under another one.
                val pairs = LinkedHashMap<Long, LocalItem>()
                for (id in ids) find(known[id], news[id])?.takeIf { paired.add(it.id) }?.let { pairs[id] = it }
                for (id in ids - pairs.keys) {
                    val name = (news[id] ?: known.getValue(id).wire).name?.trim()?.lowercase()
                    byName[name]?.takeIf { paired.add(it.id) }?.let { pairs[id] = it }
                }

                var order = locals.maxOfOrNull { it.sourceOrder } ?: -1
                for (id in ids) {
                    val link = known[id]
                    if (link?.gone == true && id !in news) {
                        pairs[id]?.let(after::add)
                        continue
                    }
                    val remote = news[id] ?: link!!.wire
                    val history = newHistories[id] ?: link?.history
                    val local = pairs[id]
                    if (local != null) {
                        mergeItem(link?.takeUnless { it.gone }, remote, history, local)
                        continue
                    }
                    val hasState = remote.isBookmarked ||
                        history != null ||
                        remote.progress(kind) != Progress(false, 0)
                    val isNews = id in news || id in newHistories
                    val row = LinkedItem(remote, null, history)
                    if (!remote.url.isNullOrBlank() && (isNewHere || (hasState && isNews))) {
                        additions += row to addition(remote, history, ++order)
                    } else {
                        links += row
                    }
                }

                for (local in locals.filterNot { it.id in paired }) {
                    after += local
                    // The PC finds new episodes by itself: it only needs what was done with them.
                    if (!local.hasState) continue
                    val time = now()
                    val row = newRow(titleId, local, time) ?: continue
                    outgoing += LinkedItem(row, local.id)
                    newHistory(row, local, time)?.let { outgoingHistories += local.id to it }
                }
                if (isNewHere) orderNewestFirst()
            }

            private fun find(link: LinkedItem?, news: WireItem?): LocalItem? {
                val address = addressKey((news ?: link!!.wire).url.orEmpty())
                val known = link?.localId?.let(byId::get)
                    // An id may have been given to another episode after a refresh.
                    ?.takeIf { addressKey(it.url) == address || it.name.trim() == link.wire.name?.trim() }
                return known ?: byAddress[address]?.takeIf { address.isNotEmpty() }
            }

            private fun mergeItem(link: LinkedItem?, remote: WireItem, history: WireHistory?, local: LocalItem) {
                val base = link?.wire
                val localIsNewer = local.modifiedAt > remote.updatedAt
                val progress =
                    mergeProgress(base?.progress(kind), local.progress, remote.progress(kind), localIsNewer)
                val bookmark = merge(base?.isBookmarked, local.bookmark, remote.isBookmarked) {
                    if (base == null || localIsNewer) local.bookmark || base == null else remote.isBookmarked
                }

                val openedThere = history?.date
                val openedHere = local.openedAt
                // Missing here and nothing new from the PC: it was erased from the history here.
                val erasedHere = openedHere == null && link?.history != null && link.history == history
                val opened = openedThere?.takeIf { !erasedHere && it > (openedHere ?: 0) }

                val change = ItemChange(
                    id = local.id,
                    progress = progress.takeIf { it != local.progress },
                    bookmark = bookmark.takeIf { it != local.bookmark },
                    duration = remote.duration?.takeIf { local.duration == 0L && it >= MIN_DURATION_MS },
                    openedAt = opened,
                )
                if (change != ItemChange(local.id)) changes += change
                val merged = local.copy(progress = progress, bookmark = bookmark, openedAt = opened ?: openedHere)
                after += merged

                links += LinkedItem(remote, local.id, history)
                if (progress != remote.progress(kind) || bookmark != remote.isBookmarked) {
                    val row = remote.withProgress(kind, progress).copy(
                        isBookmarked = bookmark,
                        duration = remote.duration ?: local.duration.takeIf { it > 0 },
                        updatedAt = after(remote.updatedAt),
                    )
                    outgoing += LinkedItem(WireLimits.fit(row), local.id, history)
                }
                if (openedHere != null && openedHere > (openedThere ?: 0)) {
                    newHistory(remote, merged, now(), history)?.let { outgoingHistories += local.id to it }
                }
            }

            private fun addition(remote: WireItem, history: WireHistory?, order: Long) = LocalItem(
                id = 0,
                url = if (byAddress.values.any {
                        it.url.startsWith("http")
                    }
                ) {
                    remote.url!!
                } else {
                    withoutDomain(remote.url!!)
                },
                name = remote.name.orEmpty(),
                scanlator = remote.scanlator?.takeIf { it.isNotBlank() },
                summary = remote.description,
                preview = remote.thumbnailUrl,
                filler = remote.isFiller,
                dateUpload = remote.dateUpload ?: 0,
                sourceOrder = order,
                progress = remote.progress(kind),
                bookmark = remote.isBookmarked,
                duration = remote.duration?.takeIf { it >= MIN_DURATION_MS } ?: 0,
                openedAt = history?.date,
                secondsSpent = history?.readingTimeSeconds ?: 0,
                modifiedAt = 0,
            )

            /**
             * Aniyomi counts from the newest one, and the PC gives them by when they last changed.
             * Refreshing the title later puts them in the order of its source.
             */
            private fun orderNewestFirst() {
                val sorted = additions.sortedByDescending { (_, item) ->
                    when (kind) {
                        MediaKind.ANIME -> EpisodeRecognition.parseEpisodeNumber("", item.name)
                        MediaKind.MANGA -> ChapterRecognition.parseChapterNumber("", item.name)
                    }
                }
                additions.clear()
                sorted.mapIndexedTo(additions) { order, (row, item) -> row to item.copy(sourceOrder = order.toLong()) }
            }
        }
    }

    // endregion

    private fun unmatched(): List<String> {
        val kinds = libraries.map { it.kind.wire }
        return store.receivedTitles()
            .filter { it.favorite && it.itemType in kinds && !it.isLocalArchive }
            .map { "${it.name.orEmpty()} (${it.source.orEmpty()})" }
            .sorted()
    }

    /** A time that wins over [updatedAt], even when the PC's clock is ahead. */
    private fun after(updatedAt: Long) = maxOf(now(), updatedAt + 1)

    private suspend fun LocalLibrary.linkedTitle(link: LinkedTitle) =
        title(link.localId)?.takeIf { it.isStill(link) }

    private fun LocalTitle.isStill(link: LinkedTitle) = addressKey(url) == addressKey(link.localUrl)

    private fun LinkStore.itemOf(titleId: Long, localId: Long) = items(titleId).find { it.localId == localId }

    private companion object {
        const val MAX_ROUNDS = 4
        const val ROWS_AT_ONCE = 2000
        const val TITLES_AT_ONCE = 500
        const val MASS_REMOVAL = 10
        const val MIN_DURATION_MS = 60_000L

        val CURSORS = listOf("categories", "manga", "chapters", "tracks", "histories", "updates", "tombstones")

        /** After every row the host may ever have. */
        const val END = "9007199254740991"

        fun stateOf(title: LocalTitle, items: List<LocalItem>): Int {
            val state = items.sortedBy { it.id }.map { listOf(it.id, it.progress, it.bookmark, it.openedAt) }
            return listOf(title.favorite, title.categories.sorted(), state).hashCode()
        }

        fun withoutDomain(url: String): String {
            if (!url.startsWith("http://") && !url.startsWith("https://")) return url
            val rest = url.substringAfter("://")
            val start = rest.indexOfAny(charArrayOf('/', '?', '#'))
            return if (start < 0) "/" else rest.substring(start)
        }
    }
}

private val random = SecureRandom()

/** Within 2^52 and never 0, as Mangayomi makes them. */
private fun randomClientId(): Long = (random.nextLong() and 0xFFFFFFFFFFFFF).coerceAtLeast(1)
