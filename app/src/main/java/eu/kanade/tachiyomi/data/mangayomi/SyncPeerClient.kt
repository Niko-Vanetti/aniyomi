package eu.kanade.tachiyomi.data.mangayomi

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.TlsVersion
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Duration
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resumeWithException

/** No known address answered as the PC this device is linked with. */
class HostUnreachable(cause: Throwable?) : IOException("Mangayomi did not answer", cause)

/** Mangayomi answered [status]: 403 when this device is no longer linked. */
class HostRefused(val status: Int, val reason: String) : IOException("HTTP $status $reason")

/**
 * The connection to Mangayomi: TLS 1.3 where each side shows its own certificate, and the only
 * host accepted is the one whose certificate has [hostFingerprint].
 */
class SyncPeerClient(identity: SyncIdentity, private val hostFingerprint: String) {

    private val trustManager = PinnedHost(hostFingerprint)

    private val sslContext = SSLContext.getInstance("TLSv1.3").apply {
        init(arrayOf(OwnCertificate(identity)), arrayOf(trustManager), SecureRandom())
    }

    private val client = OkHttpClient.Builder()
        .sslSocketFactory(sslContext.socketFactory, trustManager)
        // Hosts are reached by address: the pinned certificate is what identifies them.
        .hostnameVerifier { _, session ->
            (session.peerCertificates.firstOrNull() as? X509Certificate)
                ?.let(SyncIdentity::fingerprintOf) == hostFingerprint
        }
        .connectionSpecs(
            listOf(ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS).tlsVersions(TlsVersion.TLS_1_3).build()),
        )
        .protocols(listOf(Protocol.HTTP_1_1))
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        // A pairing code works once: never send it twice.
        .retryOnConnectionFailure(false)
        .connectTimeout(Duration.ofSeconds(5))
        .writeTimeout(Duration.ofSeconds(60))
        // The person at the PC has two minutes to accept the device.
        .readTimeout(Duration.ofSeconds(135))
        .build()

    /** The status of the answer: 200 linked, 401 wrong code, 403 turned down or expired. */
    suspend fun pair(address: String, code: String, deviceName: String): Int =
        post("$address/pair", deviceName.clipBytes(200).toRequestBody(), "x-pairing-code" to code).first

    suspend fun sync(address: String, body: String): String {
        val (status, answer) = post("$address/api/sync/v1", body.toRequestBody(JSON))
        if (status != 200) throw HostRefused(status, answer.take(300))
        return answer
    }

    private suspend fun post(url: String, body: RequestBody, header: Pair<String, String>? = null): Pair<Int, String> {
        val request = Request.Builder().url(url).post(body)
            .apply { header?.let { (name, value) -> header(name, value) } }
            .build()
        val call = client.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

                    override fun onResponse(call: Call, response: Response) {
                        val answer = runCatching { response.use { it.code to it.body.string() } }
                        continuation.resumeWith(answer)
                    }
                },
            )
        }
    }

    /** Whether the PC this device is linked with is the one listening at [host]:[port]. */
    private fun isHost(host: String, port: Int): Boolean = try {
        Socket(Proxy.NO_PROXY).use { plain ->
            plain.connect(InetSocketAddress(host, port), PROBE_TIMEOUT_MS)
            plain.soTimeout = HANDSHAKE_TIMEOUT_MS
            (sslContext.socketFactory.createSocket(plain, host, port, true) as SSLSocket).use {
                it.enabledProtocols = arrayOf("TLSv1.3")
                it.startHandshake()
            }
        }
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Looks for the PC among [hosts], for when the router gave it another address. A stranger at
     * any of them fails the handshake and never sees a request.
     */
    suspend fun find(hosts: List<String>, port: Int): String? = coroutineScope {
        val slots = Semaphore(PROBES_AT_ONCE)
        hosts.map { host -> probe(slots, host, port) }.awaitAll().firstNotNullOfOrNull { it }
    }

    private fun CoroutineScope.probe(slots: Semaphore, host: String, port: Int) = async {
        slots.withPermit {
            val found = runInterruptible(Dispatchers.IO) { isHost(host, port) }
            "https://$host:$port".takeIf { found }
        }
    }

    private class PinnedHost(private val expected: String) : X509TrustManager {
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
            if (chain.isEmpty() || SyncIdentity.fingerprintOf(chain[0]) != expected) {
                throw CertificateException("Not the Mangayomi this device is linked with")
            }
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) =
            throw CertificateException("Not a server")

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private class OwnCertificate(private val identity: SyncIdentity) : X509ExtendedKeyManager() {
        override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
            ALIAS

        override fun chooseEngineClientAlias(
            types: Array<out String>?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ) = ALIAS

        override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun getCertificateChain(alias: String?) = arrayOf(identity.certificate)
        override fun getPrivateKey(alias: String?): PrivateKey = identity.privateKey
        override fun getServerAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    }

    private companion object {
        const val ALIAS = "device"
        const val PROBE_TIMEOUT_MS = 700
        const val HANDSHAKE_TIMEOUT_MS = 4000
        const val PROBES_AT_ONCE = 48
        val JSON = "application/json".toMediaType()
    }
}

/** Cut to [max] UTF-8 bytes, never in the middle of a character. */
internal fun String.clipBytes(max: Int): String {
    var end = length
    while (substring(0, end).toByteArray().size > max) {
        end--
        if (end > 0 && this[end - 1].isHighSurrogate()) end--
    }
    return substring(0, end)
}
