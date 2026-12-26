package com.example.feature.servers

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.KiwaSyncContainer
import com.example.core.security.LogSanitizer
import com.example.core.serve.LocalServerConfig
import com.example.core.serve.LocalServerRuntimeInfo
import com.example.core.serve.LocalServerState
import com.example.core.serve.NetworkAddressProvider
import com.example.core.serve.ServeTargetMode
import com.example.core.serve.ServerProtocol
import com.example.core.serve.ServerSource
import com.example.core.serve.ServerValidator
import com.example.core.serve.VfsCachePreset
import com.example.engine.EngineStatus
import com.example.engine.RemoteEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@Immutable
data class RemoteOptionItem(
    val name: String,
    val type: String,
)

@Immutable
data class FolderPickerState(
    val remoteName: String,
    val currentPath: String = "",
    val entries: List<RemoteEntry> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val targetSourceIndex: Int? = null,
)

@Immutable
data class ServerEditorState(
    val isEditing: Boolean = false,
    val serverId: Long = 0L,
    val name: String = "",
    val protocol: ServerProtocol = ServerProtocol.WEBDAV,
    val targetMode: ServeTargetMode = ServeTargetMode.SINGLE_REMOTE,
    val remoteName: String = "",
    val remotePath: String = "",
    val sources: List<ServerSource> = emptyList(),
    val listenAddress: String = LocalServerConfig.DEFAULT_LISTEN_ADDRESS,
    val portText: String = ServerProtocol.WEBDAV.defaultPort.toString(),
    val readOnly: Boolean = true,
    val authEnabled: Boolean = false,
    val authUsername: String = "",
    val passwordInput: String = "",
    val hasStoredPassword: Boolean = false,
    val clearStoredPassword: Boolean = false,
    val vfsCachePreset: VfsCachePreset = VfsCachePreset.STREAM_OFF,
    val validationErrors: List<String> = emptyList(),
    val validationWarnings: List<String> = emptyList(),
    val isSaving: Boolean = false,
) {
    fun toCandidateConfig(): LocalServerConfig = LocalServerConfig(
        id = serverId,
        name = name,
        protocol = protocol,
        targetMode = targetMode,
        remoteName = remoteName,
        remotePath = remotePath,
        sources = sources,
        listenAddress = listenAddress,
        port = portText.toIntOrNull() ?: -1,
        readOnly = readOnly,
        authEnabled = authEnabled,
        authUsername = authUsername,
        hasStoredPassword = hasStoredPassword && !clearStoredPassword,
        vfsCachePreset = vfsCachePreset,
    )
}

@Immutable
data class ServersUiState(
    val engineStatus: EngineStatus = EngineStatus.Uninitialized,
    val supportedProtocols: Set<String> = emptySet(),
    val capabilityError: String? = null,
    val servers: List<LocalServerConfig> = emptyList(),
    val runtimeStates: Map<Long, LocalServerRuntimeInfo> = emptyMap(),
    val remotes: List<RemoteOptionItem> = emptyList(),
    val lanAddresses: List<String> = emptyList(),
    val isRefreshing: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    val editor: ServerEditorState? = null,
    val folderPicker: FolderPickerState? = null,
) {
    val activeCount: Int
        get() = runtimeStates.values.count { it.state == LocalServerState.RUNNING }
}

class ServersViewModel(
    private val container: KiwaSyncContainer,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ServersUiState())
    val uiState: StateFlow<ServersUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            container.rcloneEngine.status.collect { eng ->
                _uiState.update { it.copy(engineStatus = eng) }
            }
        }
        viewModelScope.launch {
            container.localServerRepository.observeServers().collect { list ->
                _uiState.update { it.copy(servers = list) }
            }
        }
        viewModelScope.launch {
            container.localServerManager.runtimeStates.collect { states ->
                _uiState.update { it.copy(runtimeStates = states) }
            }
        }
        viewModelScope.launch {
            container.localServerManager.supportedProtocols.collect { protos ->
                _uiState.update { it.copy(supportedProtocols = protos) }
            }
        }
        viewModelScope.launch {
            container.localServerManager.serveCapabilityError.collect { capErr ->
                _uiState.update { it.copy(capabilityError = capErr) }
            }
        }
        viewModelScope.launch {
            var lastRev = container.configRevision.value
            container.configRevision.collect { rev ->
                if (rev != lastRev) {
                    lastRev = rev
                    refreshAll()
                }
            }
        }
        refreshAll()
    }

    fun refreshAll() {
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true, lanAddresses = NetworkAddressProvider.getLocalIpv4Addresses()) }
            val eng = container.ensureEngineReady()
            container.localServerManager.refreshCapabilities()
            container.localServerManager.reconcileWithEngine()

            val remotes = if (eng is EngineStatus.Ready) {
                val dump = container.rcClient.dumpConfig().getOrDefault(emptyMap())
                val names = container.rcClient.listRemotes().getOrDefault(emptyList())
                names.map { name ->
                    RemoteOptionItem(
                        name = name,
                        type = dump[name]?.get("type").orEmpty().ifBlank { "desconocido" },
                    )
                }
            } else {
                emptyList()
            }

            _uiState.update {
                it.copy(
                    engineStatus = eng,
                    remotes = remotes,
                    isRefreshing = false,
                    lanAddresses = NetworkAddressProvider.getLocalIpv4Addresses(),
                )
            }
        }
    }

    fun openCreateEditor() {
        val existingPorts = _uiState.value.servers.map { it.port }.toSet()
        val defaultPort = generateSequence(ServerProtocol.WEBDAV.defaultPort) { it + 1 }
            .firstOrNull { it !in existingPorts && it <= ServerValidator.MAX_PORT }
            ?: ServerProtocol.WEBDAV.defaultPort
        val firstRemote = _uiState.value.remotes.firstOrNull()?.name.orEmpty()
        val initial = ServerEditorState(
            isEditing = false,
            protocol = ServerProtocol.WEBDAV,
            targetMode = ServeTargetMode.SINGLE_REMOTE,
            remoteName = firstRemote,
            listenAddress = LocalServerConfig.DEFAULT_LISTEN_ADDRESS,
            portText = defaultPort.toString(),
            readOnly = true,
            authEnabled = false,
            vfsCachePreset = VfsCachePreset.STREAM_OFF,
        )
        _uiState.update {
            it.copy(
                lanAddresses = NetworkAddressProvider.getLocalIpv4Addresses(),
                editor = withLiveValidation(initial),
                error = null,
                message = null,
            )
        }
    }

    fun openEditEditor(config: LocalServerConfig) {
        val initial = ServerEditorState(
            isEditing = true,
            serverId = config.id,
            name = config.name,
            protocol = config.protocol,
            targetMode = config.targetMode,
            remoteName = config.remoteName,
            remotePath = config.remotePath,
            sources = config.sources,
            listenAddress = config.listenAddress,
            portText = config.port.toString(),
            readOnly = config.effectiveReadOnly,
            authEnabled = config.authEnabled,
            authUsername = config.authUsername,
            hasStoredPassword = config.hasStoredPassword,
            vfsCachePreset = config.vfsCachePreset,
        )
        _uiState.update {
            it.copy(
                lanAddresses = NetworkAddressProvider.getLocalIpv4Addresses(),
                editor = withLiveValidation(initial),
                error = null,
                message = null,
            )
        }
    }

    fun dismissEditor() {
        _uiState.update { it.copy(editor = null, folderPicker = null) }
    }

    fun updateEditor(transform: (ServerEditorState) -> ServerEditorState) {
        _uiState.update { state ->
            val current = state.editor ?: return@update state
            state.copy(editor = withLiveValidation(transform(current)))
        }
    }

    fun addGroupingSource() {
        val firstRemote = _uiState.value.remotes.firstOrNull()?.name.orEmpty()
        updateEditor { ed ->
            val nextIndex = ed.sources.size + 1
            ed.copy(
                sources = ed.sources + ServerSource(
                    mountName = "Carpeta$nextIndex",
                    remoteName = firstRemote,
                    remotePath = "",
                ),
            )
        }
    }

    fun updateGroupingSource(index: Int, transform: (ServerSource) -> ServerSource) {
        updateEditor { ed ->
            if (index !in ed.sources.indices) return@updateEditor ed
            val mutable = ed.sources.toMutableList()
            mutable[index] = transform(mutable[index])
            ed.copy(sources = mutable)
        }
    }

    fun removeGroupingSource(index: Int) {
        updateEditor { ed ->
            if (index !in ed.sources.indices) return@updateEditor ed
            ed.copy(sources = ed.sources.toMutableList().apply { removeAt(index) })
        }
    }

    fun openFolderPicker(remoteName: String, path: String = "", targetSourceIndex: Int? = null) {
        val cleanRemote = remoteName.trim().trimEnd(':')
        if (cleanRemote.isBlank()) return
        if (_uiState.value.engineStatus !is EngineStatus.Ready) {
            _uiState.update { it.copy(error = "El motor rclone debe estar listo para explorar carpetas remotas.") }
            return
        }
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    folderPicker = FolderPickerState(
                        remoteName = cleanRemote,
                        currentPath = path.trimStart('/'),
                        isLoading = true,
                        targetSourceIndex = targetSourceIndex,
                    ),
                )
            }
            container.rcClient.list(cleanRemote, path.trimStart('/'), recursive = false, showHash = false).fold(
                onSuccess = { entries ->
                    val dirs = entries.filter { it.isDir }
                    _uiState.update {
                        it.copy(
                            folderPicker = FolderPickerState(
                                remoteName = cleanRemote,
                                currentPath = path.trimStart('/'),
                                entries = dirs,
                                isLoading = false,
                                targetSourceIndex = targetSourceIndex,
                            ),
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            folderPicker = FolderPickerState(
                                remoteName = cleanRemote,
                                currentPath = path.trimStart('/'),
                                isLoading = false,
                                error = LogSanitizer.sanitize(err.message ?: "No se pudieron listar carpetas."),
                                targetSourceIndex = targetSourceIndex,
                            ),
                        )
                    }
                },
            )
        }
    }

    fun confirmPickedFolder() {
        val picker = _uiState.value.folderPicker ?: return
        val idx = picker.targetSourceIndex
        if (idx == null) {
            updateEditor { it.copy(remoteName = picker.remoteName, remotePath = picker.currentPath) }
        } else {
            updateGroupingSource(idx) { src ->
                val suggestedMount = picker.currentPath.substringAfterLast('/').takeIf { it.isNotBlank() } ?: src.mountName
                src.copy(remoteName = picker.remoteName, remotePath = picker.currentPath, mountName = suggestedMount)
            }
        }
        _uiState.update { it.copy(folderPicker = null) }
    }

    fun dismissFolderPicker() {
        _uiState.update { it.copy(folderPicker = null) }
    }

    fun saveEditor() {
        val current = _uiState.value.editor ?: return
        val validated = withLiveValidation(current)
        if (validated.validationErrors.isNotEmpty()) {
            _uiState.update { it.copy(editor = validated) }
            return
        }

        val passChars = if (validated.authEnabled && validated.passwordInput.isNotEmpty()) {
            validated.passwordInput.toCharArray()
        } else {
            null
        }

        viewModelScope.launch {
            _uiState.update { it.copy(editor = validated.copy(isSaving = true)) }
            val candidate = validated.toCandidateConfig()
            val saveRes = container.localServerRepository.saveServer(
                config = candidate,
                newPassword = passChars,
                clearPassword = validated.clearStoredPassword || !validated.authEnabled,
            )
            saveRes.fold(
                onSuccess = { savedId ->
                    val restartRes = if (validated.isEditing) {
                        container.localServerManager.restartIfRunning(savedId)
                    } else {
                        Result.success(Unit)
                    }
                    val statusMsg = if (restartRes.isSuccess) {
                        "Servidor '${candidate.name.trim()}' guardado."
                    } else {
                        "Guardado, pero falló el reinicio: ${LogSanitizer.sanitize(restartRes.exceptionOrNull()?.message.orEmpty())}"
                    }
                    _uiState.update { it.copy(editor = null, message = statusMsg, error = null) }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            editor = validated.copy(
                                isSaving = false,
                                validationErrors = listOf(LogSanitizer.sanitize(err.message ?: "No se pudo guardar el servidor.")),
                            ),
                        )
                    }
                },
            )
        }
    }

    fun startServer(serverId: Long) {
        viewModelScope.launch {
            _uiState.update { it.copy(message = null, error = null) }
            container.localServerManager.startServer(serverId).fold(
                onSuccess = { info ->
                    val url = info.accessUrls.firstOrNull() ?: info.boundAddress.orEmpty()
                    _uiState.update { it.copy(message = "Servidor activo en $url") }
                },
                onFailure = { err ->
                    _uiState.update { it.copy(error = LogSanitizer.sanitize(err.message ?: "No se pudo iniciar el servidor.")) }
                },
            )
        }
    }

    fun stopServer(serverId: Long) {
        viewModelScope.launch {
            _uiState.update { it.copy(message = null, error = null) }
            container.localServerManager.stopServer(serverId).fold(
                onSuccess = { _uiState.update { it.copy(message = "Servidor detenido.") } },
                onFailure = { err -> _uiState.update { it.copy(error = LogSanitizer.sanitize(err.message ?: "Aviso al detener servidor.")) } },
            )
        }
    }

    fun stopAllServers() {
        viewModelScope.launch {
            _uiState.update { it.copy(message = null, error = null) }
            container.localServerManager.stopAllServers().fold(
                onSuccess = { _uiState.update { it.copy(message = "Todos los servidores locales se han detenido.") } },
                onFailure = { err -> _uiState.update { it.copy(error = LogSanitizer.sanitize(err.message ?: "Aviso al detener servidores.")) } },
            )
        }
    }

    fun deleteServer(serverId: Long) {
        viewModelScope.launch {
            container.localServerManager.deleteServer(serverId)
            _uiState.update { it.copy(message = "Servidor eliminado.") }
        }
    }

    fun notifyCopiedUrl(url: String) {
        _uiState.update { it.copy(message = "URL copiada: $url") }
    }

    private fun withLiveValidation(editor: ServerEditorState): ServerEditorState {
        val candidate = editor.toCandidateConfig()
        val pendingPass = if (editor.authEnabled && editor.passwordInput.isNotEmpty()) {
            editor.passwordInput.toCharArray()
        } else {
            null
        }
        val remotesSet = _uiState.value.remotes.map { it.name }.toSet().takeIf { it.isNotEmpty() }
        val result = try {
            ServerValidator.validate(
                candidate = candidate,
                existingServers = _uiState.value.servers,
                pendingPassword = pendingPass,
                availableRemotes = remotesSet,
            )
        } finally {
            pendingPass?.fill('\u0000')
        }
        return editor.copy(
            validationErrors = result.errors,
            validationWarnings = result.warnings,
        )
    }

    companion object {
        fun factory(container: KiwaSyncContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    ServersViewModel(container) as T
            }
    }
}
