package com.example.core.security

import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class TestVaultCipher : VaultCipher {
    override val providerName: String = "TestAesGcm"
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()
    override fun isHardwareBackedAvailable(): Boolean = false

    override fun encrypt(plaintext: ByteArray): EncryptedEnvelope {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        return EncryptedEnvelope(iv, c.doFinal(plaintext))
    }

    override fun decrypt(envelope: EncryptedEnvelope): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.iv))
        return c.doFinal(envelope.ciphertext)
    }
}

/**
 * Test-only stub implementing the RCLONE_ENCRYPT_V0: envelope contract using JDK AES-GCM
 * strictly to test ConfigVault state transitions, rollback, and password zeroing on host JVM.
 * Production always uses [LibrcloneConfigCrypto] backed by real rclone Go code in `librclone.aar`.
 */
private class TestRcloneConfigCrypto : RcloneConfigCrypto {
    override fun isAvailable(): Boolean = true

    override fun encryptConfigV0(plaintextBytes: ByteArray, password: CharArray): Result<ByteArray> = runCatching {
        require(password.isNotEmpty() && password.any { !it.isWhitespace() }) { "Contraseña vacía" }
        val key = deriveKey(password)
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val payload = iv + c.doFinal(plaintextBytes)
        val b64 = Base64.getEncoder().encodeToString(payload)
        "# Encrypted rclone configuration File\n\nRCLONE_ENCRYPT_V0:\n$b64\n".toByteArray(Charsets.UTF_8)
    }

    override fun decryptConfigV0(rawBytes: ByteArray, password: CharArray): Result<ByteArray> = runCatching {
        val text = rawBytes.decodeToString()
        val lines = text.lineSequence().dropWhile {
            val t = it.removePrefix("\uFEFF").trim()
            t.isEmpty() || t.startsWith('#') || t.startsWith(';')
        }.toList()
        require(lines.firstOrNull()?.trim() == RcloneConfigFormat.ENCRYPT_V0_HEADER) { "Falta encabezado V0" }
        val b64 = lines.drop(1).joinToString("") { it.trim() }
        val payload = Base64.getDecoder().decode(b64)
        require(payload.size > 12) { "Datos cifrados truncados" }
        val iv = payload.copyOfRange(0, 12)
        val ct = payload.copyOfRange(12, payload.size)
        val key = deriveKey(password)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        c.doFinal(ct)
    }

    override fun validateWithEngine(plaintextBytes: ByteArray): Result<Unit> = Result.success(Unit)

    private fun deriveKey(password: CharArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest("[${String(password)}][rclone-config]".toByteArray(Charsets.UTF_8))
    }
}

class RcloneConfigFormatAndVaultTest {

    private val samplePlaintext = """
        # Sample rclone config
        [mi_drive]
        type = drive
        scope = drive
        token = {"access_token":"secret_tok","token_type":"Bearer"}

        [nas_sftp]
        type = sftp
        host = nas.local
        user = admin
    """.trimIndent().toByteArray(Charsets.UTF_8)

    @Test
    fun formatInspect_matchesOfficialRcloneRulesWithManyCommentsAndBom() {
        val bomEncrypted = (
            "\uFEFF# c1\n# c2\n; c3\n# c4\n# c5\n# c6\n\nRCLONE_ENCRYPT_V0:\nYWJj\n"
            ).toByteArray(Charsets.UTF_8)
        assertEquals(RcloneConfigKind.EncryptedV0, RcloneConfigFormat.inspect(bomEncrypted))

        val futureEnc = "# header\nRCLONE_ENCRYPT_V1:\nYWJj\n".toByteArray(Charsets.UTF_8)
        assertTrue(RcloneConfigFormat.inspect(futureEnc) is RcloneConfigKind.UnsupportedEncrypted)

        val commentsOnly = "# just a comment\n; another\n   \n".toByteArray(Charsets.UTF_8)
        assertEquals(RcloneConfigKind.Empty, RcloneConfigFormat.inspect(commentsOnly))

        // Plaintext containing RCLONE_ENCRYPT_V0 inside a value must still be detected as Plaintext
        val trickyPlain = "[test]\ntype = alias\nremote = RCLONE_ENCRYPT_V0:\n".toByteArray(Charsets.UTF_8)
        assertEquals(RcloneConfigKind.Plaintext, RcloneConfigFormat.inspect(trickyPlain))
    }

    @Test
    fun importPlaintextAndEncrypted_validatesReencryptsBacksUpAndZeroesPassword() = runTest {
        val root = Files.createTempDirectory("kiwa_rclone_imp_test").toFile()
        val crypto = TestRcloneConfigCrypto()
        try {
            val vault = ConfigVault(root, TestVaultCipher())
            assertTrue(vault.initializeOrUnlock() is VaultState.Unlocked)

            // 1. Import valid plaintext rclone.conf -> stored encrypted inside vault
            val plainRes = vault.importRcloneConfig(
                rawBytes = samplePlaintext,
                userPassword = null,
                configCrypto = crypto,
            )
            assertTrue(plainRes is RcloneImportResult.Success)
            val s1 = plainRes as RcloneImportResult.Success
            assertFalse(s1.sourceWasEncrypted)
            assertTrue(s1.storedEncrypted)
            assertFalse(s1.backupCreated)
            assertEquals(listOf("mi_drive", "nas_sftp"), s1.remotes.map { it.name })
            assertEquals(ConfigEncryptionStatus.ENCRYPTED_BY_RCLONE, vault.inspectConfigEncryption())
            assertFalse(vault.configFile.readText().contains("secret_tok"))

            val afterFirstImport = vault.configFile.readBytes()

            // 2. Import encrypted config without password -> PasswordRequired, existing preserved
            val userPassStr = "MyDesktopRclonePass!99"
            val encryptedIncoming = crypto.encryptConfigV0(
                "[nuevo_s3]\ntype = s3\nprovider = AWS\n".toByteArray(Charsets.UTF_8),
                userPassStr.toCharArray(),
            ).getOrThrow()

            val needsPass = vault.importRcloneConfig(encryptedIncoming, null, crypto)
            assertTrue(needsPass is RcloneImportResult.PasswordRequired)
            assertArrayEquals(afterFirstImport, vault.configFile.readBytes())

            // 3. Import with wrong password -> Failure, existing config NOT destroyed
            val wrongPass = "WrongPassword!".toCharArray()
            val badPassRes = vault.importRcloneConfig(encryptedIncoming, wrongPass, crypto)
            assertTrue(badPassRes is RcloneImportResult.Failure)
            assertTrue(wrongPass.all { it == '\u0000' })
            assertArrayEquals(afterFirstImport, vault.configFile.readBytes())

            // 4. Import malformed / empty / missing-type / Kiwa backup -> Failure, existing preserved
            val badInputs = listOf(
                ByteArray(0),
                "   # only comment\n".toByteArray(),
                "garbage without section".toByteArray(),
                "[broken\ntype = drive\n".toByteArray(),
                "[no_type]\nscope = drive\n".toByteArray(),
                "[dup]\ntype = drive\n[dup]\ntype = s3\n".toByteArray(),
                "[ref]\ntype = drive\ntoken = %(other)s\n".toByteArray(),
                PortableExportCipher.encryptWithPassphrase(samplePlaintext, "KiwaBackup123!".toCharArray()),
            )
            badInputs.forEach { bad ->
                val res = vault.importRcloneConfig(bad, null, crypto)
                assertTrue("Expected failure for malformed input", res is RcloneImportResult.Failure)
                assertArrayEquals(afterFirstImport, vault.configFile.readBytes())
            }

            // 5. Import encrypted config with correct password -> succeeds & creates backup
            val correctPass = userPassStr.toCharArray()
            val encOk = vault.importRcloneConfig(encryptedIncoming, correctPass, crypto)
            assertTrue(encOk is RcloneImportResult.Success)
            val s2 = encOk as RcloneImportResult.Success
            assertTrue(s2.sourceWasEncrypted)
            assertTrue(s2.backupCreated)
            assertEquals(listOf("nuevo_s3"), s2.remotes.map { it.name })
            assertTrue(correctPass.all { it == '\u0000' })
            assertTrue(vault.hasPreviousConfigBackup())

            // 6. Export encrypted requires password OR explicit allowPlaintext=true
            val refusedExport = vault.exportRcloneConfig(userPassword = null, allowPlaintext = false, configCrypto = crypto)
            assertTrue(refusedExport is RcloneExportResult.Failure)

            val desktopPass = "DesktopExport#42"
            val exportedEnc = vault.exportRcloneConfig(desktopPass.toCharArray(), allowPlaintext = false, configCrypto = crypto)
            assertTrue(exportedEnc is RcloneExportResult.Success)
            val encBlob = (exportedEnc as RcloneExportResult.Success).bytes
            assertEquals(RcloneConfigKind.EncryptedV0, RcloneConfigFormat.inspect(encBlob))
            assertFalse(encBlob.decodeToString().contains("nuevo_s3"))

            // 7. Re-import exported encrypted config works cleanly
            val reimport = vault.importRcloneConfig(encBlob, desktopPass.toCharArray(), crypto)
            assertTrue(reimport is RcloneImportResult.Success)
            assertEquals(listOf("nuevo_s3"), (reimport as RcloneImportResult.Success).remotes.map { it.name })

            // 8. Export plaintext works only when explicitly confirmed
            val exportedPlain = vault.exportRcloneConfig(null, allowPlaintext = true, configCrypto = crypto)
            assertTrue(exportedPlain is RcloneExportResult.Success)
            val plainOut = (exportedPlain as RcloneExportResult.Success).bytes
            assertFalse(exportedPlain.encrypted)
            assertTrue(plainOut.decodeToString().contains("[nuevo_s3]"))

            // 9. Restore previous backup restores the previous config (nuevo_s3 before step 7 re-import)
            vault.restorePreviousConfigBackup().getOrThrow()
            val restoredPlain = vault.exportRcloneConfig(null, allowPlaintext = true, configCrypto = crypto)
            assertTrue(restoredPlain is RcloneExportResult.Success)
            assertTrue((restoredPlain as RcloneExportResult.Success).bytes.decodeToString().contains("[nuevo_s3]"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rollbackBackup_restoresPriorConfigWhenOverwrittenOnce() = runTest {
        val root = Files.createTempDirectory("kiwa_rclone_rollback_test").toFile()
        val crypto = TestRcloneConfigCrypto()
        try {
            val vault = ConfigVault(root, TestVaultCipher())
            assertTrue(vault.initializeOrUnlock() is VaultState.Unlocked)

            assertTrue(vault.importRcloneConfig(samplePlaintext, null, crypto) is RcloneImportResult.Success)
            val second = "[only_one]\ntype = local\n".toByteArray(Charsets.UTF_8)
            assertTrue(vault.importRcloneConfig(second, null, crypto) is RcloneImportResult.Success)

            vault.restorePreviousConfigBackup().getOrThrow()
            val restored = vault.exportRcloneConfig(null, allowPlaintext = true, configCrypto = crypto) as RcloneExportResult.Success
            val text = restored.bytes.decodeToString()
            assertTrue(text.contains("[mi_drive]"))
            assertTrue(text.contains("[nas_sftp]"))
            assertFalse(text.contains("[only_one]"))
        } finally {
            root.deleteRecursively()
        }
    }
}
