package com.seton.app.sync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts and decrypts local sync secret material (pairing secret and WebDAV credentials).
 *
 * Production uses [AndroidKeyStoreSecretCipher]; Robolectric unit tests inject
 * [InMemoryAesGcmSecretCipher] because Robolectric does not provide an AndroidKeyStore provider.
 */
interface SecretCipher {
    fun encrypt(plaintext: ByteArray): ByteArray
    fun decrypt(ciphertext: ByteArray): ByteArray
    fun deleteKey()
}

/**
 * AES-256-GCM cipher backed by a non-exportable key in `AndroidKeyStore`.
 * Wire format: `[version=1 (1 byte)][ivLen (1 byte)][iv][ciphertext + 16-byte GCM tag]`.
 */
class AndroidKeyStoreSecretCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : SecretCipher {

    override fun encrypt(plaintext: ByteArray): ByteArray {
        val key = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv.size in 1..255) { "Unexpected GCM IV length: ${iv.size}" }
        val encrypted = cipher.doFinal(plaintext)
        return packEnvelope(iv, encrypted)
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray {
        val (iv, encrypted) = unpackEnvelope(ciphertext)
        val key = loadExistingKey()
            ?: throw GeneralSecurityException("Keystore sync key missing")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(encrypted)
    }

    override fun deleteKey() {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(keyAlias)) {
            keyStore.deleteEntry(keyAlias)
        }
    }

    private fun loadExistingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return keyStore.getKey(keyAlias, null) as? SecretKey
    }

    private fun getOrCreateKey(): SecretKey {
        loadExistingKey()?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "seton_sync_secrets_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS = 256
        private const val GCM_TAG_BITS = 128
        private const val ENVELOPE_VERSION: Byte = 1

        internal fun packEnvelope(iv: ByteArray, encrypted: ByteArray): ByteArray {
            val out = ByteArray(2 + iv.size + encrypted.size)
            out[0] = ENVELOPE_VERSION
            out[1] = iv.size.toByte()
            System.arraycopy(iv, 0, out, 2, iv.size)
            System.arraycopy(encrypted, 0, out, 2 + iv.size, encrypted.size)
            return out
        }

        internal fun unpackEnvelope(data: ByteArray): Pair<ByteArray, ByteArray> {
            if (data.size < 3 || data[0] != ENVELOPE_VERSION) {
                throw GeneralSecurityException("Invalid encrypted secret envelope")
            }
            val ivLen = data[1].toInt() and 0xFF
            if (ivLen == 0 || data.size <= 2 + ivLen) {
                throw GeneralSecurityException("Corrupted encrypted secret envelope")
            }
            val iv = data.copyOfRange(2, 2 + ivLen)
            val encrypted = data.copyOfRange(2 + ivLen, data.size)
            return iv to encrypted
        }
    }
}

/**
 * Pure-JVM AES-256-GCM [SecretCipher] using an in-memory [SecretKey] for Robolectric tests.
 */
class InMemoryAesGcmSecretCipher(
    private val random: SecureRandom = SecureRandom(),
) : SecretCipher {
    private var key: SecretKey? = null

    val hasKey: Boolean
        get() = key != null

    override fun encrypt(plaintext: ByteArray): ByteArray {
        val secretKey = key ?: generateKey().also { key = it }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        val encrypted = cipher.doFinal(plaintext)
        return AndroidKeyStoreSecretCipher.packEnvelope(iv, encrypted)
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray {
        val secretKey = key ?: throw GeneralSecurityException("In-memory sync key missing")
        val (iv, encrypted) = AndroidKeyStoreSecretCipher.unpackEnvelope(ciphertext)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        return cipher.doFinal(encrypted)
    }

    override fun deleteKey() {
        key = null
    }

    private fun generateKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256, random) }.generateKey()
}
