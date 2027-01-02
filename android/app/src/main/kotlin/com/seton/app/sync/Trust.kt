package com.seton.app.sync

import java.io.ByteArrayInputStream
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Base64

/** A private certificate authority, read from a file or pasted text. */
data class PrivateCa(
    /** Only the certificates, in PEM. Anything else in the file, such as a private key, is left out. */
    val pem: String,
    val name: String,
    val expires: Instant,
) {
    companion object {
        /** The certificates in [bytes], PEM or DER. Null if there are none or one is damaged. */
        fun parse(bytes: ByteArray): PrivateCa? {
            val blocks = PEM_BLOCK.findAll(bytes.toString(Charsets.ISO_8859_1)).map { it.groupValues[1] }.toList()
            return try {
                val ders = if (blocks.isEmpty()) listOf(bytes) else blocks.map(Base64.getMimeDecoder()::decode)
                val factory = CertificateFactory.getInstance("X.509")
                val certificates = ders.map {
                    factory.generateCertificate(ByteArrayInputStream(it)) as? X509Certificate ?: return null
                }
                PrivateCa(
                    pem = certificates.joinToString("") { it.toPem() },
                    name = certificates.first().displayName(),
                    expires = certificates.minOf { it.notAfter }.toInstant(),
                )
            } catch (_: CertificateException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private val PEM_BLOCK =
            Regex("-----BEGIN CERTIFICATE-----([^-]+)-----END CERTIFICATE-----")

        private fun X509Certificate.toPem(): String {
            val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(encoded)
            return "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n"
        }

        private fun X509Certificate.displayName(): String {
            val subject = subjectX500Principal.name
            return Regex("(?:^|,)CN=((?:\\\\.|[^,\\\\])+)").find(subject)?.groupValues?.get(1)
                ?.replace(Regex("\\\\(.)"), "$1")
                ?: subject
        }
    }
}

/**
 * The SHA-256 of a server's public key as the 43 characters seton-core expects. Takes what
 * tools print: base64 or base64url, with or without `sha256/`, or hex with or without colons.
 * Null if [raw] is none of these.
 */
fun normalizeSpkiPin(raw: String): String? {
    val text = raw.filterNot(Char::isWhitespace).replace(Regex("^sha256[/:]+", RegexOption.IGNORE_CASE), "")
    val hex = text.replace(":", "")
    val bytes = if (hex.length == 64 && hex.all { it.digitToIntOrNull(16) != null }) {
        ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    } else {
        decodeKey(text.trimEnd('=').replace('+', '-').replace('/', '_')) ?: return null
    }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/** The 32 bytes of an unpadded base64url [text], or null. */
internal fun decodeKey(text: String): ByteArray? = try {
    Base64.getUrlDecoder().decode(text).takeIf { it.size == 32 && text.length == 43 }
} catch (_: IllegalArgumentException) {
    null
}
