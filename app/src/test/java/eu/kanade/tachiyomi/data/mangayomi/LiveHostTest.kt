package eu.kanade.tachiyomi.data.mangayomi

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * The same scenarios against Mangayomi's own sync engine, over its own TLS. Needs its sync server:
 * `MANGAYOMI_SYNC_SERVER` is the command that runs it, its parts separated by `|`.
 */
@EnabledIfEnvironmentVariable(named = "MANGAYOMI_SYNC_SERVER", matches = ".+")
class LiveHostTest : MangayomiSyncerTest() {
    private val command = System.getenv("MANGAYOMI_SYNC_SERVER").orEmpty().split('|')
    private val data: File = Files.createTempDirectory("mangayomi-sync").toFile()
    private val port = ServerSocket(0).use { it.localPort }
    private val adminPort = ServerSocket(0).use { it.localPort }
    private val processes = mutableListOf<Process>()
    private lateinit var phone: SyncPeerClient
    private lateinit var pc: SyncPeerClient
    private lateinit var fingerprint: String
    private val address = "https://127.0.0.1:$port"
    private val start = System.currentTimeMillis()

    private fun run(vararg arguments: String): Process =
        ProcessBuilder(command + arguments + listOf("--data-dir", data.path)).redirectErrorStream(true).start()
            .also(processes::add)

    /** Opens the pairing on the server and gives the invite it shows as a QR code. */
    private fun invite(): PairingInvite {
        val process = run("pair", "--yes")
        val link = process.inputStream.bufferedReader().lineSequence()
            .firstNotNullOf { Regex("mangayomi-sync://\\S+").find(it)?.value }
        Thread { runCatching { process.inputStream.readBytes() } }.apply { isDaemon = true }.start()
        return PairingInvite.parse(link)!!
    }

    private suspend fun link(name: String): SyncPeerClient {
        val invite = invite()
        fingerprint = invite.fingerprint
        val identity = SyncIdentity.generate()
        // Kept between runs of the app.
        val restored = SyncIdentity.restore(identity.encodedKey(), identity.encodedCertificate())
        restored.fingerprint shouldBe identity.fingerprint
        return SyncPeerClient(restored, invite.fingerprint).also { it.pair(address, invite.code, name) shouldBe 200 }
    }

    @BeforeEach
    fun startServer() = runBlocking<Unit> {
        val server = run("serve", "--port", "$port", "--admin-port", "$adminPort")
        val output = server.inputStream.bufferedReader()
        val deadline = System.currentTimeMillis() + 30_000
        while (!isListening()) check(System.currentTimeMillis() < deadline) { "the server did not start" }
        Thread { runCatching { output.readText() } }.apply { isDaemon = true }.start()
        phone = link("Teléfono de prueba")
        pc = link("PC")
    }

    private fun isListening(): Boolean {
        Thread.sleep(100)
        return listOf(port, adminPort).all { runCatching { java.net.Socket("127.0.0.1", it).close() }.isSuccess }
    }

    @AfterEach
    fun stopServer() {
        processes.forEach { it.destroyForcibly().waitFor(10, TimeUnit.SECONDS) }
        data.deleteRecursively()
    }

    override fun startTime() = start

    private suspend fun SyncPeerClient.send(request: SyncRequest): SyncResponse =
        syncJson.decodeFromString(sync(address, syncJson.encodeToString(request)))

    override suspend fun phoneSends(request: SyncRequest) = phone.send(request)
    override suspend fun pcSends(request: SyncRequest) = pc.send(request)
    override fun pcDeletes(titleId: Long) = runBlocking<Unit> {
        pc.sync(address, """{"since":0,"deleted":{"manga":[$titleId]}}""")
    }

    @Test
    fun `finds the PC at another address and no other`() = runBlocking<Unit> {
        phone.find(listOf("127.0.0.9", "127.0.0.1"), port) shouldNotBe null
        SyncPeerClient(SyncIdentity.generate(), "0".repeat(64)).find(listOf("127.0.0.1"), port) shouldBe null
        phone.find(listOf("127.0.0.1"), adminPort) shouldBe null
    }

    @Test
    fun `an unlinked device and an impostor get nothing`() = runBlocking<Unit> {
        val stranger = SyncPeerClient(SyncIdentity.generate(), fingerprint)
        assertThrows<java.io.IOException> { runBlocking { stranger.sync(address, """{"since":0}""") } }
        val deceived = SyncPeerClient(SyncIdentity.generate(), "0".repeat(64))
        assertThrows<java.io.IOException> { runBlocking { deceived.pair(address, "AAAA-AAAA-AAAA", "x") } }
    }

    @Test
    fun `a wrong code is told apart`() = runBlocking<Unit> {
        val invite = invite()
        val client = SyncPeerClient(SyncIdentity.generate(), invite.fingerprint)
        client.pair(address, "AAAA-AAAA-AAAA", "x") shouldBe 401
        client.pair(address, invite.code, "x") shouldBe 200
    }

    /** As a library of years: several requests and several pages each way. */
    @Test
    fun `a large library arrives whole`() = runBlocking<Unit> {
        val library = FakeLibrary(MediaKind.ANIME)
        repeat(120) { library.title("/anime/big-$it", episodes = 60) }
        val other = FakeLibrary(MediaKind.ANIME)
        val time = { System.currentTimeMillis() }
        MangayomiSyncer(MemoryLinkStore(), listOf(library), time) { phone.send(it) }.sync().sent shouldBe 7320

        MangayomiSyncer(MemoryLinkStore(), listOf(other), time) { pc.send(it) }.sync()

        other.titles.values shouldHaveSize 120
        other.items.values.sumOf { it.size } shouldBe 7200
    }

    @Test
    fun `two devices sync at once`() = runBlocking<Unit> {
        val libraries = List(2) { n -> FakeLibrary(MediaKind.ANIME).apply { repeat(20) { title("/anime/$n-$it") } } }
        listOf(phone, pc).zip(libraries).map { (client, library) ->
            async(Dispatchers.IO) {
                val store = MemoryLinkStore()
                repeat(3) {
                    MangayomiSyncer(store, listOf(library)) { request -> client.send(request) }.sync()
                }
            }
        }.forEach { it.await() }
        val store = MemoryLinkStore()
        val third = FakeLibrary(MediaKind.ANIME)
        MangayomiSyncer(store, listOf(third)) { phone.send(it) }.sync()
        third.titles.values shouldHaveSize 40
    }
}
