package com.example

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.diagnostics.DeviceDiagnostics
import com.example.core.diagnostics.DeviceSnapshot
import com.example.core.security.ConfigVault
import com.example.core.security.VaultState
import com.example.core.ui.theme.ThemeMode
import com.example.data.preferences.AppPreferences
import com.example.data.preferences.AppPreferencesRepository
import com.example.engine.EngineStatus
import com.example.engine.RcloneEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@Immutable
data class MainUiState(
    val preferences: AppPreferences = AppPreferences(),
    val vaultState: VaultState = VaultState.Uninitialized,
    val engineStatus: EngineStatus = EngineStatus.Uninitialized,
    val diagnostics: DeviceSnapshot? = null,
    val statusNotice: String? = null,
    val isVaultBusy: Boolean = false,
)

class MainViewModel(
    private val preferencesRepository: AppPreferencesRepository,
    private val configVault: ConfigVault,
    private val rcloneEngine: RcloneEngine,
    private val deviceDiagnostics: DeviceDiagnostics,
) : ViewModel() {

    private val vaultStateFlow = MutableStateFlow<VaultState>(VaultState.Uninitialized)
    private val diagnosticsFlow = MutableStateFlow(deviceDiagnostics.captureSnapshot())
    private val noticeFlow = MutableStateFlow<String?>(null)
    private val busyFlow = MutableStateFlow(false)

    val uiState: StateFlow<MainUiState> = combine(
        preferencesRepository.preferences,
        vaultStateFlow,
        rcloneEngine.status,
        diagnosticsFlow,
        combine(noticeFlow, busyFlow) { notice, busy -> notice to busy },
    ) { prefs, vault, engine, diag, (notice, busy) ->
        MainUiState(
            preferences = prefs,
            vaultState = vault,
            engineStatus = engine,
            diagnostics = diag,
            statusNotice = notice,
            isVaultBusy = busy,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(diagnostics = deviceDiagnostics.captureSnapshot()),
    )

    init {
        refreshAll()
    }

    fun refreshAll() {
        viewModelScope.launch {
            diagnosticsFlow.value = deviceDiagnostics.captureSnapshot()
            vaultStateFlow.value = configVault.inspectState()
            rcloneEngine.probeAvailability()
        }
    }

    fun initializeOrVerifyVault() {
        viewModelScope.launch {
            busyFlow.value = true
            val result = configVault.initializeOrUnlock()
            vaultStateFlow.value = result
            noticeFlow.value = when (result) {
                is VaultState.Unlocked -> "Bóveda cifrada verificada mediante ${result.cipherProvider}."
                is VaultState.Error -> "Error de bóveda: ${result.message}"
                VaultState.Uninitialized -> "La bóveda sigue sin inicializar."
            }
            busyFlow.value = false
        }
    }

    fun wipeTempDirectory() {
        viewModelScope.launch {
            busyFlow.value = true
            val removed = configVault.wipeTempFiles()
            vaultStateFlow.value = configVault.inspectState()
            noticeFlow.value = if (removed == 0) {
                "Directorio temporal limpio (0 elementos)."
            } else {
                "Limpieza completada: $removed elementos temporales eliminados."
            }
            busyFlow.value = false
        }
    }

    fun probeOrInitializeEngine() {
        viewModelScope.launch {
            busyFlow.value = true
            val probe = rcloneEngine.probeAvailability()
            if (probe is EngineStatus.Uninitialized) {
                val vault = configVault.initializeOrUnlock()
                vaultStateFlow.value = vault
                if (vault is VaultState.Unlocked) {
                    val engine = rcloneEngine.initialize(vault.configFilePath)
                    noticeFlow.value = when (engine) {
                        is EngineStatus.Ready -> "Motor rclone inicializado correctamente."
                        is EngineStatus.Error -> engine.message
                        else -> "Estado del motor actualizado."
                    }
                }
            } else if (probe is EngineStatus.NotBundled) {
                noticeFlow.value = "librclone.aar no está incluido en esta compilación todavía (Etapa 2)."
            }
            busyFlow.value = false
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            preferencesRepository.setThemeMode(mode)
        }
    }

    fun setReduceMotion(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setReduceMotion(enabled)
        }
    }

    fun setMaxConcurrentTransfers(count: Int) {
        viewModelScope.launch {
            preferencesRepository.setMaxConcurrentTransfers(count)
        }
    }

    fun clearNotice() {
        noticeFlow.value = null
    }

    companion object {
        fun factory(container: KiwaSyncContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return MainViewModel(
                        preferencesRepository = container.preferencesRepository,
                        configVault = container.configVault,
                        rcloneEngine = container.rcloneEngine,
                        deviceDiagnostics = container.deviceDiagnostics,
                    ) as T
                }
            }
    }
}
