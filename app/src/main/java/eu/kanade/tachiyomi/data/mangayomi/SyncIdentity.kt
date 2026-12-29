package eu.kanade.tachiyomi.data.mangayomi

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec

/**
 * The key and self-signed certificate this device shows to Mangayomi, which knows a device by the
 * fingerprint of its certificate. There is no certificate authority between them.
 */
class SyncIdentity(val privateKey: PrivateKey, val certificate: X509Certificate) {

    val fingerprint: String get() = fingerprintOf(certificate)

    fun encodedKey(): ByteArray = privateKey.encoded

    fun encodedCertificate(): ByteArray = certificate.encoded

    companion object {
        fun generate(): SyncIdentity {
            val pair = KeyPairGenerator.getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1"), SecureRandom()) }
                .generateKeyPair()

            // The platform has no public API to make a certificate from a key held by the app.
            val algorithm = der(0x30, oid(0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02)) // ecdsa-with-SHA256
            val commonName = der(0x30, oid(0x55, 0x04, 0x03), der(0x0C, "Aniyomi device".toByteArray()))
            val name = der(0x30, der(0x31, commonName))
            val validity = der(
                0x30,
                der(0x17, "240101000000Z".toByteArray()),
                der(0x18, "40960101000000Z".toByteArray()),
            )
            val serial = BigInteger(127, SecureRandom()).setBit(126).toByteArray()
            val body = der(
                0x30,
                der(0xA0, der(0x02, byteArrayOf(2))), // v3
                der(0x02, serial),
                algorithm,
                name,
                validity,
                name,
                pair.public.encoded,
            )
            val signature = Signature.getInstance("SHA256withECDSA").run {
                initSign(pair.private)
                update(body)
                sign()
            }
            return SyncIdentity(pair.private, parse(der(0x30, body, algorithm, der(0x03, byteArrayOf(0), signature))))
        }

        fun restore(key: ByteArray, certificate: ByteArray) = SyncIdentity(
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(key)),
            parse(certificate),
        )

        /** SHA-256 of the certificate in DER form, uppercase hex. */
        fun fingerprintOf(certificate: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
                .joinToString("") { "%02X".format(it) }

        private fun parse(der: ByteArray) = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate

        private fun oid(vararg bytes: Int) = der(0x06, ByteArray(bytes.size) { bytes[it].toByte() })

        private fun der(tag: Int, vararg parts: ByteArray): ByteArray {
            val length = parts.sumOf { it.size }
            return ByteArrayOutputStream().apply {
                write(tag)
                if (length < 0x80) {
                    write(length)
                } else {
                    val size = BigInteger.valueOf(length.toLong()).toByteArray().dropWhile { it == 0.toByte() }
                    write(0x80 or size.size)
                    write(size.toByteArray())
                }
                parts.forEach(::write)
            }.toByteArray()
        }
    }
}
