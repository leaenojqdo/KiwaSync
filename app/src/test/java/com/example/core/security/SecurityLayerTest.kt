package com.example.core.security

import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class InMemoryAesGcmVaultCipher : VaultCipher {
    override val providerName: String = "TestAesGcm (256-bit)"
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply {
        init(256, SecureRandom())
    }.generateKey()

    override fun isHardwareBackedAvailable(): Boolean = false

    override fun encrypt(plaintext: ByteArray): EncryptedEnvelope {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        return EncryptedEnvelope(iv = iv, ciphertext = cipher.doFinal(plaintext))
    }

    override fun decrypt(envelope: EncryptedEnvelope): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.iv))
        return cipher.doFinal(envelope.ciphertext)
    }
}

class SecurityLayerTest {

    @Test
    fun encryptedEnvelope_roundTripAndTamperDetection() {
        val cipher = InMemoryAesGcmVaultCipher()
        val secret = "super-secret-master-passphrase".toByteArray(Charsets.UTF_8)

        val envelope = cipher.encrypt(secret)
        val encoded = envelope.toByteArray()
        val decoded = EncryptedEnvelope.fromByteArray(encoded)
        val decrypted = cipher.decrypt(decoded)

        assertArrayEquals(secret, decrypted)

        // Tampering ciphertext byte must fail GCM tag verification
        encoded[encoded.lastIndex] = (encoded.last().toInt() xor 0xFF).toByte()
        val tampered = EncryptedEnvelope.fromByteArray(encoded)
        val result = runCatching { cipher.decrypt(tampered) }
        assertTrue(result.isFailure)
    }

    @Test
    fun portableExportCipher_roundTripAndWrongPassphraseFails() {
        val data = "[drive]\ntype = drive\ntoken = {\"access_token\":\"abc\"}\n".toByteArray()
        val pass = "Kiwa-Export-2026!".toCharArray()
        val wrong = "Wrong-Passphrase".toCharArray()

        val encrypted = PortableExportCipher.encryptWithPassphrase(data, pass)
        assertFalse(encrypted.decodeToString().contains("access_token"))

        val decrypted = PortableExportCipher.decryptWithPassphrase(encrypted, pass)
        assertArrayEquals(data, decrypted)

        val wrongResult = runCatching {
            PortableExportCipher.decryptWithPassphrase(encrypted, wrong)
        }
        assertTrue(wrongResult.isFailure)
    }

    @Test
    fun configVault_initializesEncryptedKeyWipesTempAndZeroesSession() = runTest {
        val tempRoot = Files.createTempDirectory("kiwasync_vault_test").toFile()
        try {
            val vault = ConfigVault(rootDir = tempRoot, cipher = InMemoryAesGcmVaultCipher())
            assertEquals(VaultState.Uninitialized, vault.inspectState())

            val unlocked = vault.initializeOrUnlock()
            assertTrue(unlocked is VaultState.Unlocked)
            assertTrue(vault.configFile.exists())

            val session = vault.openSession().getOrThrow()
            val copy1 = session.copyPassphrase()
            assertTrue(copy1.size >= 32)
            session.close()
            assertTrue(session.copyPassphrase().all { it == '\u0000' })

            vault.tempDir.resolve("staging.tmp").writeText("temporary")
            assertEquals(1, vault.wipeTempFiles())
            assertEquals(0, vault.wipeTempFiles())

            assertEquals(VaultState.Uninitialized, vault.resetVault())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun logSanitizer_redactsTokensPasswordsAndUriSecrets() {
        val raw = """
            [my_drive]
            type = drive
            token = {"access_token":"ya29.secret_123","refresh_token":"1//0g_secret"}
            pass = my_obscured_pass
            Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig
            Connecting to sftp://alice:MySftpPass99@files.example.org:22
            {"client_secret":"top-secret-val","remote":"ok"}
        """.trimIndent()

        val sanitized = LogSanitizer.sanitize(raw)
        assertFalse(sanitized.contains("ya29.secret_123"))
        assertFalse(sanitized.contains("1//0g_secret"))
        assertFalse(sanitized.contains("my_obscured_pass"))
        assertFalse(sanitized.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(sanitized.contains("MySftpPass99"))
        assertFalse(sanitized.contains("top-secret-val"))
        assertTrue(sanitized.contains("[REDACTED]"))
        assertTrue(sanitized.contains("files.example.org:22"))
        assertTrue(sanitized.contains("\"remote\":\"ok\""))
    }
}
