package com.seton.app.sync

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import com.seton.app.core.SyncBackend
import com.seton.app.core.SyncConfig
import com.seton.app.core.WebDavAuth
import org.json.JSONObject

/**
 * Persists sync configuration while keeping the pairing root secret and WebDAV credentials
 * encrypted via [SecretCipher]. Never logs secrets or plaintext payloads.
 */
interface SyncConfigStore {
    fun save(config: SyncConfig)
    fun load(): SyncConfig?
    fun isPaired(): Boolean

    /** When this phone last synced with the paired mailbox. The core forgets it when it closes. */
    fun lastSyncedAt(): String?
    fun setLastSyncedAt(timestamp: String?)
    fun clear()
}

class EncryptedSyncConfigStore(
    context: Context,
    private val cipher: SecretCipher = AndroidKeyStoreSecretCipher(),
) : SyncConfigStore {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    override fun save(config: SyncConfig) {
        val secretJson = JSONObject().apply {
            put(SECRET_ROOT, config.secretB64u)
            when (val auth = config.webDavAuth) {
                WebDavAuth.None -> Unit
                is WebDavAuth.Basic -> put(SECRET_WEBDAV_PASSWORD, auth.password)
                is WebDavAuth.Bearer -> put(SECRET_WEBDAV_TOKEN, auth.token)
            }
        }
        val plaintextBytes = secretJson.toString().toByteArray(Charsets.UTF_8)
        val encryptedBytes = try {
            cipher.encrypt(plaintextBytes)
        } finally {
            plaintextBytes.fill(0)
        }
        val encryptedB64 = Base64.encodeToString(encryptedBytes, Base64.NO_WRAP)

        prefs.edit()
            .putBoolean(KEY_PAIRED, true)
            .putString(KEY_BACKEND, config.backend.name)
            .putString(KEY_SERVER_URL, config.serverUrl)
            .putString(KEY_MAILBOX_ID, config.mailboxId)
            .putInt(KEY_EPOCH, config.keyEpoch)
            .putString(
                KEY_WEBDAV_AUTH_TYPE,
                when (config.webDavAuth) {
                    WebDavAuth.None -> AUTH_NONE
                    is WebDavAuth.Basic -> AUTH_BASIC
                    is WebDavAuth.Bearer -> AUTH_BEARER
                },
            )
            .putString(
                KEY_WEBDAV_USERNAME,
                (config.webDavAuth as? WebDavAuth.Basic)?.username,
            )
            .putString(KEY_CUSTOM_ROOT_CA_PEM, config.customRootCaPem)
            .putString(KEY_SPKI_PIN_B64U, config.spkiPinB64u)
            .putBoolean(KEY_ALLOW_LOOPBACK_HTTP, config.allowInsecureLoopbackHttp)
            .putString(KEY_ENCRYPTED_SECRETS, encryptedB64)
            .commit()
    }

    override fun load(): SyncConfig? {
        if (!prefs.getBoolean(KEY_PAIRED, false)) return null
        val backendName = prefs.getString(KEY_BACKEND, null) ?: return null
        val backend = runCatching { SyncBackend.valueOf(backendName) }.getOrNull() ?: return null
        val serverUrl = prefs.getString(KEY_SERVER_URL, null) ?: return null
        val mailboxId = prefs.getString(KEY_MAILBOX_ID, null) ?: return null
        val keyEpoch = prefs.getInt(KEY_EPOCH, 1)
        val encryptedB64 = prefs.getString(KEY_ENCRYPTED_SECRETS, null) ?: return null

        val decryptedBytes = try {
            val encrypted = Base64.decode(encryptedB64, Base64.NO_WRAP)
            cipher.decrypt(encrypted)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decrypt stored sync secrets: ${e.javaClass.simpleName}")
            return null
        }

        return try {
            val secretJson = JSONObject(String(decryptedBytes, Charsets.UTF_8))
            val secretB64u = secretJson.optString(SECRET_ROOT, "")
            if (secretB64u.isEmpty()) return null

            val webDavAuth = when (prefs.getString(KEY_WEBDAV_AUTH_TYPE, AUTH_NONE)) {
                AUTH_BASIC -> {
                    val username = prefs.getString(KEY_WEBDAV_USERNAME, "").orEmpty()
                    val password = secretJson.optString(SECRET_WEBDAV_PASSWORD, "")
                    WebDavAuth.Basic(username = username, password = password)
                }
                AUTH_BEARER -> {
                    val token = secretJson.optString(SECRET_WEBDAV_TOKEN, "")
                    WebDavAuth.Bearer(token = token)
                }
                else -> WebDavAuth.None
            }

            SyncConfig(
                backend = backend,
                serverUrl = serverUrl,
                mailboxId = mailboxId,
                secretB64u = secretB64u,
                keyEpoch = keyEpoch,
                webDavAuth = webDavAuth,
                customRootCaPem = prefs.getString(KEY_CUSTOM_ROOT_CA_PEM, null),
                spkiPinB64u = prefs.getString(KEY_SPKI_PIN_B64U, null),
                allowInsecureLoopbackHttp = prefs.getBoolean(KEY_ALLOW_LOOPBACK_HTTP, false),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse stored sync configuration: ${e.javaClass.simpleName}")
            null
        } finally {
            decryptedBytes.fill(0)
        }
    }

    override fun isPaired(): Boolean = prefs.getBoolean(KEY_PAIRED, false)

    override fun lastSyncedAt(): String? = prefs.getString(KEY_LAST_SYNCED_AT, null)

    override fun setLastSyncedAt(timestamp: String?) =
        prefs.edit().putString(KEY_LAST_SYNCED_AT, timestamp).apply()

    override fun clear() {
        prefs.edit().clear().commit()
        runCatching { cipher.deleteKey() }
            .onFailure { Log.w(TAG, "Failed to delete keystore sync key: ${it.javaClass.simpleName}") }
    }

    companion object {
        const val PREFS_NAME = "seton_sync_config"
        private const val TAG = "SyncConfigStore"

        private const val KEY_PAIRED = "paired"
        private const val KEY_BACKEND = "backend"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_MAILBOX_ID = "mailbox_id"
        private const val KEY_EPOCH = "key_epoch"
        private const val KEY_WEBDAV_AUTH_TYPE = "webdav_auth_type"
        private const val KEY_WEBDAV_USERNAME = "webdav_username"
        private const val KEY_CUSTOM_ROOT_CA_PEM = "custom_root_ca_pem"
        private const val KEY_SPKI_PIN_B64U = "spki_pin_b64u"
        private const val KEY_ALLOW_LOOPBACK_HTTP = "allow_loopback_http"
        private const val KEY_LAST_SYNCED_AT = "last_synced_at"
        internal const val KEY_ENCRYPTED_SECRETS = "encrypted_secrets"

        private const val AUTH_NONE = "none"
        private const val AUTH_BASIC = "basic"
        private const val AUTH_BEARER = "bearer"

        private const val SECRET_ROOT = "secret_b64u"
        private const val SECRET_WEBDAV_PASSWORD = "webdav_password"
        private const val SECRET_WEBDAV_TOKEN = "webdav_token"
    }
}
