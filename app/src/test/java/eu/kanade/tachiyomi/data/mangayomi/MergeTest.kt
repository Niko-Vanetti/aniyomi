package eu.kanade.tachiyomi.data.mangayomi

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class MergeTest {
    @Test
    fun `addresses are recognised with or without domain`() {
        val key = addressKey("/ver/avatar-10")
        addressKey("https://latanime.org/ver/avatar-10/") shouldBe key
        addressKey("ver/avatar-10") shouldBe key
        addressKey("https://a.b/x?id=1") shouldBe "x?id=1"
        addressKey("/ver/ni%C3%B1o") shouldBe addressKey("/ver/niño")
        addressKey("https://a.b") shouldBe ""
    }

    @Test
    fun `sources go by name and language`() {
        val matcher = SourceMatcher(
            listOf(
                LocalSource(1, "MangaDex", "en"),
                LocalSource(2, "MangaDex", "es"),
                LocalSource(3, "Latanime", "es"),
            ),
        )
        matcher.find("LatAnime", "es")?.id shouldBe 3
        matcher.find("MangaDex", "es-419")?.id shouldBe 2
        matcher.find("MangaDex", "fr") shouldBe null
        matcher.find("Latanime", "en") shouldBe null
        matcher.find(null, "es") shouldBe null
    }

    @Test
    fun `positions keep their meaning in each app`() {
        val item = WireItem(1, 1, lastPageRead = "7", updatedAt = 0)
        item.progress(MediaKind.MANGA) shouldBe Progress(false, 6)
        item.progress(MediaKind.ANIME) shouldBe Progress(false, 0)
        item.copy(lastPageRead = "").progress(MediaKind.MANGA) shouldBe Progress(false, 0)
        item.copy(lastPageRead = "0.5").progress(MediaKind.MANGA) shouldBe Progress(false, 0)
        for (kind in MediaKind.entries) {
            for (progress in listOf(Progress(true, 0), Progress(false, 0), Progress(false, 5000))) {
                item.withProgress(kind, progress).progress(kind) shouldBe progress
            }
        }
    }

    @Test
    fun `an invite is read as Mangayomi writes it`() {
        val print = "AB".repeat(32)
        val invite = PairingInvite.parse(
            "mangayomi-sync://pair?u=https%3A%2F%2F192.168.1.20%3A53319&u=https://100.64.1.2:53319&f=$print&c=K7Q2-M9XD-4TPA",
        )
        invite shouldBe PairingInvite(
            listOf("https://192.168.1.20:53319", "https://100.64.1.2:53319"),
            print,
            "K7Q2-M9XD-4TPA",
        )
        PairingInvite.parse("mangayomi-sync://pair?u=http://192.168.1.20:1&f=$print&c=K7Q2-M9XD-4TPA") shouldBe null
        PairingInvite.parse("mangayomi-sync://pair?u=https://a:1/x&f=$print&c=K7Q2-M9XD-4TPA") shouldBe null
        PairingInvite.parse("https://example.org") shouldBe null
        PairingInvite.parse("una cosa cualquiera") shouldBe null
    }

    @Test
    fun `long texts are cut without breaking characters`() {
        "añ😀".clipBytes(6) shouldBe "añ"
        "abc".clipBytes(6) shouldBe "abc"
        WireLimits.fit(WireItem(1, 1, name = "x".repeat(499) + "😀", updatedAt = 0)).name!!.length shouldBe 499
    }
}
