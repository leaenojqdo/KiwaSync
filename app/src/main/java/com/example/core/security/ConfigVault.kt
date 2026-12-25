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
    UNSUPPORTED_ENCRYPTED,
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
        val hasPreviousBackup: Boolean = false,
    ) : VaultState

    data class Corrupted(
        val message: String,
        val keyLost: Boolean,
    ) : VaultState

    data class Error(val message: String) : VaultState
}

sealed interface RcloneImportResult {
    data class Success(
        val remotes: List<ParsedRemoteHeader>,
        val sourceWasEncrypted: Boolean,
        val storedEncrypted: Boolean,
        val backupCreated: Boolean,
    ) : RcloneImportResult

    data class PasswordRequired(val message: String) : RcloneImportResult
    data class Failure(val reason: String) : RcloneImportResult
}

sealed interface RcloneExportResult {
    data class Success(
        val bytes: ByteArray,
        val encrypted: Boolean,
    ) : RcloneExportResult

    data class Failure(val reason: String) : RcloneExportResult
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
 * - Direct `rclone.conf` import/export is kept strictly distinct from KiwaSync's portable `.enc`
 *   vault backup (`PortableExportCipher`, PBKDF2 310k + AES-256-GCM).
 * - [inspectConfigEncryption] follows official `rclone/fs/config/crypt.go` header rules and never
 *   claims encryption if plaintext `[remote]` sections exist.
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

    private val previousBackupFile: File
        get() = File(rootDir, PREVIOUS_BACKUP_FILE_NAME)

    fun hasPreviousConfigBackup(): Boolean = previousBackupFile.exists() && previousBackupFile.length() > 0L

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
        val bytes = runCatching { configFile.readBytes() }.getOrElse { return ConfigEncryptionStatus.EMPTY }
        return when (RcloneConfigFormat.inspect(bytes)) {
            RcloneConfigKind.Empty -> ConfigEncryptionStatus.EMPTY
            RcloneConfigKind.EncryptedV0 -> ConfigEncryptionStatus.ENCRYPTED_BY_RCLONE
            is RcloneConfigKind.UnsupportedEncrypted -> ConfigEncryptionStatus.UNSUPPORTED_ENCRYPTED
            RcloneConfigKind.Plaintext -> ConfigEncryptionStatus.PLAINTEXT_WARNING
        }
    }

    /**
     * Validates and imports an official `rclone.conf` (plaintext or `RCLONE_ENCRYPT_V0:`).
     *
     * Guarantees:
     * - Never modifies existing `rclone.conf` if validation or decryption fails.
     * - Creates a private recoverable backup (`rclone.conf.prev.bak`) before replacing an existing config.
     * - Re-encrypts the validated configuration with KiwaSync's Keystore-sealed vault passphrase
     *   in official `RCLONE_ENCRYPT_V0:` format so `librclone` can load & refresh OAuth tokens seamlessly.
     * - Clears all sensitive byte/char buffers in `finally`.
     */
    suspend fun importRcloneConfig(
        rawBytes: ByteArray,
        userPassword: CharArray? = null,
        configCrypto: RcloneConfigCrypto,
        requireAtLeastOneRemote: Boolean = true,
    ): RcloneImportResult = withContext(Dispatchers.IO) {
        if (rawBytes.isEmpty()) {
            return@withContext RcloneImportResult.Failure("El archivo rclone.conf está vacío.")
        }
        if (rawBytes.size > RcloneConfigFormat.MAX_CONFIG_FILE_BYTES) {
            return@withContext RcloneImportResult.Failure("El archivo supera el límite máximo permitido (5 MiB).")
        }
        if (RcloneConfigFormat.isLikelyKiwaVaultBackup(rawBytes)) {
            return@withContext RcloneImportResult.Failure(
                "Este archivo es un respaldo propio de KiwaSync (.enc). Usa la opción «Importar respaldo KiwaSync».",
            )
        }

        val kind = RcloneConfigFormat.inspect(rawBytes)
        var plaintextBytes: ByteArray? = null
        var encryptedForVault: ByteArray? = null
        var backupCreated = false

        try {
            val sourceWasEncrypted = when (kind) {
                RcloneConfigKind.Empty -> {
                    return@withContext RcloneImportResult.Failure("El archivo rclone.conf está vacío o solo contiene comentarios.")
                }
                is RcloneConfigKind.UnsupportedEncrypted -> {
                    return@withContext RcloneImportResult.Failure(
                        "Formato de cifrado no compatible (${kind.header}). Actualiza KiwaSync/rclone para abrirlo.",
                    )
                }
                RcloneConfigKind.EncryptedV0 -> {
                    if (userPassword == null || userPassword.isEmpty() || userPassword.all { it.isWhitespace() }) {
                        return@withContext RcloneImportResult.PasswordRequired(
                            "Este rclone.conf está cifrado con rclone (RCLONE_ENCRYPT_V0). Introduce su contraseña para descifrarlo y validarlo.",
                        )
                    }
                    if (!configCrypto.isAvailable()) {
                        return@withContext RcloneImportResult.Failure(
                            "El motor nativo actualizado (librclone.aar) no está disponible para descifrar rclone.conf.",
                        )
                    }
                    val decrypted = configCrypto.decryptConfigV0(rawBytes, userPassword)
                    plaintextBytes = decrypted.getOrElse { err ->
                        return@withContext RcloneImportResult.Failure(
                            "No se pudo descifrar rclone.conf: ${LogSanitizer.sanitize(err.message ?: "contraseña incorrecta o archivo dañado.")}",
                        )
                    }
                    true
                }
                RcloneConfigKind.Plaintext -> {
                    plaintextBytes = rawBytes.copyOf()
                    false
                }
            }

            val validPlain = plaintextBytes
            val validation = RcloneConfigFormat.validatePlaintext(validPlain, requireAtLeastOneRemote)
            if (validation is RcloneConfigValidation.Invalid) {
                return@withContext RcloneImportResult.Failure(validation.reason)
            }
            val parsedRemotes = (validation as RcloneConfigValidation.Valid).remotes

            if (configCrypto.isAvailable()) {
                configCrypto.validateWithEngine(validPlain).onFailure { err ->
                    return@withContext RcloneImportResult.Failure(
                        "Sintaxis rechazada por rclone: ${LogSanitizer.sanitize(err.message ?: "INI inválido")}",
                    )
                }
            }

            if (!configCrypto.isAvailable()) {
                return@withContext RcloneImportResult.Failure(
                    "Se requiere librclone.aar con soporte de cifrado oficial para guardar rclone.conf protegido en la bóveda.",
                )
            }

            val session = openSession().getOrElse { err ->
                return@withContext RcloneImportResult.Failure(
                    "No se pudo abrir la bóveda cifrada: ${LogSanitizer.sanitize(err.message ?: "error de Keystore")}",
                )
            }

            encryptedForVault = session.use { s ->
                val vaultPass = s.copyPassphrase()
                try {
                    configCrypto.encryptConfigV0(validPlain, vaultPass).getOrElse { err ->
                        return@withContext RcloneImportResult.Failure(
                            "No se pudo proteger rclone.conf en la bóveda: ${LogSanitizer.sanitize(err.message ?: "error")}",
                        )
                    }
                } finally {
                    vaultPass.fill('\u0000')
                }
            }

            ensurePrivateDirectories()

            // Create recoverable backup of previous non-empty config before replacing
            if (configFile.exists() && configFile.length() > 0L) {
                val bakTmp = File(rootDir, "$PREVIOUS_BACKUP_FILE_NAME.tmp")
                bakTmp.writeBytes(configFile.readBytes())
                atomicReplace(bakTmp, previousBackupFile)
                backupCreated = true
            }

            val newTmp = File(rootDir, "$CONFIG_FILE_NAME.import.tmp")
            try {
                newTmp.writeBytes(encryptedForVault)
                atomicReplace(newTmp, configFile)
            } catch (writeErr: Exception) {
                newTmp.delete()
                if (backupCreated && previousBackupFile.exists()) {
                    runCatching { previousBackupFile.copyTo(configFile, overwrite = true) }
                }
                return@withContext RcloneImportResult.Failure(
                    "Error al escribir la configuración (se restauró la anterior): ${LogSanitizer.sanitize(writeErr.message ?: "error E/S")}",
                )
            }

            RcloneImportResult.Success(
                remotes = parsedRemotes,
                sourceWasEncrypted = sourceWasEncrypted,
                storedEncrypted = true,
                backupCreated = backupCreated,
            )
        } finally {
            plaintextBytes?.fill(0)
            encryptedForVault?.fill(0)
            userPassword?.fill('\u0000')
        }
    }

    /**
     * Exports a desktop-compatible official `rclone.conf` (never exports vault keys or Keystore metadata).
     *
     * - When [userPassword] is non-empty, encrypts output with official `RCLONE_ENCRYPT_V0:`.
     * - Plaintext export is ONLY permitted when [allowPlaintext] is explicitly `true`.
     */
    suspend fun exportRcloneConfig(
        userPassword: CharArray? = null,
        allowPlaintext: Boolean = false,
        configCrypto: RcloneConfigCrypto,
    ): RcloneExportResult = withContext(Dispatchers.IO) {
        if (!configFile.exists() || configFile.length() == 0L) {
            return@withContext RcloneExportResult.Failure("No hay configuración de rclone para exportar.")
        }

        val wantsEncryption = userPassword != null && userPassword.isNotEmpty()
        if (!wantsEncryption && !allowPlaintext) {
            return@withContext RcloneExportResult.Failure(
                "Debes indicar una contraseña para cifrar rclone.conf o confirmar exportación en texto plano.",
            )
        }
        if (wantsEncryption && userPassword.all { it.isWhitespace() }) {
            return@withContext RcloneExportResult.Failure("La contraseña no puede contener solo espacios.")
        }

        var currentBytes: ByteArray? = null
        var plaintextBytes: ByteArray? = null

        try {
            currentBytes = configFile.readBytes()
            val kind = RcloneConfigFormat.inspect(currentBytes)

            plaintextBytes = when (kind) {
                RcloneConfigKind.Empty -> {
                    return@withContext RcloneExportResult.Failure("La configuración actual está vacía.")
                }
                is RcloneConfigKind.UnsupportedEncrypted -> {
                    return@withContext RcloneExportResult.Failure("Formato de cifrado interno no compatible (${kind.header}).")
                }
                RcloneConfigKind.Plaintext -> currentBytes.copyOf()
                RcloneConfigKind.EncryptedV0 -> {
                    if (!configCrypto.isAvailable()) {
                        return@withContext RcloneExportResult.Failure(
                            "Se requiere librclone.aar actualizado para descifrar y re-exportar rclone.conf.",
                        )
                    }
                    val session = openSession().getOrElse { err ->
                        return@withContext RcloneExportResult.Failure(
                            "No se pudo abrir la bóveda cifrada: ${LogSanitizer.sanitize(err.message ?: "error")}",
                        )
                    }
                    session.use { s ->
                        val vaultPass = s.copyPassphrase()
                        try {
                            configCrypto.decryptConfigV0(currentBytes, vaultPass).getOrElse { err ->
                                return@withContext RcloneExportResult.Failure(
                                    "No se pudo descifrar la configuración activa: ${LogSanitizer.sanitize(err.message ?: "error")}",
                                )
                            }
                        } finally {
                            vaultPass.fill('\u0000')
                        }
                    }
                }
            }

            if (wantsEncryption) {
                if (!configCrypto.isAvailable()) {
                    return@withContext RcloneExportResult.Failure(
                        "Se requiere librclone.aar actualizado para exportar rclone.conf cifrado.",
                    )
                }
                val encryptedOut = configCrypto.encryptConfigV0(plaintextBytes, userPassword).getOrElse { err ->
                    return@withContext RcloneExportResult.Failure(
                        "Error al cifrar rclone.conf: ${LogSanitizer.sanitize(err.message ?: "error")}",
                    )
                }
                RcloneExportResult.Success(bytes = encryptedOut, encrypted = true)
            } else {
                RcloneExportResult.Success(bytes = plaintextBytes.copyOf(), encrypted = false)
            }
        } finally {
            currentBytes?.fill(0)
            plaintextBytes?.fill(0)
            userPassword?.fill('\u0000')
        }
    }

    /**
     * Restores the previous `rclone.conf` snapshot captured before the latest import.
     */
    suspend fun restorePreviousConfigBackup(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            check(previousBackupFile.exists() && previousBackupFile.length() > 0L) {
                "No existe una copia previa recuperable."
            }
            val tmp = File(rootDir, "$CONFIG_FILE_NAME.restore.tmp")
            tmp.writeBytes(previousBackupFile.readBytes())
            atomicReplace(tmp, configFile)
        }
    }

    /**
     * Exports the current `rclone.conf` encrypted with KiwaSync's own portable backup format
     * (PBKDF2WithHmacSHA256 310,000 iterations + AES-256-GCM).
     * Note: NOT compatible with desktop rclone; use [exportRcloneConfig] for desktop rclone.
     */
    suspend fun exportEncryptedBackup(
        passphrase: CharArray,
        decryptedConfigBytes: ByteArray? = null,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            runCatching {
                require(passphrase.size >= 8) { "La frase de paso debe tener al menos 8 caracteres" }
                val sourceBytes = decryptedConfigBytes ?: run {
                    if (!configFile.exists()) ByteArray(0) else configFile.readBytes()
                }
                PortableExportCipher.encryptWithPassphrase(sourceBytes, passphrase)
            }
        } finally {
            passphrase.fill('\u0000')
        }
    }

    /**
     * Imports a portable backup created by [exportEncryptedBackup].
     * Replaces `rclone.conf` atomically only after verifying the GCM authentication tag
     * and preserving a recoverable backup of the previous config.
     */
    suspend fun importEncryptedBackup(
        blob: ByteArray,
        passphrase: CharArray,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            runCatching {
                ensurePrivateDirectories()
                val plain = PortableExportCipher.decryptWithPassphrase(blob, passphrase)
                if (configFile.exists() && configFile.length() > 0L) {
                    val bakTmp = File(rootDir, "$PREVIOUS_BACKUP_FILE_NAME.tmp")
                    bakTmp.writeBytes(configFile.readBytes())
                    atomicReplace(bakTmp, previousBackupFile)
                }
                val tmp = File(rootDir, "$CONFIG_FILE_NAME.import.tmp")
                tmp.writeBytes(plain)
                atomicReplace(tmp, configFile)
                if (!sealedKeyFile.exists()) {
                    createNewSealedMasterKey()
                }
                plain
            }
        } finally {
            passphrase.fill('\u0000')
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

    private fun atomicReplace(tmp: File, target: File) {
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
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
            atomicReplace(tmp, sealedKeyFile)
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
            hasPreviousBackup = hasPreviousConfigBackup(),
        )
    }

    companion object {
        private const val RCLONE_DIR_NAME = "rclone"
        private const val CONFIG_FILE_NAME = "rclone.conf"
        private const val PREVIOUS_BACKUP_FILE_NAME = "rclone.conf.prev.bak"
        private const val TEMP_DIR_NAME = "temp"
        private const val SEALED_KEY_FILE_NAME = "vault.key.enc"
        private const val MASTER_KEY_BYTES = 32
    }
}
