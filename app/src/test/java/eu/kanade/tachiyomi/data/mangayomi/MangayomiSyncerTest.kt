package eu.kanade.tachiyomi.data.mangayomi

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Against a host made of memory; [LiveHostTest] runs the same against Mangayomi's own. */
open class MangayomiSyncerTest {
    protected open fun startTime() = 1_790_000_000_000
    private var time = 0L
    private val fake = FakeHost({ time })

    /** Sends as the phone, and as the PC. */
    protected open suspend fun phoneSends(request: SyncRequest) = fake.handle(request)
    protected open suspend fun pcSends(request: SyncRequest) = fake.handle(request)
    protected open fun pcDeletes(titleId: Long) = fake.delete("manga", titleId)

    private val anime = FakeLibrary(MediaKind.ANIME)
    private val manga = FakeLibrary(MediaKind.MANGA)
    private val store = MemoryLinkStore()
    private var requests = mutableListOf<SyncRequest>()

    @BeforeEach
    fun setTime() {
        time = startTime()
    }

    private fun tick(): Long {
        time += 60_000
        return time
    }

    private fun sync(): SyncSummary = runBlocking {
        tick()
        requests.clear()
        MangayomiSyncer(store, listOf(anime, manga), { time }) { request ->
            requests += request
            phoneSends(request)
        }.sync()
    }

    /** Everything the PC has, as another device would get it. */
    private fun onPc(): SyncResponse = runBlocking {
        var cursors: Map<String, String?>? = null
        var all = SyncResponse()
        do {
            val page = pcSends(SyncRequest(0, cursors = cursors))
            all = SyncResponse(
                all.categories + page.categories,
                all.manga + page.manga,
                all.chapters + page.chapters,
                all.histories + page.histories,
            )
            cursors = page.cursors
        } while (page.hasMore)
        SyncResponse(
            all.categories.associateBy { it.clientId }.values.toList(),
            all.manga.associateBy { it.clientId }.values.toList(),
            all.chapters.associateBy { it.clientId }.values.toList(),
            all.histories.associateBy { it.clientId }.values.toList(),
        )
    }

    private fun pcSaves(
        titles: List<WireTitle> = emptyList(),
        items: List<WireItem> = emptyList(),
        histories: List<WireHistory> = emptyList(),
        categories: List<WireCategory> = emptyList(),
    ) = runBlocking {
        tick()
        pcSends(SyncRequest(0, categories = categories, manga = titles, chapters = items, histories = histories))
    }

    private fun pcTitle(id: Long, link: String, source: String = "Latanime", categories: List<Long> = emptyList()) =
        WireTitle(
            id, source, 77, link, "ANIME", "Serie $link", lang = "es", favorite = true,
            smartUpdateDays = 9, categoryClientIds = categories, updatedAt = tick(),
        )

    private fun pcItems(titleId: Long, link: String, count: Int = 3) = (1..count).map {
        WireItem(titleId * 100 + it, titleId, "Episodio $it", "$link/ep-$it", lastPageRead = "", updatedAt = tick())
    }

    private fun pcEpisode(name: Int) = onPc().chapters.single { it.name == "Episodio $name" }

    @Test
    fun `the PC gets the library of the phone`() {
        val category = runBlocking { anime.addCategory("Viendo", false) }
        val id = anime.title("/anime/avatar", categories = setOf(category), episodes = 13)
        anime.watch(id, 10, true, 0, tick())
        anime.watch(id, 11, false, 754_000, tick())
        manga.title("/manga/uno", episodes = 5)
        manga.watch(manga.byUrl("/manga/uno").id, 2, false, 6, tick())

        sync().sent shouldBe 20

        val pc = onPc()
        pc.categories.single().name shouldBe "Viendo"
        val title = pc.manga.single { it.itemType == "ANIME" }
        title.categoryClientIds shouldContainExactly listOf(pc.categories.single().clientId)
        title.source shouldBe "Latanime"
        pc.chapters.single { it.name == "Episodio 10" }.isRead shouldBe true
        pc.chapters.single { it.name == "Episodio 11" }.lastPageRead shouldBe "754000"
        // The page counted from 0 here is counted from 1 there.
        pc.chapters.single { it.url == "/manga/uno/ep-2" }.lastPageRead shouldBe "7"
        pc.histories shouldHaveSize 3
    }

    @Test
    fun `the phone gets the library of the PC, whatever its size`() {
        pcSaves(categories = listOf(WireCategory(9, "Favoritos", "ANIME", updatedAt = tick())))
        pcSaves(listOf(pcTitle(1, "/anime/a", categories = listOf(9)), pcTitle(2, "/anime/b")))
        pcSaves(items = pcItems(1, "/anime/a", 11) + pcItems(2, "/anime/b", 3))
        val seen = pcItems(1, "/anime/a", 11)[4].copy(isRead = true, updatedAt = tick())
        pcSaves(items = listOf(seen), histories = listOf(WireHistory(5, 1, seen.clientId, "ANIME", 1234, 0, tick())))

        sync()

        val title = anime.byUrl("/anime/a")
        title.favorite shouldBe true
        title.categories.map { anime.categories.getValue(it).name } shouldContainExactly listOf("Favoritos")
        anime.items.getValue(title.id) shouldHaveSize 11
        anime.episode(title.id, 5).progress.done shouldBe true
        anime.episode(title.id, 5).openedAt shouldBe 1234
        // Aniyomi counts from the newest.
        anime.episode(title.id, 11).sourceOrder shouldBe 0
        anime.items.getValue(anime.byUrl("/anime/b").id) shouldHaveSize 3
    }

    @Test
    fun `linking two libraries only adds`() {
        val id = anime.title("/anime/a")
        anime.watch(id, 1, true, 0, tick())
        anime.watch(id, 2, false, 60_000, tick())
        // The PC has another domain in the address, and is newer: neither may undo the phone.
        pcSaves(listOf(pcTitle(1, "https://latanime.org/anime/a/")))
        pcSaves(
            items = pcItems(1, "/anime/a").mapIndexed { i, it ->
                when (i) {
                    1 -> it.copy(lastPageRead = "300000")
                    2 -> it.copy(isRead = true)
                    else -> it
                }
            },
        )

        sync()

        anime.titles.values shouldHaveSize 1
        anime.episode(id, 1).progress.done shouldBe true
        anime.episode(id, 2).progress.position shouldBe 300_000
        anime.episode(id, 3).progress.done shouldBe true
        onPc().manga shouldHaveSize 1
        pcEpisode(1).isRead shouldBe true
        pcEpisode(2).lastPageRead shouldBe "300000"
        // What only the PC knows about the title is still there.
        onPc().manga.single().smartUpdateDays shouldBe 9
    }

    @Test
    fun `nothing is sent or written when nothing changed`() {
        val id = anime.title("/anime/a")
        anime.watch(id, 1, true, 0, tick())
        pcSaves(listOf(pcTitle(1, "/anime/b")))
        pcSaves(items = pcItems(1, "/anime/b"))
        sync()
        sync()
        val writes = anime.writes

        val summary = sync()

        summary.sent shouldBe 0
        summary.received shouldBe 0
        anime.writes shouldBe writes
        requests shouldHaveSize 1
    }

    @Test
    fun `progress goes both ways and changes to different things are both kept`() {
        val id = anime.title("/anime/a")
        sync()
        val first = pcEpisode(1)
        pcSaves(items = listOf(first.copy(lastPageRead = "500000", updatedAt = tick())))
        sync()
        anime.episode(id, 1).progress.position shouldBe 500_000

        // The phone goes on offline while the PC only refreshes the episode, later and with old progress.
        anime.watch(id, 1, false, 900_000, tick())
        anime.edit(id, 2) { it.copy(bookmark = true, modifiedAt = tick()) }
        pcSaves(items = listOf(pcEpisode(1).copy(description = "nuevo", updatedAt = tick())))
        sync()

        anime.episode(id, 1).progress.position shouldBe 900_000
        pcEpisode(1).lastPageRead shouldBe "900000"
        pcEpisode(1).description shouldBe "nuevo"
        pcEpisode(2).isBookmarked shouldBe true
    }

    @Test
    fun `when both moved, the newest wins, and marking as not seen is respected`() {
        val id = anime.title("/anime/a")
        anime.watch(id, 2, true, 0, tick())
        sync()

        anime.watch(id, 1, false, 100_000, tick())
        pcSaves(items = listOf(pcEpisode(1).copy(lastPageRead = "200000", updatedAt = tick())))
        pcSaves(items = listOf(pcEpisode(2).copy(isRead = false, lastPageRead = "", updatedAt = tick())))
        sync()
        anime.episode(id, 1).progress.position shouldBe 200_000
        anime.episode(id, 2).progress shouldBe Progress(false, 0)

        pcSaves(items = listOf(pcEpisode(1).copy(lastPageRead = "300000", updatedAt = tick())))
        anime.watch(id, 1, false, 250_000, tick())
        sync()
        anime.episode(id, 1).progress.position shouldBe 250_000
        pcEpisode(1).lastPageRead shouldBe "250000"
    }

    @Test
    fun `categories are renamed, assigned and deleted on both sides`() {
        val watching = runBlocking { anime.addCategory("Viendo", false) }
        val later = runBlocking { anime.addCategory("Luego", false) }
        val id = anime.title("/anime/a", categories = setOf(watching))
        sync()

        val pcWatching = onPc().categories.single { it.name == "Viendo" }
        pcSaves(categories = listOf(pcWatching.copy(name = "En curso", updatedAt = tick())))
        anime.titles[id] = anime.titles.getValue(id).copy(categories = setOf(watching, later))
        sync()
        anime.categories.getValue(watching).name shouldBe "En curso"
        onPc().manga.single().categoryClientIds shouldHaveSize 2

        runBlocking { anime.removeCategory(later) }
        sync()
        onPc().categories.map { it.name } shouldContainExactly listOf("En curso")
        anime.titles.getValue(id).categories shouldBe setOf(watching)
    }

    @Test
    fun `a title removed on either side leaves the library of the other`() {
        val a = anime.title("/anime/a")
        val b = anime.title("/anime/b")
        anime.watch(b, 1, true, 0, tick())
        sync()

        anime.titles[a] = anime.titles.getValue(a).copy(favorite = false)
        sync()
        onPc().manga.single { it.link == "/anime/a" }.favorite shouldBe false

        tick()
        pcDeletes(onPc().manga.single { it.link == "/anime/b" }.clientId)
        sync()
        anime.titles.getValue(b).favorite shouldBe false
        // What was watched stays, and does not bring the title back to the PC.
        anime.episode(b, 1).progress.done shouldBe true
        sync().sent shouldBe 0
        onPc().manga.none { it.link == "/anime/b" } shouldBe true

        anime.titles[b] = anime.titles.getValue(b).copy(favorite = true)
        sync()
        onPc().manga.single { it.link == "/anime/b" }.favorite shouldBe true
    }

    @Test
    fun `a mass removal on the PC is not followed`() {
        repeat(12) { anime.title("/anime/$it", episodes = 1) }
        sync()
        tick()
        onPc().manga.forEach { pcDeletes(it.clientId) }

        sync().kept shouldBe 12

        anime.titles.values.count { it.favorite } shouldBe 12
        onPc().manga shouldHaveSize 12
    }

    @Test
    fun `a title waits until its source is installed`() {
        pcSaves(listOf(pcTitle(1, "/anime/a", source = "Otra Fuente")))
        val items = pcItems(1, "/anime/a")
        pcSaves(items = listOf(items[0].copy(isRead = true)) + items.drop(1))

        sync().unmatched shouldContainExactly listOf("Serie /anime/a (Otra Fuente)")
        anime.titles.values.shouldBeEmpty()

        anime.sources += LocalSource(300, "OtraFuente", "es")
        sync().unmatched.shouldBeEmpty()
        val title = anime.byUrl("/anime/a")
        title.sourceId shouldBe 300
        anime.episode(title.id, 1).progress.done shouldBe true
    }

    @Test
    fun `a wiped library is filled again instead of emptying the PC`() {
        val id = anime.title("/anime/a")
        anime.watch(id, 1, true, 0, tick())
        sync()
        anime.titles.clear()
        anime.items.clear()

        sync()

        val title = anime.byUrl("/anime/a")
        title.favorite shouldBe true
        anime.episode(title.id, 1).progress.done shouldBe true
        onPc().manga.single().favorite shouldBe true
    }

    @Test
    fun `a sync cut short goes on where it stopped`() {
        pcSaves(listOf(pcTitle(1, "/anime/a")))
        pcSaves(items = pcItems(1, "/anime/a", 10).map { it.copy(isRead = true) })
        val id = anime.title("/anime/b")
        anime.watch(id, 1, true, 0, tick())

        for (failing in 1..8) {
            var count = 0
            runBlocking {
                runCatching {
                    MangayomiSyncer(store, listOf(anime, manga), { time }) { request ->
                        val answer = phoneSends(request)
                        // The PC stored it, but the answer never arrived.
                        if (++count == failing) error("wifi")
                        answer
                    }.sync()
                }
            }
        }
        sync()

        anime.items.getValue(anime.byUrl("/anime/a").id).all { it.progress.done } shouldBe true
        val pc = onPc()
        pc.chapters.single { it.url == "/anime/b/ep-1" }.isRead shouldBe true
        pc.chapters.groupBy { it.url }.values.count { it.size > 1 } shouldBe 0
        sync().sent shouldBe 0
    }

    @Test
    fun `novels stay on the PC`() {
        pcSaves(listOf(pcTitle(1, "/novel/a").copy(itemType = "NOVEL")))
        pcSaves(items = pcItems(1, "/novel/a"))
        sync().unmatched.shouldBeEmpty()
        anime.titles.values.shouldBeEmpty()
        store.titlesWithNews().shouldBeEmpty()
    }
}
