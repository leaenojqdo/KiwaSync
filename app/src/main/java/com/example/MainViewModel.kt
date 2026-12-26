package com.example

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.diagnostics.DeviceSnapshot
import com.example.core.security.LogSanitizer
import com.example.core.security.ParsedRemoteHeader
import com.example.core.security.RcloneConfigFormat
import com.example.core.security.RcloneConfigKind
import com.example.core.security.RcloneConfigValidation
import com.example.core.security.RcloneExportResult
import com.example.core.security.RcloneImportResult
import com.example.core.security.VaultState
import com.example.core.storage.CacheManager
import com.example.core.storage.StorageBreakdown
import com.example.core.transfer.ConflictPolicy
import com.example.core.transfer.TransferState
import com.example.core.ui.FormatUtils
import com.example.core.ui.theme.ThemeMode
import com.example.core.update.UpdateStatus
import com.example.data.db.DiagnosticLogEntity
import com.example.data.preferences.AppPreferences
import java.io.File
import com.example.engine.EngineStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class QueueSummary(
    val pendingCount: Int = 0,
    val completedCount: Int = 0,
    val failedOrRetainedCount: Int = 0,
    val totalFreedBytes: Long = 0L,
)

sealed interface RcloneImportPrompt {
    data class NeedsPassword(
        val uri: Uri,
        val message: String,
    ) : RcloneImportPrompt

    data class ConfirmPlaintext(
        val uri: Uri,
        val remotes: List<ParsedRemoteHeader>,
        val hasExistingConfig: Boolean,
    ) : RcloneImportPrompt
}

@Immutable
data class MainUiState(
    val preferences: AppPreferences = AppPreferences(),
    val vaultState: VaultState = VaultState.Uninitialized,
    val engineStatus: EngineStatus = EngineStatus.Uninitialized,
    val diagnostics: DeviceSnapshot? = null,
    val queueSummary: QueueSummary = QueueSummary(),
    val updateStatus: UpdateStatus = UpdateStatus.Idle,
    val recentLogs: List<DiagnosticLogEntity> = emptyList(),
    val statusNotice: String? = null,
    val isVaultBusy: Boolean = false,
    val rcloneImportPrompt: RcloneImportPrompt? = null,
    val storageBreakdown: StorageBreakdown? = null,
)

class MainViewModel(
    private val container: KiwaSyncContainer,
) : ViewModel() {

    private val vaultStateFlow = MutableStateFlow<VaultState>(VaultState.Uninitialized)
    private val diagnosticsFlow = MutableStateFlow(container.deviceDiagnostics.captureSnapshot())
    private val updateStatusFlow = MutableStateFlow<UpdateStatus>(UpdateStatus.Idle)
    private val noticeFlow = MutableStateFlow<String?>(null)
    private val busyFlow = MutableStateFlow(false)
    private val rcloneImportPromptFlow = MutableStateFlow<RcloneImportPrompt?>(null)
    private val storageBreakdownFlow = MutableStateFlow<StorageBreakdown?>(null)

    private val queueSummaryFlow = combine(
        container.database.transferTaskDao().observeAll(),
        container.database.transferHistoryDao().observeTotalFreedBytes(),
    ) { tasks, freed ->
        var pending = 0
        var completed = 0
        var attention = 0
        tasks.forEach { t ->
            when (t.state) {
                TransferState.COMPLETED.name -> completed++
                TransferState.FAILED.name, TransferState.RETAINED.name -> attention++
                else -> pending++
            }
        }
        QueueSummary(
            pendingCount = pending,
            completedCount = completed,
            failedOrRetainedCount = attention,
            totalFreedBytes = freed,
        )
    }

    private val metaFlow = combine(
        queueSummaryFlow,
        updateStatusFlow,
        container.database.diagnosticLogDao().observeRecent(),
        combine(noticeFlow, busyFlow) { n, b -> n to b },
        combine(rcloneImportPromptFlow, storageBreakdownFlow) { p, s -> p to s },
    ) { queue, update, logs, (notice, busy), (prompt, storage) ->
        MetaBundle(queue, update, logs, notice, busy, prompt, storage)
    }

    val uiState: StateFlow<MainUiState> = combine(
        container.preferencesRepository.preferences,
        vaultStateFlow,
        container.rcloneEngine.status,
        diagnosticsFlow,
        metaFlow,
    ) { prefs, vault, engine, diag, meta ->
        MainUiState(
            preferences = prefs,
            vaultState = vault,
            engineStatus = engine,
            diagnostics = diag,
            queueSummary = meta.queue,
            updateStatus = meta.update,
            recentLogs = meta.logs,
            statusNotice = meta.notice,
            isVaultBusy = meta.busy,
            rcloneImportPrompt = meta.rcloneImportPrompt,
            storageBreakdown = meta.storageBreakdown,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(diagnostics = container.deviceDiagnostics.captureSnapshot()),
    )

    init {
        refreshAll()
    }

    fun refreshAll() {
        viewModelScope.launch {
            diagnosticsFlow.value = container.deviceDiagnostics.captureSnapshot()
            vaultStateFlow.value = container.configVault.inspectState()
            container.rcloneEngine.probeAvailability()
            refreshStorageBreakdownInternal()
        }
    }

    fun refreshStorageBreakdown() {
        viewModelScope.launch {
            refreshStorageBreakdownInternal()
        }
    }

    private suspend fun refreshStorageBreakdownInternal() {
        val prefs = container.preferencesRepository.preferences.first()
        val protectedPaths = collectProtectedTempPaths()
        storageBreakdownFlow.value = container.cacheManager.measureBreakdown(
            protectedPaths = protectedPaths,
            tempLimitMb = prefs.tempCacheLimitMb,
            lastCleanupEpochMs = prefs.lastCacheCleanupEpochMs,
        )
    }

    private suspend fun collectProtectedTempPaths(): Set<String> {
        val dbPaths = runCatching {
            container.database.transferTaskDao().getActiveStagedPaths().toSet()
        }.getOrDefault(emptySet())
        val activeDownloadPaths = runCatching {
            container.database.transferTaskDao().getInFlight()
                .asSequence()
                .filter { it.direction == "REMOTE_TO_LOCAL" && it.state == "UPLOADING" }
                .map { File(container.configVault.tempDir, "dl_${it.id}.part").canonicalPath }
                .toSet()
        }.getOrDefault(emptySet())
        val openPaths = container.activeTempRegistry.snapshotProtectedPaths()
        return dbPaths + activeDownloadPaths + openPaths
    }

    fun initializeOrVerifyVault() {
        viewModelScope.launch {
            busyFlow.value = true
            val result = container.configVault.initializeOrUnlock()
            vaultStateFlow.value = result
            noticeFlow.value = when (result) {
                is VaultState.Unlocked ->
                    "Bóveda verificada (${result.cipherProvider}, hardware=${if (result.hardwareBacked) "sí" else "software"})."
                is VaultState.Corrupted -> result.message
                is VaultState.Error -> "Error de bóveda: ${result.message}"
                VaultState.Uninitialized -> "La bóveda sigue sin inicializar."
            }
            busyFlow.value = false
        }
    }

    fun resetCorruptedVault() {
        viewModelScope.launch {
            busyFlow.value = true
            container.rcloneEngine.shutdown()
            vaultStateFlow.value = container.configVault.resetVault()
            noticeFlow.value = "Bóveda restablecida. Puedes inicializarla de nuevo o importar una copia cifrada."
            container.appendLog("WARN", "Vault", "Bóveda restablecida por el usuario.")
            busyFlow.value = false
        }
    }

    fun wipeInactiveTempFiles() {
        cleanTemporaryCachesNow(wipeAllInactive = true)
    }

    fun cleanTemporaryCachesNow(wipeAllInactive: Boolean = true) {
        viewModelScope.launch {
            busyFlow.value = true
            val prefs = container.preferencesRepository.preferences.first()
            val protectedPaths = collectProtectedTempPaths()
            val result = container.cacheManager.cleanupTemporaryCaches(
                maxTempBytes = prefs.tempCacheLimitMb * CacheManager.BYTES_PER_MIB,
                maxAgeMs = CacheManager.DEFAULT_MAX_AGE_MS,
                protectedPaths = protectedPaths,
                wipeAllInactive = wipeAllInactive,
            )
            container.preferencesRepository.setLastCacheCleanupEpochMs(result.timestampEpochMs)
            vaultStateFlow.value = container.configVault.inspectState()
            refreshStorageBreakdownInternal()
            noticeFlow.value = if (result.removedFiles == 0) {
                "No había archivos temporales inactivos (${result.skippedProtectedCount} protegidos)."
            } else {
                "Limpieza segura: ${result.removedFiles} temporales eliminados " +
                    "(${FormatUtils.formatBytes(result.freedBytes)} liberados, " +
                    "${result.skippedProtectedCount} protegidos)."
            }
            container.appendLog(
                level = "INFO",
                tag = "Cache",
                message = "Limpieza manual: ${result.removedFiles} eliminados, ${result.freedBytes} B liberados, ${result.skippedProtectedCount} protegidos.",
            )
            busyFlow.value = false
        }
    }

    fun dismissRcloneImportPrompt() {
        rcloneImportPromptFlow.value = null
    }

    /**
     * Step 1 of direct `rclone.conf` import via SAF: reads & classifies without modifying existing config.
     */
    fun inspectSelectedRcloneConfig(context: Context, sourceUri: Uri) {
        viewModelScope.launch {
            busyFlow.value = true
            val bytesRes = withContext(Dispatchers.IO) {
                readBoundedBytes(context, sourceUri, RcloneConfigFormat.MAX_CONFIG_FILE_BYTES)
            }
            bytesRes.fold(
                onSuccess = { bytes ->
                    try {
                        if (RcloneConfigFormat.isLikelyKiwaVaultBackup(bytes)) {
                            noticeFlow.value = "El archivo seleccionado parece un respaldo propio de KiwaSync (.enc), no un rclone.conf."
                            return@fold
                        }
                        when (val kind = RcloneConfigFormat.inspect(bytes)) {
                            RcloneConfigKind.Empty -> {
                                noticeFlow.value = "El archivo rclone.conf seleccionado está vacío."
                            }
                            is RcloneConfigKind.UnsupportedEncrypted -> {
                                noticeFlow.value = "Cifrado de rclone no compatible (${kind.header}). Actualiza KiwaSync."
                            }
                            RcloneConfigKind.EncryptedV0 -> {
                                rcloneImportPromptFlow.value = RcloneImportPrompt.NeedsPassword(
                                    uri = sourceUri,
                                    message = "Configuración cifrada por rclone (RCLONE_ENCRYPT_V0) detectada. Introduce su contraseña para descifrarla y guardarla protegida en la bóveda.",
                                )
                            }
                            RcloneConfigKind.Plaintext -> {
                                when (val valRes = RcloneConfigFormat.validatePlaintext(bytes, requireAtLeastOneRemote = true)) {
                                    is RcloneConfigValidation.Invalid -> {
                                        noticeFlow.value = "rclone.conf inválido: ${valRes.reason}"
                                        container.appendLog("WARN", "Config", "Importación rechazada: ${valRes.reason}")
                                    }
                                    is RcloneConfigValidation.Valid -> {
                                        val hasExisting = container.configVault.configFile.exists() &&
                                            container.configVault.configFile.length() > 0L
                                        rcloneImportPromptFlow.value = RcloneImportPrompt.ConfirmPlaintext(
                                            uri = sourceUri,
                                            remotes = valRes.remotes,
                                            hasExistingConfig = hasExisting,
                                        )
                                    }
                                }
                            }
                        }
                    } finally {
                        bytes.fill(0)
                    }
                },
                onFailure = { err ->
                    noticeFlow.value = "No se pudo leer rclone.conf: ${LogSanitizer.sanitize(err.message ?: "error")}"
                },
            )
            busyFlow.value = false
        }
    }

    /**
     * Step 2 of direct `rclone.conf` import: decrypts (if needed), validates, backs up previous config,
     * re-encrypts inside private vault with Keystore master passphrase, and reloads the native engine.
     */
    fun confirmImportRcloneConfig(context: Context, sourceUri: Uri, password: CharArray?) {
        rcloneImportPromptFlow.value = null
        viewModelScope.launch {
            busyFlow.value = true
            val bytesRes = withContext(Dispatchers.IO) {
                readBoundedBytes(context, sourceUri, RcloneConfigFormat.MAX_CONFIG_FILE_BYTES)
            }
            bytesRes.fold(
                onSuccess = { rawBytes ->
                    try {
                        val importRes = container.configVault.importRcloneConfig(
                            rawBytes = rawBytes,
                            userPassword = password,
                            configCrypto = container.rcloneConfigCrypto,
                            requireAtLeastOneRemote = true,
                        )
                        when (importRes) {
                            is RcloneImportResult.PasswordRequired -> {
                                rcloneImportPromptFlow.value = RcloneImportPrompt.NeedsPassword(sourceUri, importRes.message)
                            }
                            is RcloneImportResult.Failure -> {
                                noticeFlow.value = "Importación cancelada (configuración anterior conservada): ${importRes.reason}"
                                container.appendLog("WARN", "Config", "Fallo al importar rclone.conf: ${importRes.reason}")
                            }
                            is RcloneImportResult.Success -> {
                                val engineStatus = container.reloadEngineAfterConfigChange()
                                vaultStateFlow.value = container.configVault.inspectState()
                                val realRemotesNote = if (engineStatus is EngineStatus.Ready) {
                                    val rcRemotes = container.rcClient.listRemotes().getOrDefault(emptyList())
                                    "Motor ${engineStatus.rcloneVersion} recargado · ${rcRemotes.size} remotos leídos por RC."
                                } else {
                                    "Configuración guardada (${importRes.remotes.size} remotos validados). Motor: $engineStatus"
                                }
                                val backupNote = if (importRes.backupCreated) " Copia previa recuperable creada." else ""
                                noticeFlow.value = "rclone.conf importado y cifrado en la bóveda. $realRemotesNote$backupNote"
                                container.appendLog(
                                    "INFO",
                                    "Config",
                                    "rclone.conf importado (${importRes.remotes.size} remotos, origenCifrado=${importRes.sourceWasEncrypted}).",
                                )
                            }
                        }
                    } finally {
                        rawBytes.fill(0)
                    }
                },
                onFailure = { err ->
                    password?.fill('\u0000')
                    noticeFlow.value = "Error al leer rclone.conf: ${LogSanitizer.sanitize(err.message ?: "fallo")}"
                },
            )
            busyFlow.value = false
        }
    }

    /**
     * Exports a desktop-compatible official `rclone.conf` via SAF (encrypted with `RCLONE_ENCRYPT_V0:`
     * or plaintext only when [allowPlaintext] is explicitly confirmed by the user).
     */
    fun exportRcloneConfigToSaf(
        context: Context,
        destUri: Uri,
        password: CharArray?,
        allowPlaintext: Boolean,
    ) {
        viewModelScope.launch {
            busyFlow.value = true
            val exportRes = container.configVault.exportRcloneConfig(
                userPassword = password,
                allowPlaintext = allowPlaintext,
                configCrypto = container.rcloneConfigCrypto,
            )
            when (exportRes) {
                is RcloneExportResult.Failure -> {
                    noticeFlow.value = "Exportación fallida: ${exportRes.reason}"
                    container.appendLog("WARN", "Config", "Fallo al exportar rclone.conf: ${exportRes.reason}")
                }
                is RcloneExportResult.Success -> {
                    val written = withContext(Dispatchers.IO) {
                        try {
                            runCatching {
                                context.contentResolver.openOutputStream(destUri)?.use { out ->
                                    out.write(exportRes.bytes)
                                    out.flush()
                                } ?: error("No se pudo abrir flujo de escritura SAF")
                            }
                        } finally {
                            exportRes.bytes.fill(0)
                        }
                    }
                    noticeFlow.value = written.fold(
                        onSuccess = {
                            if (exportRes.encrypted) {
                                "rclone.conf exportado cifrado (RCLONE_ENCRYPT_V0, compatible con rclone de escritorio)."
                            } else {
                                "rclone.conf exportado SIN CIFRAR. Protégelo y bórralo cuando ya no lo necesites."
                            }
                        },
                        onFailure = {
                            "Error al guardar rclone.conf: ${LogSanitizer.sanitize(it.message ?: "fallo")}"
                        },
                    )
                    if (written.isSuccess) {
                        container.appendLog("INFO", "Config", "rclone.conf exportado (cifrado=${exportRes.encrypted}).")
                    }
                }
            }
            busyFlow.value = false
        }
    }

    fun restorePreviousRcloneConfig() {
        viewModelScope.launch {
            busyFlow.value = true
            container.configVault.restorePreviousConfigBackup().fold(
                onSuccess = {
                    val engineStatus = container.reloadEngineAfterConfigChange()
                    vaultStateFlow.value = container.configVault.inspectState()
                    val detail = if (engineStatus is EngineStatus.Ready) {
                        "Motor ${engineStatus.rcloneVersion} recargado."
                    } else {
                        "Motor pendiente de enlace."
                    }
                    noticeFlow.value = "Configuración anterior restaurada correctamente. $detail"
                    container.appendLog("INFO", "Config", "Se restauró rclone.conf desde la copia previa.")
                },
                onFailure = { err ->
                    noticeFlow.value = "No se pudo restaurar la copia previa: ${LogSanitizer.sanitize(err.message ?: "error")}"
                },
            )
            busyFlow.value = false
        }
    }

    fun exportVaultBackup(context: Context, destUri: Uri, passphrase: CharArray) {
        viewModelScope.launch {
            busyFlow.value = true
            val encrypted = container.configVault.exportEncryptedBackup(passphrase)
            passphrase.fill('\u0000')
            encrypted.fold(
                onSuccess = { blob ->
                    val written = withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openOutputStream(destUri)?.use { it.write(blob) }
                                ?: error("No se pudo abrir flujo de escritura")
                        }
                    }
                    noticeFlow.value = written.fold(
                        onSuccess = { "Respaldo cifrado de KiwaSync exportado (AES-256-GCM + PBKDF2)." },
                        onFailure = { "Error al guardar respaldo: ${LogSanitizer.sanitize(it.message ?: "fallo")}" },
                    )
                },
                onFailure = { err ->
                    noticeFlow.value = "Error al cifrar respaldo: ${LogSanitizer.sanitize(err.message ?: "fallo")}"
                },
            )
            busyFlow.value = false
        }
    }

    fun importVaultBackup(context: Context, sourceUri: Uri, passphrase: CharArray) {
        viewModelScope.launch {
            busyFlow.value = true
            val blobRes = withContext(Dispatchers.IO) {
                readBoundedBytes(context, sourceUri, RcloneConfigFormat.MAX_CONFIG_FILE_BYTES)
            }
            blobRes.fold(
                onSuccess = { blob ->
                    val imported = container.configVault.importEncryptedBackup(blob, passphrase)
                    passphrase.fill('\u0000')
                    imported.fold(
                        onSuccess = {
                            container.reloadEngineAfterConfigChange()
                            vaultStateFlow.value = container.configVault.inspectState()
                            noticeFlow.value = "Respaldo KiwaSync importado y verificado correctamente."
                        },
                        onFailure = { err ->
                            noticeFlow.value = "No se pudo descifrar el respaldo: ${LogSanitizer.sanitize(err.message ?: "clave incorrecta o archivo dañado")}"
                        },
                    )
                },
                onFailure = { err ->
                    passphrase.fill('\u0000')
                    noticeFlow.value = "Error al leer respaldo: ${LogSanitizer.sanitize(err.message ?: "fallo")}"
                },
            )
            busyFlow.value = false
        }
    }

    private fun readBoundedBytes(context: Context, uri: Uri, maxBytes: Int): Result<ByteArray> = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(16 * 1024)
            val out = java.io.ByteArrayOutputStream()
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                if (total > maxBytes) {
                    throw IllegalArgumentException("El archivo supera el tamaño máximo permitido (${maxBytes / (1024 * 1024)} MiB).")
                }
                out.write(buf, 0, read)
            }
            buf.fill(0)
            out.toByteArray()
        } ?: error("No se pudo abrir el archivo seleccionado mediante SAF.")
    }

    fun probeOrInitializeEngine() {
        viewModelScope.launch {
            busyFlow.value = true
            val result = container.ensureEngineReady()
            vaultStateFlow.value = container.configVault.inspectState()
            noticeFlow.value = when (result) {
                is EngineStatus.Ready -> "Motor real activo: ${result.rcloneVersion} (envShim=${result.hasEnvShim})."
                is EngineStatus.NotBundled -> "app/libs/librclone.aar aún no está incluido en esta compilación."
                is EngineStatus.Error -> result.message
                else -> "Estado del motor actualizado."
            }
            busyFlow.value = false
        }
    }

    fun checkUpdates() {
        viewModelScope.launch {
            updateStatusFlow.value = UpdateStatus.Checking
            updateStatusFlow.value = container.updateChecker.checkLatestRelease()
        }
    }

    fun downloadAndInstallUpdate(status: UpdateStatus.Available) {
        val url = status.apkDownloadUrl ?: run {
            updateStatusFlow.value = UpdateStatus.Error("La release no incluye un APK instalable.")
            return
        }
        val name = status.apkFileName ?: "kiwasync-${status.latestVersion}.apk"
        viewModelScope.launch {
            updateStatusFlow.value = UpdateStatus.Downloading(0)
            val result = container.updateChecker.downloadApk(url, name, status.latestVersion) { pct ->
                updateStatusFlow.value = UpdateStatus.Downloading(pct)
            }
            updateStatusFlow.value = result
            if (result is UpdateStatus.ReadyToInstall) {
                installReadyUpdate(result)
            }
        }
    }

    fun installReadyUpdate(ready: UpdateStatus.ReadyToInstall) {
        container.updateChecker.launchSystemInstaller(ready.apkFile).onFailure { err ->
            noticeFlow.value = err.message
        }
    }

    fun clearLogs() {
        viewModelScope.launch {
            container.database.diagnosticLogDao().clearAll()
        }
    }

    fun setThemeMode(mode: ThemeMode) = viewModelScope.launch {
        container.preferencesRepository.setThemeMode(mode)
    }

    fun setReduceMotion(enabled: Boolean) = viewModelScope.launch {
        container.preferencesRepository.setReduceMotion(enabled)
    }

    fun setMaxConcurrentTransfers(count: Int) = viewModelScope.launch {
        container.preferencesRepository.setMaxConcurrentTransfers(count)
    }

    fun setBandwidthLimitMbPerSec(limit: Int) = viewModelScope.launch {
        container.preferencesRepository.setBandwidthLimitMbPerSec(limit)
    }

    fun setUnmeteredOnly(enabled: Boolean) = viewModelScope.launch {
        container.preferencesRepository.setUnmeteredNetworkOnly(enabled)
    }

    fun setRequireBatteryNotLow(enabled: Boolean) = viewModelScope.launch {
        container.preferencesRepository.setRequireBatteryNotLow(enabled)
    }

    fun setDefaultConflictPolicy(policy: ConflictPolicy) = viewModelScope.launch {
        container.preferencesRepository.setDefaultConflictPolicy(policy)
    }

    fun setVerifyWithHashByDefault(enabled: Boolean) = viewModelScope.launch {
        container.preferencesRepository.setVerifyWithHashByDefault(enabled)
    }

    fun setKeepOriginalsByDefault(enabled: Boolean) = viewModelScope.launch {
        container.preferencesRepository.setKeepOriginalsByDefault(enabled)
    }

    fun setTempCacheLimitMb(limitMb: Int) = viewModelScope.launch {
        container.preferencesRepository.setTempCacheLimitMb(limitMb)
        refreshStorageBreakdownInternal()
    }

    fun setAutoCacheCleanupEnabled(enabled: Boolean) = viewModelScope.launch {
        container.preferencesRepository.setAutoCacheCleanupEnabled(enabled)
    }

    private data class MetaBundle(
        val queue: QueueSummary,
        val update: UpdateStatus,
        val logs: List<DiagnosticLogEntity>,
        val notice: String?,
        val busy: Boolean,
        val rcloneImportPrompt: RcloneImportPrompt?,
        val storageBreakdown: StorageBreakdown?,
    )

    companion object {
        fun factory(container: KiwaSyncContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    MainViewModel(container) as T
            }
    }
}
