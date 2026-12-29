package eu.kanade.tachiyomi.data.mangayomi

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.core.content.getSystemService
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * This phone's link with Mangayomi on the PC: made once, by scanning the QR code the PC shows, and
 * used from then on whenever both are open on the same network. There is no server in between.
 */
class MangayomiLink(
    private val context: Context,
    private val store: SqlLinkStore,
    private val libraries: List<LocalLibrary>,
    private val storageManager: StorageManager,
) {
    enum class Problem { NO_WIFI, NOT_FOUND, REMOVED, REFUSED, BACKUP, OTHER }

    enum class LinkOutcome { LINKED, WRONG_CODE, REFUSED, UNREACHABLE }

    data class State(
        val linked: Boolean = false,
        val syncing: Boolean = false,
        val lastSync: Long = 0,
        val problem: Problem? = null,
        /** What the PC or the system said about [problem], for the ones no one expects. */
        val detail: String? = null,
        val unmatched: List<String> = emptyList(),
        val kept: Int = 0,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val requests =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var watching: Job? = null
    private var client: SyncPeerClient? = null
    private var lastSearch = 0L

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    init {
        scope.launch {
            _state.update { it.copy(linked = store[HOST] != null, lastSync = store[LAST_SYNC]?.toLong() ?: 0) }
        }
        // Several episodes in a row, or a skip through one, make a single sync.
        requests.debounce(15.seconds).onEach { sync() }.launchIn(scope)
    }

    /** Something was watched or read. */
    fun requestSoon() {
        requests.tryEmit(Unit)
    }

    /** While the app is on screen, the PC may be turned on or have news at any time. */
    fun onAppOpened() {
        watching?.cancel()
        watching = scope.launch {
            while (isActive) {
                sync()
                delay(5.minutes)
            }
        }
    }

    fun onAppClosed() {
        watching?.cancel()
        // The loop may have been cancelled halfway, and the last thing watched is still to be sent.
        if (state.value.linked) MangayomiSyncJob.runSoon(context)
    }

    suspend fun link(invite: PairingInvite): LinkOutcome = withContext(Dispatchers.IO) {
        mutex.withLock {
            val identity = identity()
            val candidate = SyncPeerClient(identity, invite.fingerprint)
            val name = "${Build.MANUFACTURER} ${Build.MODEL} (Aniyomi)"
            for (address in invite.addresses) {
                val status = try {
                    candidate.pair(address, invite.code, name)
                } catch (e: IOException) {
                    logcat(LogPriority.WARN, e) { "Mangayomi is not at $address" }
                    continue
                }
                if (status == 401) return@withLock LinkOutcome.WRONG_CODE
                if (status != 200) return@withLock LinkOutcome.REFUSED

                // Linking the same PC again goes on from what both already share.
                if (store[HOST] != invite.fingerprint) store.clear()
                store.transaction {
                    store[HOST] = invite.fingerprint
                    saveAddresses(listOf(address) + invite.addresses)
                }
                client = candidate
                _state.value = State(linked = true)
                MangayomiSyncJob.schedule(context)
                scope.launch { sync(manual = true) }
                return@withLock LinkOutcome.LINKED
            }
            LinkOutcome.UNREACHABLE
        }
    }

    suspend fun unlink() = withContext(Dispatchers.IO) {
        mutex.withLock {
            store.forgetEverything()
            client = null
            MangayomiSyncJob.cancel(context)
            _state.value = State()
        }
    }

    /** Only one at a time, and none when there is no link. */
    suspend fun sync(manual: Boolean = false) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (store[HOST] == null || BackupRestoreJob.isRunning(context)) return@withLock
            _state.update { it.copy(syncing = true) }
            try {
                val summary = run(manual)
                val time = System.currentTimeMillis()
                store[LAST_SYNC] = time.toString()
                _state.value = State(
                    linked = true,
                    lastSync = time,
                    unmatched = summary.unmatched,
                    kept = summary.kept,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val problem = when (e) {
                    is NoLocalNetwork -> Problem.NO_WIFI
                    is HostUnreachable -> Problem.NOT_FOUND
                    is HostRefused -> if (e.status == 403) Problem.REMOVED else Problem.REFUSED
                    is BackupFailed -> Problem.BACKUP
                    else -> Problem.OTHER
                }
                logcat(LogPriority.WARN, e) { "Sync with Mangayomi failed: $problem" }
                _state.update { it.copy(problem = problem, detail = e.message) }
            } finally {
                _state.update { it.copy(syncing = false) }
            }
        }
    }

    private suspend fun run(manual: Boolean): SyncSummary {
        val networks = localAddresses()
        if (networks.isEmpty()) throw NoLocalNetwork()
        val client = client ?: SyncPeerClient(identity(), store[HOST]!!).also { client = it }
        var address: String? = null

        return MangayomiSyncer(store, libraries) { request ->
            val body = syncJson.encodeToString(request)
            val answer = address?.let { client.sync(it, body) }
                // The first request also finds where the PC is. Until it answers nothing has changed here.
                ?: reach(client, body, networks, manual).let { (found, answer) ->
                    address = found
                    if (store[BACKED_UP] == null) {
                        backUp()
                        store[BACKED_UP] = "1"
                    }
                    answer
                }
            syncJson.decodeFromString<SyncResponse>(answer)
        }.sync()
    }

    /** The address that answers and its answer: one already known, or a new one the router gave the PC. */
    private suspend fun reach(
        client: SyncPeerClient,
        body: String,
        networks: List<String>,
        manual: Boolean,
    ): Pair<String, String> {
        val known = store[ADDRESSES].orEmpty().split(' ').filter { it.isNotEmpty() }
        var failure: IOException? = null
        for (address in known) {
            try {
                return (address to client.sync(address, body)).also { saveAddresses(listOf(address) + known) }
            } catch (e: HostRefused) {
                throw e
            } catch (e: IOException) {
                failure = e
            }
        }

        val now = System.currentTimeMillis()
        if (!manual && now - lastSearch < SEARCH_INTERVAL_MS) throw HostUnreachable(failure)
        lastSearch = now
        for (port in known.map { URI(it).port }.distinct()) {
            val hosts = networks.flatMap { own ->
                val network = own.substringBeforeLast('.')
                (1..254).map { "$network.$it" } - own
            }
            val found = client.find(hosts, port) ?: continue
            val answer = client.sync(found, body)
            saveAddresses(listOf(found) + known)
            return found to answer
        }
        throw HostUnreachable(failure)
    }

    private fun saveAddresses(addresses: List<String>) {
        store[ADDRESSES] = addresses.distinct().take(8).joinToString(" ")
    }

    /** This phone's own addresses on wifi or cable. */
    private fun localAddresses(): List<String> {
        val manager = context.getSystemService<ConnectivityManager>() ?: return emptyList()
        @Suppress("DEPRECATION")
        return manager.allNetworks
            .filter {
                val capabilities = manager.getNetworkCapabilities(it) ?: return@filter false
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                        )
            }
            .flatMap { manager.getLinkProperties(it)?.linkAddresses.orEmpty() }
            .map { it.address }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
    }

    private fun identity(): SyncIdentity {
        val key = store[KEY]
        val certificate = store[CERTIFICATE]
        if (key != null && certificate != null) {
            try {
                return SyncIdentity.restore(KeystoreBox.open(key), KeystoreBox.open(certificate))
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "The identity cannot be read: a new link is needed" }
            }
        }
        return SyncIdentity.generate().also {
            val sealedKey = KeystoreBox.seal(it.encodedKey())
            val sealedCertificate = KeystoreBox.seal(it.encodedCertificate())
            store.transaction {
                store[KEY] = sealedKey
                store[CERTIFICATE] = sealedCertificate
            }
        }
    }

    /** The library as it was before the first sync, next to the automatic backups. */
    private suspend fun backUp() {
        try {
            val date = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.ENGLISH).format(Date())
            val name = "antes_de_vincular_$date.tachibk"
            val file = storageManager.getAutomaticBackupsDirectory()?.createFile(name)
                ?: UniFile.fromFile(
                    File(context.getExternalFilesDir(null) ?: context.filesDir, name).apply {
                        createNewFile()
                    },
                )
            BackupCreator(context, isAutoBackup = false).backup(file!!.uri, BackupOptions())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw BackupFailed(e)
        }
    }

    private class NoLocalNetwork : IOException("No wifi")
    private class BackupFailed(cause: Exception) : Exception(cause.message, cause)

    private companion object {
        const val HOST = "host"
        const val ADDRESSES = "addresses"
        const val KEY = "key"
        const val CERTIFICATE = "certificate"
        const val LAST_SYNC = "last_sync"
        const val BACKED_UP = "backed_up"
        const val SEARCH_INTERVAL_MS = 10 * 60 * 1000L
    }
}
