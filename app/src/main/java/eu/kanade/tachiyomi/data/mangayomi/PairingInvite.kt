package eu.kanade.tachiyomi.data.mangayomi

import java.net.URI
import java.net.URLDecoder

/**
 * What Mangayomi shows as a QR code: where to reach it, the SHA-256 of its certificate and a
 * code that works once. The format is `PairingInvite` in Mangayomi's `packages/mangayomi_sync`.
 */
data class PairingInvite(
    val addresses: List<String>,
    val fingerprint: String,
    val code: String,
) {
    companion object {
        private val FINGERPRINT = Regex("^[0-9A-F]{64}$")

        fun parse(link: String): PairingInvite? {
            val uri = runCatching { URI(link.trim()) }.getOrNull() ?: return null
            if (uri.scheme != "mangayomi-sync" || uri.host != "pair") return null
            val params = uri.rawQuery.orEmpty().split('&')
                .filter { '=' in it }
                .groupBy({ it.substringBefore('=') }, { URLDecoder.decode(it.substringAfter('='), "UTF-8") })

            val addresses = params["u"].orEmpty().filter(::isHostAddress).map { it.trimEnd('/') }
            val fingerprint = params["f"]?.firstOrNull()?.uppercase() ?: return null
            val code = params["c"]?.firstOrNull() ?: return null
            if (addresses.isEmpty() || !FINGERPRINT.matches(fingerprint) || code.length < 6) return null
            return PairingInvite(addresses, fingerprint, code)
        }

        private fun isHostAddress(address: String): Boolean {
            val uri = runCatching { URI(address) }.getOrNull() ?: return false
            return uri.scheme == "https" &&
                !uri.host.isNullOrEmpty() &&
                uri.port > 0 &&
                uri.path.orEmpty() in setOf("", "/") &&
                uri.query == null &&
                uri.userInfo == null
        }
    }
}
