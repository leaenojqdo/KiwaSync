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
    fun configVault_initializesChecksEncryptionProtectsActiveTempAndZeroesSession() = runTest {
        val tempRoot = Files.createTempDirectory("kiwasync_vault_test").toFile()
        try {
            val vault = ConfigVault(rootDir = tempRoot, cipher = InMemoryAesGcmVaultCipher())
            assertEquals(VaultState.Uninitialized, vault.inspectState())

            val unlocked = vault.initializeOrUnlock() as VaultState.Unlocked
            assertTrue(vault.configFile.exists())
            assertFalse(unlocked.hardwareBacked)
            assertEquals(ConfigEncryptionStatus.EMPTY, unlocked.configEncryptionStatus)

            // Plaintext config must trigger PLAINTEXT_WARNING honestly
            vault.configFile.writeText("[myremote]\ntype = webdav\nurl = https://example.org\n")
            assertEquals(ConfigEncryptionStatus.PLAINTEXT_WARNING, vault.inspectConfigEncryption())

            // Real rclone encrypted header must be detected as ENCRYPTED_BY_RCLONE
            vault.configFile.writeText("# Encrypted rclone configuration File\n\nRCLONE_ENCRYPT_V0:\nabc123\n")
            assertEquals(ConfigEncryptionStatus.ENCRYPTED_BY_RCLONE, vault.inspectConfigEncryption())

            val session = vault.openSession().getOrThrow()
            val copy1 = session.copyPassphrase()
            assertTrue(copy1.size >= 32)
            session.close()
            assertTrue(session.copyPassphrase().all { it == '\u0000' })

            // Protected active staging file must NOT be wiped
            val activeFile = vault.tempDir.resolve("active_upload.tmp").apply { writeText("active") }
            val orphanFile = vault.tempDir.resolve("orphan.tmp").apply { writeText("stale") }
            val deleted = vault.wipeTempFiles(protectedPaths = setOf(activeFile.absolutePath))
            assertEquals(1, deleted)
            assertTrue(activeFile.exists())
            assertFalse(orphanFile.exists())

            assertEquals(1, vault.wipeTempFiles())
            assertEquals(0, vault.wipeTempFiles())

            assertEquals(VaultState.Uninitialized, vault.resetVault())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun configVault_detectsCorruptedKeyFileAndSupportsEncryptedBackupRoundTrip() = runTest {
        val tempRoot = Files.createTempDirectory("kiwasync_corrupt_test").toFile()
        try {
            val cipher = InMemoryAesGcmVaultCipher()
            val vault = ConfigVault(rootDir = tempRoot, cipher = cipher)
            assertTrue(vault.initializeOrUnlock() is VaultState.Unlocked)

            // Export/import encrypted backup round-trip (passphrase buffers are zeroed by vault)
            val sampleConfig = "[box]\ntype = box\nclient_id = demo\n".toByteArray(Charsets.UTF_8)
            val pass = "StrongBackup#2026".toCharArray()
            val exportPass = pass.copyOf()
            val backupBlob = vault.exportEncryptedBackup(exportPass, sampleConfig).getOrThrow()
            assertTrue(exportPass.all { it == '\u0000' })

            // Wrong passphrase fails
            val wrongPass = "WrongPass#123".toCharArray()
            assertTrue(vault.importEncryptedBackup(backupBlob, wrongPass).isFailure)
            assertTrue(wrongPass.all { it == '\u0000' })

            // Right passphrase restores atomically
            val importPass = pass.copyOf()
            val restored = vault.importEncryptedBackup(backupBlob, importPass).getOrThrow()
            assertTrue(importPass.all { it == '\u0000' })
            assertArrayEquals(sampleConfig, restored)
            assertArrayEquals(sampleConfig, vault.configFile.readBytes())

            // Corrupt vault.key.enc -> inspectState must report Corrupted
            val keyFile = tempRoot.resolve("vault.key.enc")
            val bytes = keyFile.readBytes()
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0xFF).toByte()
            keyFile.writeBytes(bytes)

            val stateAfterTamper = vault.inspectState()
            assertTrue(stateAfterTamper is VaultState.Corrupted)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun logSanitizer_redactsTokensPasswordsConfigPassAndQuerySecrets() {
        val raw = """
            [my_drive]
            type = drive
            token = {"access_token":"ya29.secret_123","refresh_token":"1//0g_secret"}
            pass = my_obscured_pass
            passphrase = my_super_passphrase
            RCLONE_CONFIG_PASS = ultra_vault_key_999
            Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig
            Connecting to sftp://alice:MySftpPass99@files.example.org:22
            Callback https://localhost:53682/auth?code=oauth_code_xyz&access_token=tok_abc&X-Amz-Signature=sig999
            {"client_secret":"top-secret-val","configPassword":"secret_rpc_pass","remote":"ok"}
        """.trimIndent()

        val sanitized = LogSanitizer.sanitize(raw)
        assertFalse(sanitized.contains("ya29.secret_123"))
        assertFalse(sanitized.contains("1//0g_secret"))
        assertFalse(sanitized.contains("my_obscured_pass"))
        assertFalse(sanitized.contains("my_super_passphrase"))
        assertFalse(sanitized.contains("ultra_vault_key_999"))
        assertFalse(sanitized.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(sanitized.contains("MySftpPass99"))
        assertFalse(sanitized.contains("oauth_code_xyz"))
        assertFalse(sanitized.contains("tok_abc"))
        assertFalse(sanitized.contains("sig999"))
        assertFalse(sanitized.contains("top-secret-val"))
        assertFalse(sanitized.contains("secret_rpc_pass"))
        assertTrue(sanitized.contains("[REDACTED]"))
        assertTrue(sanitized.contains("files.example.org:22"))
        assertTrue(sanitized.contains("\"remote\":\"ok\""))
    }
}
