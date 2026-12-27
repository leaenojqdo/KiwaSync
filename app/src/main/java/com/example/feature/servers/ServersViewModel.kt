package com.example.feature.servers

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.KiwaSyncContainer
import com.example.core.dlna.DlnaProbeReport
import com.example.core.dlna.ObservedDlnaClient
import com.example.core.security.LogSanitizer
import com.example.core.serve.LocalServerConfig
import com.example.core.serve.LocalServerRuntimeInfo
import com.example.core.serve.LocalServerState
import com.example.core.serve.NetworkAddressProvider
import com.example.core.serve.NetworkInterfaceInfo
import com.example.core.serve.ServeTargetMode
import com.example.core.serve.ServerProtocol
import com.example.core.serve.ServerSource
import com.example.core.serve.ServerValidator
import com.example.core.serve.VfsCachePreset
import com.example.engine.EngineStatus
import com.example.engine.RemoteEntry
import com.example.service.LocalServerService
import com.example.service.MulticastLockState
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
    val dlnaUuid: String = "",
    val dlnaFriendlyName: String = "",
    val dlnaInterfaceName: String = "",
    val dlnaAnnounceIntervalText: String = LocalServerConfig.DEFAULT_DLNA_ANNOUNCE_INTERVAL_SEC.toString(),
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
        readOnly = if (!protocol.supportsWrite) true else readOnly,
        authEnabled = if (!protocol.supportsBasicAuth) false else authEnabled,
        authUsername = if (protocol.supportsBasicAuth) authUsername else "",
        hasStoredPassword = hasStoredPassword && !clearStoredPassword,
        vfsCachePreset = vfsCachePreset,
        dlnaUuid = dlnaUuid,
        dlnaFriendlyName = dlnaFriendlyName,
        dlnaInterfaceName = dlnaInterfaceName,
        dlnaAnnounceIntervalSec = dlnaAnnounceIntervalText.toIntOrNull() ?: -1,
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
    val lanInterfaces: List<NetworkInterfaceInfo> = emptyList(),
    val multicastLockState: MulticastLockState = MulticastLockState(),
    val dlnaClients: List<ObservedDlnaClient> = emptyList(),
    val dlnaProbeReports: Map<Long, DlnaProbeReport> = emptyMap(),
    val probingServerIds: Set<Long> = emptySet(),
    val isRefreshing: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    val editor: ServerEditorState? = null,
    val folderPicker: FolderPickerState? = null,
) {
    val activeCount: Int
        get() = runtimeStates.values.count { it.state == LocalServerState.RUNNING }

    val activeDlnaCount: Int
        get() = servers.count { srv ->
            srv.protocol == ServerProtocol.DLNA && runtimeStates[srv.id]?.state == LocalServerState.RUNNING
        }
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
            LocalServerService.multicastLockState.collect { mcState ->
                _uiState.update { it.copy(multicastLockState = mcState) }
            }
        }
        viewModelScope.launch {
            container.dlnaClientTracker.clients.collect { clients ->
                _uiState.update { it.copy(dlnaClients = clients) }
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
            val interfaces = NetworkAddressProvider.getLocalInterfaces()
            val addresses = interfaces.map { it.ipv4Address }.distinct()
            _uiState.update { it.copy(isRefreshing = true, lanInterfaces = interfaces, lanAddresses = addresses) }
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

            val updatedInterfaces = NetworkAddressProvider.getLocalInterfaces()
            _uiState.update {
                it.copy(
                    engineStatus = eng,
                    remotes = remotes,
                    isRefreshing = false,
                    lanInterfaces = updatedInterfaces,
                    lanAddresses = updatedInterfaces.map { iface -> iface.ipv4Address }.distinct(),
                )
            }
        }
    }

    fun openCreateEditor(defaultProtocol: ServerProtocol = ServerProtocol.WEBDAV) {
        val interfaces = NetworkAddressProvider.getLocalInterfaces()
        val addresses = interfaces.map { it.ipv4Address }.distinct()
        val existingPorts = _uiState.value.servers.map { it.port }.toSet()
        val defaultPort = generateSequence(defaultProtocol.defaultPort) { it + 1 }
            .firstOrNull { it !in existingPorts && it <= ServerValidator.MAX_PORT }
            ?: defaultProtocol.defaultPort
        val firstRemote = _uiState.value.remotes.firstOrNull()?.name.orEmpty()
        val firstLan = NetworkAddressProvider.safeDlnaWifiCandidates(interfaces).firstOrNull()
        val initialListen = if (defaultProtocol == ServerProtocol.DLNA) {
            firstLan?.ipv4Address ?: LocalServerConfig.ALL_IPV4_ADDRESS
        } else {
            LocalServerConfig.DEFAULT_LISTEN_ADDRESS
        }
        val initial = ServerEditorState(
            isEditing = false,
            protocol = defaultProtocol,
            targetMode = ServeTargetMode.SINGLE_REMOTE,
            remoteName = firstRemote,
            listenAddress = initialListen,
            portText = defaultPort.toString(),
            readOnly = true,
            authEnabled = false,
            vfsCachePreset = VfsCachePreset.STREAM_OFF,
            dlnaInterfaceName = if (defaultProtocol == ServerProtocol.DLNA) firstLan?.name.orEmpty() else "",
            dlnaAnnounceIntervalText = LocalServerConfig.DEFAULT_DLNA_ANNOUNCE_INTERVAL_SEC.toString(),
        )
        _uiState.update {
            it.copy(
                lanInterfaces = interfaces,
                lanAddresses = addresses,
                editor = withLiveValidation(initial),
                error = null,
                message = null,
            )
        }
    }

    fun openEditEditor(config: LocalServerConfig) {
        val interfaces = NetworkAddressProvider.getLocalInterfaces()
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
            authEnabled = config.authEnabled && config.protocol.supportsBasicAuth,
            authUsername = config.authUsername,
            hasStoredPassword = config.hasStoredPassword,
            vfsCachePreset = config.vfsCachePreset,
            dlnaUuid = config.dlnaUuid,
            dlnaFriendlyName = config.dlnaFriendlyName,
            dlnaInterfaceName = config.dlnaInterfaceName,
            dlnaAnnounceIntervalText = config.dlnaAnnounceIntervalSec.toString(),
        )
        _uiState.update {
            it.copy(
                lanInterfaces = interfaces,
                lanAddresses = interfaces.map { iface -> iface.ipv4Address }.distinct(),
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

        val passChars = if (validated.protocol.supportsBasicAuth && validated.authEnabled && validated.passwordInput.isNotEmpty()) {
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
                clearPassword = validated.clearStoredPassword || !candidate.authEnabled,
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
                onSuccess = {
                    _uiState.update {
                        it.copy(
                            message = "Servidor detenido.",
                            dlnaProbeReports = it.dlnaProbeReports - serverId,
                        )
                    }
                },
                onFailure = { err -> _uiState.update { it.copy(error = LogSanitizer.sanitize(err.message ?: "Aviso al detener servidor.")) } },
            )
        }
    }

    fun stopAllServers() {
        viewModelScope.launch {
            _uiState.update { it.copy(message = null, error = null) }
            container.localServerManager.stopAllServers().fold(
                onSuccess = {
                    _uiState.update {
                        it.copy(
                            message = "Todos los servidores locales se han detenido.",
                            dlnaProbeReports = emptyMap(),
                        )
                    }
                },
                onFailure = { err -> _uiState.update { it.copy(error = LogSanitizer.sanitize(err.message ?: "Aviso al detener servidores.")) } },
            )
        }
    }

    fun deleteServer(serverId: Long) {
        viewModelScope.launch {
            container.localServerManager.deleteServer(serverId)
            _uiState.update {
                it.copy(
                    message = "Servidor eliminado.",
                    dlnaProbeReports = it.dlnaProbeReports - serverId,
                )
            }
        }
    }

    fun probeDlnaServer(server: LocalServerConfig) {
        val runtime = _uiState.value.runtimeStates[server.id] ?: return
        val baseUrl = runtime.accessUrls.firstOrNull()
            ?: "http://${server.listenAddress.ifBlank { "127.0.0.1" }}:${server.port}/"
        viewModelScope.launch {
            _uiState.update { it.copy(probingServerIds = it.probingServerIds + server.id) }
            val report = container.dlnaDiagnosticProbe.probeServer(baseUrl)
            _uiState.update {
                it.copy(
                    probingServerIds = it.probingServerIds - server.id,
                    dlnaProbeReports = it.dlnaProbeReports + (server.id to report),
                )
            }
        }
    }

    fun notifyCopiedUrl(url: String) {
        _uiState.update { it.copy(message = "URL copiada: $url") }
    }

    private fun withLiveValidation(editor: ServerEditorState): ServerEditorState {
        val candidate = editor.toCandidateConfig()
        val pendingPass = if (editor.protocol.supportsBasicAuth && editor.authEnabled && editor.passwordInput.isNotEmpty()) {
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
