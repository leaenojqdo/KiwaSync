package com.example.core.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class EncryptedEnvelope(
    val iv: ByteArray,
    val ciphertext: ByteArray,
) {
    fun toByteArray(): ByteArray {
        require(iv.size in 12..32) { "Invalid GCM IV length: ${iv.size}" }
        val buffer = ByteBuffer.allocate(2 + iv.size + ciphertext.size)
        buffer.put(ENVELOPE_VERSION)
        buffer.put(iv.size.toByte())
        buffer.put(iv)
        buffer.put(ciphertext)
        return buffer.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncryptedEnvelope) return false
        return iv.contentEquals(other.iv) && ciphertext.contentEquals(other.ciphertext)
    }

    override fun hashCode(): Int = 31 * iv.contentHashCode() + ciphertext.contentHashCode()

    companion object {
        private const val ENVELOPE_VERSION: Byte = 1

        fun fromByteArray(bytes: ByteArray): EncryptedEnvelope {
            require(bytes.size > 14) { "Encrypted envelope is truncated" }
            val version = bytes[0]
            require(version == ENVELOPE_VERSION) { "Unsupported envelope version: $version" }
            val ivLen = bytes[1].toInt() and 0xFF
            require(ivLen in 12..32 && bytes.size > 2 + ivLen) { "Corrupted envelope IV length" }
            val iv = bytes.copyOfRange(2, 2 + ivLen)
            val ciphertext = bytes.copyOfRange(2 + ivLen, bytes.size)
            return EncryptedEnvelope(iv = iv, ciphertext = ciphertext)
        }
    }
}

interface VaultCipher {
    val providerName: String
    fun isHardwareBackedAvailable(): Boolean
    fun encrypt(plaintext: ByteArray): EncryptedEnvelope
    fun decrypt(envelope: EncryptedEnvelope): ByteArray
}

/**
 * Hardware-backed AES-256-GCM cipher backed by AndroidKeyStore.
 * Never persists raw key bytes to disk; each encryption generates a fresh 96-bit GCM IV.
 */
class AndroidKeystoreVaultCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : VaultCipher {

    override val providerName: String = "AndroidKeyStore (AES-256-GCM)"

    override fun isHardwareBackedAvailable(): Boolean = runCatching {
        val secretKey = getOrCreateSecretKey()
        val factory = SecretKeyFactory.getInstance(secretKey.algorithm, ANDROID_KEYSTORE)
        val keyInfo = factory.getKeySpec(secretKey, android.security.keystore.KeyInfo::class.java) as android.security.keystore.KeyInfo
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            keyInfo.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                keyInfo.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
        } else {
            @Suppress("DEPRECATION")
            keyInfo.isInsideSecureHardware
        }
    }.getOrDefault(false)

    override fun encrypt(plaintext: ByteArray): EncryptedEnvelope {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val ciphertext = cipher.doFinal(plaintext)
        return EncryptedEnvelope(iv = cipher.iv.copyOf(), ciphertext = ciphertext)
    }

    override fun decrypt(envelope: EncryptedEnvelope): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val spec = GCMParameterSpec(GCM_TAG_BITS, envelope.iv)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), spec)
        return cipher.doFinal(envelope.ciphertext)
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(AES_KEY_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "kiwasync_vault_master_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val AES_KEY_BITS = 256
        private const val GCM_TAG_BITS = 128
    }
}

/**
 * Password-based AES-256-GCM envelope cipher for portable encrypted configuration exports.
 * Uses PBKDF2WithHmacSHA256 (310,000 iterations) with a fresh 128-bit salt per export.
 */
object PortableExportCipher {
    private const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val ITERATIONS = 310_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val EXPORT_VERSION: Byte = 1

    fun encryptWithPassphrase(plaintext: ByteArray, passphrase: CharArray): ByteArray {
        require(passphrase.isNotEmpty()) { "Export passphrase must not be empty" }
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val keyBytes = deriveKey(passphrase, salt)
        return try {
            val key = SecretKeySpec(keyBytes, "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val ciphertext = cipher.doFinal(plaintext)
            ByteBuffer.allocate(1 + SALT_BYTES + IV_BYTES + ciphertext.size)
                .put(EXPORT_VERSION)
                .put(salt)
                .put(iv)
                .put(ciphertext)
                .array()
        } finally {
            keyBytes.fill(0)
        }
    }

    fun decryptWithPassphrase(blob: ByteArray, passphrase: CharArray): ByteArray {
        require(passphrase.isNotEmpty()) { "Export passphrase must not be empty" }
        require(blob.size > 1 + SALT_BYTES + IV_BYTES) { "Encrypted export blob is invalid" }
        require(blob[0] == EXPORT_VERSION) { "Unsupported export format version: ${blob[0]}" }
        val salt = blob.copyOfRange(1, 1 + SALT_BYTES)
        val iv = blob.copyOfRange(1 + SALT_BYTES, 1 + SALT_BYTES + IV_BYTES)
        val ciphertext = blob.copyOfRange(1 + SALT_BYTES + IV_BYTES, blob.size)
        val keyBytes = deriveKey(passphrase, salt)
        return try {
            val key = SecretKeySpec(keyBytes, "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.doFinal(ciphertext)
        } finally {
            keyBytes.fill(0)
        }
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray): ByteArray {
        val factory = SecretKeyFactory.getInstance(KDF_ALGORITHM)
        val spec = PBEKeySpec(passphrase, salt, ITERATIONS, KEY_BITS)
        return try {
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
