package com.example.core.security

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import java.io.Closeable
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class ConfigEncryptionStatus {
    EMPTY,
    ENCRYPTED_BY_RCLONE,
    PLAINTEXT_WARNING,
}

sealed interface VaultState {
    data object Uninitialized : VaultState
    data class Unlocked(
        val configFilePath: String,
        val tempDirPath: String,
        val cipherProvider: String,
        val hardwareBacked: Boolean,
        val configExists: Boolean,
        val configSizeBytes: Long,
        val configEncryptionStatus: ConfigEncryptionStatus,
        val tempFileCount: Int,
    ) : VaultState

    data class Corrupted(
        val message: String,
        val keyLost: Boolean,
    ) : VaultState

    data class Error(val message: String) : VaultState
}

/**
 * Holds the decrypted rclone master passphrase strictly in memory and zeroes it on close.
 */
class VaultSession internal constructor(
    val configFile: File,
    val tempDir: File,
    private val passphraseChars: CharArray,
) : Closeable {
    fun copyPassphrase(): CharArray = passphraseChars.copyOf()

    override fun close() {
        passphraseChars.fill('\u0000')
    }
}

/**
 * Manages KiwaSync's private rclone configuration inside `filesDir/rclone/`.
 *
 * Security model:
 * - A random 256-bit master passphrase is generated once and sealed with Android Keystore (AES-256-GCM)
 *   in `vault.key.enc`.
 * - At runtime, KiwaSync passes `RCLONE_CONFIG` and `RCLONE_CONFIG_PASS` to `librclone`, so rclone
 *   decrypts `rclone.conf` in memory, refreshes OAuth tokens automatically, and re-encrypts
 *   `rclone.conf` atomically to disk with that same passphrase.
 * - [inspectConfigEncryption] always verifies the real file header on disk and never claims
 *   encryption if plaintext `[remote]` sections exist.
 */
class ConfigVault(
    private val rootDir: File,
    private val cipher: VaultCipher,
) {
    constructor(context: Context, cipher: VaultCipher = AndroidKeystoreVaultCipher()) : this(
        rootDir = File(context.filesDir, RCLONE_DIR_NAME),
        cipher = cipher,
    )

    val configFile: File
        get() = File(rootDir, CONFIG_FILE_NAME)

    val tempDir: File
        get() = File(rootDir, TEMP_DIR_NAME)

    private val sealedKeyFile: File
        get() = File(rootDir, SEALED_KEY_FILE_NAME)

    suspend fun inspectState(): VaultState = withContext(Dispatchers.IO) {
        if (!sealedKeyFile.exists()) {
            return@withContext VaultState.Uninitialized
        }
        try {
            val envelope = EncryptedEnvelope.fromByteArray(sealedKeyFile.readBytes())
            val plain = cipher.decrypt(envelope)
            plain.fill(0)
            buildUnlockedState()
        } catch (e: KeyPermanentlyInvalidatedException) {
            VaultState.Corrupted(
                message = "La clave del Android Keystore fue invalidada. Importa una copia cifrada o restablece la bóveda.",
                keyLost = true,
            )
        } catch (e: AEADBadTagException) {
            VaultState.Corrupted(
                message = "La bóveda no coincide con la clave actual o el archivo vault.key.enc está dañado.",
                keyLost = false,
            )
        } catch (e: IllegalArgumentException) {
            VaultState.Corrupted(
                message = "Formato de bóveda dañado: ${e.message}",
                keyLost = false,
            )
        } catch (e: Exception) {
            VaultState.Error(LogSanitizer.sanitize(e.message ?: "No se pudo verificar la bóveda cifrada"))
        }
    }

    suspend fun initializeOrUnlock(): VaultState = withContext(Dispatchers.IO) {
        try {
            ensurePrivateDirectories()
            if (!sealedKeyFile.exists()) {
                createNewSealedMasterKey()
            } else {
                val envelope = EncryptedEnvelope.fromByteArray(sealedKeyFile.readBytes())
                val plain = cipher.decrypt(envelope)
                plain.fill(0)
            }
            if (!configFile.exists()) {
                configFile.writeText("", Charsets.UTF_8)
            }
            buildUnlockedState()
        } catch (e: KeyPermanentlyInvalidatedException) {
            VaultState.Corrupted(
                message = "Clave de hardware perdida o invalidada. Restablece la bóveda o importa un respaldo cifrado.",
                keyLost = true,
            )
        } catch (e: AEADBadTagException) {
            VaultState.Corrupted(
                message = "Error de autenticación GCM al abrir vault.key.enc.",
                keyLost = false,
            )
        } catch (e: Exception) {
            VaultState.Error(LogSanitizer.sanitize(e.message ?: "Error al inicializar la bóveda cifrada"))
        }
    }

    suspend fun openSession(): Result<VaultSession> = withContext(Dispatchers.IO) {
        runCatching {
            ensurePrivateDirectories()
            if (!sealedKeyFile.exists()) {
                createNewSealedMasterKey()
            }
            if (!configFile.exists()) {
                configFile.writeText("", Charsets.UTF_8)
            }
            val envelope = EncryptedEnvelope.fromByteArray(sealedKeyFile.readBytes())
            val rawPass = cipher.decrypt(envelope)
            val chars = CharArray(rawPass.size) { idx -> rawPass[idx].toInt().toChar() }
            rawPass.fill(0)
            VaultSession(
                configFile = configFile,
                tempDir = tempDir,
                passphraseChars = chars,
            )
        }
    }

    fun inspectConfigEncryption(): ConfigEncryptionStatus {
        if (!configFile.exists() || configFile.length() == 0L) {
            return ConfigEncryptionStatus.EMPTY
        }
        val header = runCatching {
            configFile.bufferedReader(Charsets.UTF_8).use { reader ->
                buildString {
                    repeat(5) {
                        val line = reader.readLine() ?: return@repeat
                        appendLine(line)
                    }
                }
            }
        }.getOrDefault("")

        return when {
            header.isBlank() -> ConfigEncryptionStatus.EMPTY
            header.contains("RCLONE_ENCRYPT_V0:") ||
                header.contains("# Encrypted rclone configuration File", ignoreCase = true) ->
                ConfigEncryptionStatus.ENCRYPTED_BY_RCLONE
            else -> ConfigEncryptionStatus.PLAINTEXT_WARNING
        }
    }

    /**
     * Exports the current `rclone.conf` encrypted with a user-supplied passphrase
     * (PBKDF2WithHmacSHA256 310,000 iterations + AES-256-GCM).
     */
    suspend fun exportEncryptedBackup(
        passphrase: CharArray,
        decryptedConfigBytes: ByteArray? = null,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            require(passphrase.size >= 8) { "La frase de paso debe tener al menos 8 caracteres" }
            val sourceBytes = decryptedConfigBytes ?: run {
                if (!configFile.exists()) ByteArray(0) else configFile.readBytes()
            }
            PortableExportCipher.encryptWithPassphrase(sourceBytes, passphrase)
        }
    }

    /**
     * Imports a portable backup created by [exportEncryptedBackup].
     * Replaces `rclone.conf` atomically only after verifying the GCM authentication tag.
     */
    suspend fun importEncryptedBackup(
        blob: ByteArray,
        passphrase: CharArray,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            ensurePrivateDirectories()
            val plain = PortableExportCipher.decryptWithPassphrase(blob, passphrase)
            val tmp = File(rootDir, "$CONFIG_FILE_NAME.import.tmp")
            tmp.writeBytes(plain)
            if (!tmp.renameTo(configFile)) {
                tmp.copyTo(configFile, overwrite = true)
                tmp.delete()
            }
            if (!sealedKeyFile.exists()) {
                createNewSealedMasterKey()
            }
            plain
        }
    }

    /**
     * Removes only temporary files that are NOT referenced by active transfer tasks.
     */
    suspend fun wipeTempFiles(protectedPaths: Set<String> = emptySet()): Int = withContext(Dispatchers.IO) {
        if (!tempDir.exists()) return@withContext 0
        val normalizedProtected = protectedPaths.map { File(it).canonicalPath }.toSet()
        var deleted = 0
        tempDir.listFiles()?.forEach { child ->
            val canonical = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
            if (canonical !in normalizedProtected) {
                if (child.deleteRecursively()) {
                    deleted++
                }
            }
        }
        deleted
    }

    suspend fun resetVault(): VaultState = withContext(Dispatchers.IO) {
        runCatching {
            if (rootDir.exists()) {
                rootDir.deleteRecursively()
            }
            VaultState.Uninitialized
        }.getOrElse { error ->
            VaultState.Error(LogSanitizer.sanitize(error.message ?: "No se pudo restablecer la bóveda"))
        }
    }

    private fun createNewSealedMasterKey() {
        val rawKey = ByteArray(MASTER_KEY_BYTES)
        SecureRandom().nextBytes(rawKey)
        val encoded = Base64.getUrlEncoder().withoutPadding().encode(rawKey)
        rawKey.fill(0)
        try {
            val envelope = cipher.encrypt(encoded)
            val tmp = File(rootDir, "$SEALED_KEY_FILE_NAME.tmp")
            tmp.writeBytes(envelope.toByteArray())
            if (!tmp.renameTo(sealedKeyFile)) {
                tmp.copyTo(sealedKeyFile, overwrite = true)
                tmp.delete()
            }
        } finally {
            encoded.fill(0)
        }
    }

    private fun ensurePrivateDirectories() {
        if (!rootDir.exists()) rootDir.mkdirs()
        if (!tempDir.exists()) tempDir.mkdirs()
    }

    private fun buildUnlockedState(): VaultState.Unlocked {
        val tempCount = tempDir.listFiles()?.size ?: 0
        return VaultState.Unlocked(
            configFilePath = configFile.absolutePath,
            tempDirPath = tempDir.absolutePath,
            cipherProvider = cipher.providerName,
            hardwareBacked = cipher.isHardwareBackedAvailable(),
            configExists = configFile.exists(),
            configSizeBytes = if (configFile.exists()) configFile.length() else 0L,
            configEncryptionStatus = inspectConfigEncryption(),
            tempFileCount = tempCount,
        )
    }

    companion object {
        private const val RCLONE_DIR_NAME = "rclone"
        private const val CONFIG_FILE_NAME = "rclone.conf"
        private const val TEMP_DIR_NAME = "temp"
        private const val SEALED_KEY_FILE_NAME = "vault.key.enc"
        private const val MASTER_KEY_BYTES = 32
    }
}
