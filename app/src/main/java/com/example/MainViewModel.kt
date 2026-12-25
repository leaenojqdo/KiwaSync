package com.example

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.diagnostics.DeviceSnapshot
import com.example.core.security.LogSanitizer
import com.example.core.security.VaultState
import com.example.core.transfer.ConflictPolicy
import com.example.core.transfer.TransferState
import com.example.core.ui.theme.ThemeMode
import com.example.core.update.UpdateStatus
import com.example.data.db.DiagnosticLogEntity
import com.example.data.preferences.AppPreferences
import com.example.engine.EngineStatus
import kotlinx.coroutines.Dispatchers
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
)

class MainViewModel(
    private val container: KiwaSyncContainer,
) : ViewModel() {

    private val vaultStateFlow = MutableStateFlow<VaultState>(VaultState.Uninitialized)
    private val diagnosticsFlow = MutableStateFlow(container.deviceDiagnostics.captureSnapshot())
    private val updateStatusFlow = MutableStateFlow<UpdateStatus>(UpdateStatus.Idle)
    private val noticeFlow = MutableStateFlow<String?>(null)
    private val busyFlow = MutableStateFlow(false)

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
    ) { queue, update, logs, (notice, busy) ->
        MetaBundle(queue, update, logs, notice, busy)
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
        }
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
        viewModelScope.launch {
            busyFlow.value = true
            val protectedPaths = container.database.transferTaskDao().getActiveStagedPaths().toSet()
            val removed = container.configVault.wipeTempFiles(protectedPaths)
            vaultStateFlow.value = container.configVault.inspectState()
            noticeFlow.value = if (removed == 0) {
                "No había archivos temporales inactivos (${protectedPaths.size} protegidos)."
            } else {
                "Limpieza segura: $removed temporales eliminados (${protectedPaths.size} activos protegidos)."
            }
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
                        onSuccess = { "Respaldo cifrado exportado correctamente (AES-256-GCM + PBKDF2)." },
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
                runCatching {
                    context.contentResolver.openInputStream(sourceUri)?.use { it.readBytes() }
                        ?: error("No se pudo leer el archivo seleccionado")
                }
            }
            blobRes.fold(
                onSuccess = { blob ->
                    val imported = container.configVault.importEncryptedBackup(blob, passphrase)
                    passphrase.fill('\u0000')
                    imported.fold(
                        onSuccess = {
                            vaultStateFlow.value = container.configVault.inspectState()
                            noticeFlow.value = "Respaldo importado y verificado correctamente."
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

    private data class MetaBundle(
        val queue: QueueSummary,
        val update: UpdateStatus,
        val logs: List<DiagnosticLogEntity>,
        val notice: String?,
        val busy: Boolean,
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
