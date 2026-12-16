package com.example.core.security

import android.content.Context
import java.io.Closeable
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface VaultState {
    data object Uninitialized : VaultState
    data class Unlocked(
        val configFilePath: String,
        val tempDirPath: String,
        val cipherProvider: String,
        val configExists: Boolean,
        val configSizeBytes: Long,
        val tempFileCount: Int,
    ) : VaultState

    data class Error(val message: String) : VaultState
}

/**
 * Holds the decrypted rclone configuration passphrase strictly in memory and zeroes it on close.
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
 * Manages KiwaSync's private rclone configuration directory inside app-private storage (`filesDir`).
 * The master passphrase used for `RCLONE_CONFIG_PASS` is randomly generated and sealed via [VaultCipher]
 * (Android Keystore) so credentials are never persisted in plaintext.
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
        runCatching {
            val envelope = EncryptedEnvelope.fromByteArray(sealedKeyFile.readBytes())
            val plain = cipher.decrypt(envelope)
            plain.fill(0)
            buildUnlockedState()
        }.getOrElse { error ->
            VaultState.Error(error.message ?: "No se pudo verificar la bóveda cifrada")
        }
    }

    suspend fun initializeOrUnlock(): VaultState = withContext(Dispatchers.IO) {
        runCatching {
            ensurePrivateDirectories()
            if (!sealedKeyFile.exists()) {
                val rawKey = ByteArray(MASTER_KEY_BYTES)
                SecureRandom().nextBytes(rawKey)
                val encoded = Base64.getUrlEncoder().withoutPadding().encode(rawKey)
                rawKey.fill(0)
                try {
                    val envelope = cipher.encrypt(encoded)
                    sealedKeyFile.writeBytes(envelope.toByteArray())
                } finally {
                    encoded.fill(0)
                }
            } else {
                val envelope = EncryptedEnvelope.fromByteArray(sealedKeyFile.readBytes())
                val plain = cipher.decrypt(envelope)
                plain.fill(0)
            }
            if (!configFile.exists()) {
                configFile.writeText("", Charsets.UTF_8)
            }
            buildUnlockedState()
        }.getOrElse { error ->
            VaultState.Error(error.message ?: "Error al inicializar la bóveda cifrada")
        }
    }

    suspend fun openSession(): Result<VaultSession> = withContext(Dispatchers.IO) {
        runCatching {
            ensurePrivateDirectories()
            if (!sealedKeyFile.exists()) {
                initializeOrUnlock()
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

    suspend fun wipeTempFiles(): Int = withContext(Dispatchers.IO) {
        if (!tempDir.exists()) return@withContext 0
        var deleted = 0
        tempDir.listFiles()?.forEach { child ->
            if (child.deleteRecursively()) {
                deleted++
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
            VaultState.Error(error.message ?: "No se pudo restablecer la bóveda")
        }
    }

    private fun ensurePrivateDirectories() {
        if (!rootDir.exists()) {
            rootDir.mkdirs()
        }
        if (!tempDir.exists()) {
            tempDir.mkdirs()
        }
    }

    private fun buildUnlockedState(): VaultState.Unlocked {
        val tempCount = tempDir.listFiles()?.size ?: 0
        return VaultState.Unlocked(
            configFilePath = configFile.absolutePath,
            tempDirPath = tempDir.absolutePath,
            cipherProvider = cipher.providerName,
            configExists = configFile.exists(),
            configSizeBytes = if (configFile.exists()) configFile.length() else 0L,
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
