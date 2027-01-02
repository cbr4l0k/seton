package com.seton.app.sync

import com.seton.app.core.ParsedPairingPayload
import com.seton.app.core.SyncBackend
import com.seton.app.core.SyncConfig
import com.seton.app.core.WebDavAuth
import java.net.URI
import java.net.URISyntaxException

/** How a WebDAV server is signed in to. A Seton relay needs none: its key comes from the sync key. */
enum class SignIn { Password, Token, None }

enum class PairingField { Server, Mailbox, SyncKey, KeyEpoch, Username, Secret, Certificate, Pin }

enum class PairingProblem {
    Missing,
    /** A plain `http://` address. */
    NotHttps,
    Invalid,
}

/**
 * The server details being entered or confirmed.
 *
 * They come from a pairing code, which the computer shows as a QR code and as text to copy.
 * Both are the same URI, defined in `docs/sync-mailbox-spec.md` §5.1 and read by seton-core:
 *
 * ```text
 * seton-sync://v1?b=<relay|webdav>&u=<https URL>&m=<mailbox ID>&s=<sync key>&e=<key epoch>[&fp=<SPKI pin>]
 * ```
 *
 * `m` is 32 lowercase hex characters. `s` and `fp` are 32 bytes in base64url without padding.
 * Values are percent-encoded, and a code with a missing, repeated or unknown field is refused.
 * It never has a WebDAV password (§5.2), so that is always entered here.
 *
 * Holds secrets, so never put it in saved instance state.
 */
data class PairingForm(
    val backend: SyncBackend = SyncBackend.Relay,
    val server: String = "",
    val mailboxId: String = "",
    val syncKey: String = "",
    val keyEpoch: String = "1",
    val signIn: SignIn = SignIn.Password,
    val username: String = "",
    /** The WebDAV password or token. */
    val secret: String = "",
    val certificate: String = "",
    val pin: String = "",
    /** From a code: the server is shown to be confirmed, and can't be edited. */
    val scanned: Boolean = false,
    /** The pairing being changed, or null for a new one. */
    val saved: SyncConfig? = null,
) {
    /** A saved password stays valid only for the server it was entered for. */
    val keepsSecret: Boolean
        get() = secret.isEmpty() && savedSecret() != null

    /** True once a changed address has dropped the trust that was set up for the old one (§6.2). */
    val trustDropped: Boolean
        get() = saved != null && !sameServer() && certificate.isEmpty() && pin.isEmpty() &&
            (saved.customRootCaPem != null || saved.spkiPinB64u != null)

    fun withServer(value: String): PairingForm {
        val next = copy(server = value)
        if (saved == null) return next
        val certificate = saved.customRootCaPem.orEmpty()
        val pin = saved.spkiPinB64u.orEmpty()
        return if (next.sameServer()) {
            next.copy(
                certificate = next.certificate.ifEmpty { certificate },
                pin = next.pin.ifEmpty { pin },
            )
        } else {
            next.copy(
                certificate = next.certificate.takeUnless { it == certificate }.orEmpty(),
                pin = next.pin.takeUnless { it == pin }.orEmpty(),
            )
        }
    }

    fun problems(): Map<PairingField, PairingProblem> = buildMap {
        serverProblem()?.let { put(PairingField.Server, it) }
        check(PairingField.Mailbox, mailboxId) { normalMailbox().matches(MAILBOX) }
        check(PairingField.SyncKey, syncKey) { decodeKey(syncKey.trim()) != null }
        check(PairingField.KeyEpoch, keyEpoch) { (keyEpoch.trim().toIntOrNull() ?: 0) > 0 }
        if (backend == SyncBackend.WebDav && signIn != SignIn.None) {
            if (signIn == SignIn.Password) check(PairingField.Username, username) { true }
            if (!keepsSecret) check(PairingField.Secret, secret) { true }
        }
        if (certificate.isNotBlank() && PrivateCa.parse(certificate.toByteArray()) == null) {
            put(PairingField.Certificate, PairingProblem.Invalid)
        }
        if (pin.isNotBlank() && normalizeSpkiPin(pin) == null) put(PairingField.Pin, PairingProblem.Invalid)
    }

    /** Only once [problems] is empty. */
    fun toConfig() = SyncConfig(
        backend = backend,
        serverUrl = normalServer(),
        mailboxId = normalMailbox(),
        secretB64u = syncKey.trim(),
        keyEpoch = keyEpoch.trim().toInt(),
        webDavAuth = when {
            backend != SyncBackend.WebDav -> WebDavAuth.None
            signIn == SignIn.Password -> WebDavAuth.Basic(username.trim(), secret.ifEmpty { savedSecret().orEmpty() })
            signIn == SignIn.Token -> WebDavAuth.Bearer(secret.trim().ifEmpty { savedSecret().orEmpty() })
            else -> WebDavAuth.None
        },
        customRootCaPem = PrivateCa.parse(certificate.toByteArray())?.pem,
        spkiPinB64u = normalizeSpkiPin(pin),
    )

    override fun toString() = "PairingForm(backend=$backend, scanned=$scanned, editing=${saved != null})"

    private fun MutableMap<PairingField, PairingProblem>.check(
        field: PairingField,
        value: String,
        valid: () -> Boolean,
    ) {
        if (value.isBlank()) put(field, PairingProblem.Missing) else if (!valid()) put(field, PairingProblem.Invalid)
    }

    private fun savedSecret(): String? = when (val auth = saved?.webDavAuth?.takeIf { sameServer() }) {
        is WebDavAuth.Basic -> auth.password.takeIf { signIn == SignIn.Password }
        is WebDavAuth.Bearer -> auth.token.takeIf { signIn == SignIn.Token }
        else -> null
    }

    private fun sameServer() = saved != null && saved.backend == backend &&
        normalServer().trimEnd('/') == saved.serverUrl.trimEnd('/')

    /** Adds the `https://` that people leave out. */
    private fun normalServer(): String = server.trim().let {
        if (it.isEmpty() || "://" in it) it else "https://$it"
    }

    /** As people copy it: capitals, spaces and dashes don't matter. */
    private fun normalMailbox() = mailboxId.filterNot { it.isWhitespace() || it == '-' }.lowercase()

    private fun serverProblem(): PairingProblem? {
        if (server.isBlank()) return PairingProblem.Missing
        val uri = try {
            URI(normalServer())
        } catch (_: URISyntaxException) {
            return PairingProblem.Invalid
        }
        return when {
            uri.scheme.equals("http", ignoreCase = true) -> PairingProblem.NotHttps
            !uri.scheme.equals("https", ignoreCase = true) || uri.rawAuthority.isNullOrEmpty() -> PairingProblem.Invalid
            '@' in uri.rawAuthority || uri.rawQuery != null || uri.rawFragment != null -> PairingProblem.Invalid
            else -> null
        }
    }

    companion object {
        private val MAILBOX = Regex("[0-9a-f]{32}")

        fun from(code: ParsedPairingPayload) = PairingForm(
            backend = code.backend,
            server = code.serverUrl,
            mailboxId = code.mailboxId,
            syncKey = code.secretB64u,
            keyEpoch = code.keyEpoch.toString(),
            pin = code.spkiPinB64u.orEmpty(),
            scanned = true,
        )

        /** To change the server of a paired phone. Its password isn't shown, only kept. */
        fun from(saved: SyncConfig) = PairingForm(
            backend = saved.backend,
            server = saved.serverUrl,
            mailboxId = saved.mailboxId,
            syncKey = saved.secretB64u,
            keyEpoch = saved.keyEpoch.toString(),
            signIn = when (saved.webDavAuth) {
                is WebDavAuth.Basic -> SignIn.Password
                is WebDavAuth.Bearer -> SignIn.Token
                WebDavAuth.None -> if (saved.backend == SyncBackend.WebDav) SignIn.None else SignIn.Password
            },
            username = (saved.webDavAuth as? WebDavAuth.Basic)?.username.orEmpty(),
            certificate = saved.customRootCaPem.orEmpty(),
            pin = saved.spkiPinB64u.orEmpty(),
            saved = saved,
        )
    }
}
