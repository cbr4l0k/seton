package com.seton.app.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.core.ParsedPairingPayload
import com.seton.app.core.SyncBackend
import com.seton.app.core.SyncConfig
import com.seton.app.core.WebDavAuth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncConfigStoreTest {
    private lateinit var context: Context
    private lateinit var cipher: InMemoryAesGcmSecretCipher
    private lateinit var store: EncryptedSyncConfigStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(EncryptedSyncConfigStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        cipher = InMemoryAesGcmSecretCipher()
        store = EncryptedSyncConfigStore(context, cipher)
    }

    @Test
    fun roundTripsRelayConfigAndNeverStoresPlaintextSecrets() {
        assertFalse(store.isPaired())
        assertNull(store.load())

        val secret = "super_secret_pairing_key_material_012345678"
        val config = SyncConfig(
            backend = SyncBackend.Relay,
            serverUrl = "https://relay.example.com",
            mailboxId = "0123456789abcdef0123456789abcdef",
            secretB64u = secret,
            keyEpoch = 2,
            spkiPinB64u = "QkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkI",
            customRootCaPem = "-----BEGIN CERTIFICATE-----\nTEST\n-----END CERTIFICATE-----",
        )

        store.save(config)
        assertTrue(store.isPaired())
        assertTrue(cipher.hasKey)
        assertEquals(config, store.load())

        // Verify raw SharedPreferences values contain zero plaintext secret material.
        val rawPrefs = context
            .getSharedPreferences(EncryptedSyncConfigStore.PREFS_NAME, Context.MODE_PRIVATE)
            .all
            .values
            .joinToString("\n") { it.toString() }
        assertFalse("Plaintext pairing secret leaked into SharedPreferences", rawPrefs.contains(secret))
    }

    @Test
    fun roundTripsWebDavCredentialsAndUnpairWipesSecretsAndKey() {
        val secret = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        val password = "nextcloud-app-password-xyz"
        val config = SyncConfig(
            backend = SyncBackend.WebDav,
            serverUrl = "https://cloud.example.com/remote.php/dav",
            mailboxId = "fedcba9876543210fedcba9876543210",
            secretB64u = secret,
            keyEpoch = 1,
            webDavAuth = WebDavAuth.Basic("alice", password),
        )

        store.save(config)
        assertEquals(config, store.load())

        val prefs = context.getSharedPreferences(EncryptedSyncConfigStore.PREFS_NAME, Context.MODE_PRIVATE)
        val rawBlob = prefs.getString(EncryptedSyncConfigStore.KEY_ENCRYPTED_SECRETS, null)
        assertNotNull(rawBlob)
        assertFalse(rawBlob!!.contains(secret))
        assertFalse(rawBlob.contains(password))

        // Unpair wipes both SharedPreferences and the Keystore key.
        store.clear()
        assertFalse(store.isPaired())
        assertNull(store.load())
        assertFalse(cipher.hasKey)
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun tamperedCiphertextFailsClosed() {
        val config = SyncConfig(
            backend = SyncBackend.WebDav,
            serverUrl = "https://cloud.example.com/dav",
            mailboxId = "0123456789abcdef0123456789abcdef",
            secretB64u = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            webDavAuth = WebDavAuth.Bearer("secret-bearer-token"),
        )
        store.save(config)
        assertEquals(config, store.load())

        val prefs = context.getSharedPreferences(EncryptedSyncConfigStore.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(EncryptedSyncConfigStore.KEY_ENCRYPTED_SECRETS, "AAAA").commit()
        assertNull("Corrupted ciphertext must fail closed", store.load())
    }

    @Test
    fun toStringRedactsSecrets() {
        val secret = "TOP_SECRET_ROOT_KEY_12345678901234567890123"
        val password = "TOP_SECRET_PASSWORD"
        val token = "TOP_SECRET_BEARER"

        val basicConfig = SyncConfig(
            backend = SyncBackend.WebDav,
            serverUrl = "https://dav.example.com",
            mailboxId = "0123456789abcdef0123456789abcdef",
            secretB64u = secret,
            webDavAuth = WebDavAuth.Basic("alice", password),
        )
        assertFalse(basicConfig.toString().contains(secret))
        assertFalse(basicConfig.toString().contains(password))

        val bearerAuth = WebDavAuth.Bearer(token)
        assertFalse(bearerAuth.toString().contains(token))

        val parsed = ParsedPairingPayload(
            backend = SyncBackend.Relay,
            serverUrl = "https://relay.example.com",
            mailboxId = "0123456789abcdef0123456789abcdef",
            secretB64u = secret,
            keyEpoch = 1,
        )
        assertFalse(parsed.toString().contains(secret))
    }
}
