package com.example.feature.remotes

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.KiwaSyncContainer
import com.example.core.remote.RemotePathUtils
import com.example.core.security.LogSanitizer
import com.example.core.storage.RemoteFileOpener
import com.example.core.transfer.ConflictPolicy
import com.example.core.transfer.TransferDirection
import com.example.core.transfer.TransferState
import com.example.data.db.TransferTaskEntity
import com.example.engine.EngineStatus
import com.example.engine.FsInfo
import com.example.engine.RcloneProvider
import com.example.engine.RcloneProviderOption
import com.example.engine.RcloneRcClient
import com.example.engine.RemoteEntry
import com.example.engine.RemoteQuota
import com.example.worker.TransferWorker
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class RemoteSummary(
    val name: String,
    val type: String,
    val quota: RemoteQuota? = null,
    val fsInfo: FsInfo? = null,
    val testStatus: String? = null,
    val healthStatus: RemoteHealthStatus = RemoteHealthStatus.UNKNOWN,
)

@Immutable
data class WizardUiState(
    val isEditing: Boolean = false,
    val remoteName: String = "",
    val selectedProvider: RcloneProvider? = null,
    val showAdvanced: Boolean = false,
    val fieldValues: Map<String, String> = emptyMap(),
    val pendingStateToken: String = "",
    val pendingOption: RcloneProviderOption? = null,
    val pendingAnswer: String = "",
    val oauthUrlDetected: String? = null,
    val isSubmitting: Boolean = false,
    val error: String? = null,
)

@Immutable
data class BrowserUiState(
    val remoteName: String,
    val currentPath: String = "",
    val entries: List<RemoteEntry> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val errorHealth: RemoteHealthStatus? = null,
)

enum class OpenFilePhase {
    PREPARING,
    DOWNLOADING,
    OPENING,
    ERROR,
}

@Immutable
data class RemoteFileOpenState(
    val fileName: String,
    val remoteName: String,
    val remotePath: String,
    val isCryptRemote: Boolean,
    val phase: OpenFilePhase = OpenFilePhase.PREPARING,
    val progressPercent: Int? = null,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Double = 0.0,
    val error: String? = null,
)

@Immutable
data class RemotesUiState(
    val engineStatus: EngineStatus = EngineStatus.Uninitialized,
    val remotes: List<RemoteSummary> = emptyList(),
    val providers: List<RcloneProvider> = emptyList(),
    val providerFilter: String = "",
    val testingRemote: String? = null,
    val isLoading: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    val showWizard: Boolean = false,
    val wizard: WizardUiState = WizardUiState(),
    val showReconnectDialog: Boolean = false,
    val reconnect: ReconnectUiState = ReconnectUiState(),
    val browser: BrowserUiState? = null,
    val openFile: RemoteFileOpenState? = null,
)

class RemotesViewModel(
    private val container: KiwaSyncContainer,
) : ViewModel() {

    private val _uiState = MutableStateFlow(RemotesUiState())
    val uiState: StateFlow<RemotesUiState> = _uiState.asStateFlow()

    private var openFileJob: Job? = null
    private var activeOpenJobId: Long? = null
    private var activeOpenTempFile: File? = null

    private val reconnectController = RemoteReconnectController(
        scope = viewModelScope,
        rcClient = container.rcClient,
        ensureEngineReady = container::ensureEngineReady,
        verifyRemote = ::performConnectionCheck,
        log = { level, message -> container.appendLog(level, "Remotes", message) },
    )

    init {
        viewModelScope.launch {
            container.rcloneEngine.status.collect { eng ->
                _uiState.update { it.copy(engineStatus = eng) }
            }
        }
        viewModelScope.launch {
            reconnectController.state.collect { rec ->
                _uiState.update { current ->
                    val updatedRemotes = if (rec.remoteName.isNotBlank() &&
                        rec.healthStatus != RemoteHealthStatus.UNKNOWN &&
                        (rec.phase == ReconnectPhase.COMPLETED || rec.phase == ReconnectPhase.ERROR)
                    ) {
                        current.remotes.map { r ->
                            if (r.name == rec.remoteName) {
                                r.copy(
                                    healthStatus = rec.healthStatus,
                                    testStatus = rec.verificationSummary ?: rec.error ?: r.testStatus,
                                )
                            } else {
                                r
                            }
                        }
                    } else {
                        current.remotes
                    }
                    current.copy(reconnect = rec, remotes = updatedRemotes)
                }
            }
        }
        viewModelScope.launch {
            var lastSeen = container.configRevision.value
            container.configRevision.collect { rev ->
                if (rev != lastSeen) {
                    lastSeen = rev
                    refreshRemotesAndProviders()
                }
            }
        }
        refreshRemotesAndProviders()
    }

    fun refreshRemotesAndProviders() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            val eng = container.ensureEngineReady()
            if (eng !is EngineStatus.Ready) {
                _uiState.update {
                    it.copy(
                        engineStatus = eng,
                        isLoading = false,
                        remotes = emptyList(),
                        providers = emptyList(),
                    )
                }
                return@launch
            }

            val providersRes = container.rcClient.listProviders()
            val dumpRes = container.rcClient.dumpConfig()
            val namesRes = container.rcClient.listRemotes()

            val providers = providersRes.getOrDefault(emptyList())
            val dump = dumpRes.getOrDefault(emptyMap())
            val names = namesRes.getOrDefault(emptyList())

            val existingByName = _uiState.value.remotes.associateBy { it.name }
            val summaries = names.map { name ->
                val type = dump[name]?.get("type").orEmpty().ifBlank { "desconocido" }
                val previous = existingByName[name]
                if (previous != null && previous.type == type) {
                    previous
                } else {
                    RemoteSummary(name = name, type = type)
                }
            }

            val err = providersRes.exceptionOrNull()?.message
                ?: namesRes.exceptionOrNull()?.message

            _uiState.update {
                it.copy(
                    engineStatus = eng,
                    providers = providers,
                    remotes = summaries,
                    isLoading = false,
                    error = err?.let(LogSanitizer::sanitize),
                )
            }
        }
    }

    fun setProviderFilter(query: String) {
        _uiState.update { it.copy(providerFilter = query) }
    }

    fun openCreateWizard() {
        _uiState.update {
            it.copy(
                showWizard = true,
                wizard = WizardUiState(isEditing = false),
            )
        }
    }

    fun openEditWizard(summary: RemoteSummary) {
        viewModelScope.launch {
            val provider = _uiState.value.providers.firstOrNull {
                it.name.equals(summary.type, ignoreCase = true) || it.prefix.equals(summary.type, ignoreCase = true)
            }
            val currentCfg = container.rcClient.getRemoteConfig(summary.name).getOrDefault(emptyMap())
                .filterKeys { it != "type" }
            _uiState.update {
                it.copy(
                    showWizard = true,
                    wizard = WizardUiState(
                        isEditing = true,
                        remoteName = summary.name,
                        selectedProvider = provider,
                        fieldValues = currentCfg,
                    ),
                )
            }
        }
    }

    fun closeWizard() {
        _uiState.update { it.copy(showWizard = false, wizard = WizardUiState()) }
    }

    fun updateWizardName(name: String) {
        _uiState.update { it.copy(wizard = it.wizard.copy(remoteName = name.trim())) }
    }

    fun selectWizardProvider(provider: RcloneProvider) {
        _uiState.update {
            it.copy(
                wizard = it.wizard.copy(
                    selectedProvider = provider,
                    // ValueStr is the exact value rclone says can be sent back.
                    // DefaultStr is only for display (sizes may be rounded).
                    fieldValues = provider.options
                        .filter { it.valueStr.isNotEmpty() }
                        .associate { it.name to it.valueStr },
                    pendingStateToken = "",
                    pendingOption = null,
                    oauthUrlDetected = null,
                    error = null,
                ),
            )
        }
    }

    fun toggleWizardAdvanced() {
        _uiState.update { it.copy(wizard = it.wizard.copy(showAdvanced = !it.wizard.showAdvanced)) }
    }

    fun updateWizardField(key: String, value: String) {
        _uiState.update {
            it.copy(wizard = it.wizard.copy(fieldValues = it.wizard.fieldValues + (key to value)))
        }
    }

    fun updateWizardAnswer(value: String) {
        _uiState.update { it.copy(wizard = it.wizard.copy(pendingAnswer = value)) }
    }

    fun submitWizardStep() {
        val w = _uiState.value.wizard
        val cleanName = w.remoteName.trim()
        if (cleanName.isBlank()) {
            _uiState.update { it.copy(wizard = w.copy(error = "Introduce un nombre válido para el remoto.")) }
            return
        }
        val provider = w.selectedProvider
        if (!w.isEditing && provider == null) {
            _uiState.update { it.copy(wizard = w.copy(error = "Selecciona un proveedor de rclone.")) }
            return
        }
        val missingRequired = provider?.options?.firstOrNull { option ->
            option.required &&
                option.defaultJson.isNullOrBlank() &&
                w.fieldValues[option.name].isNullOrBlank() &&
                (!option.advanced || w.showAdvanced)
        }
        if (w.pendingStateToken.isEmpty() && missingRequired != null) {
            _uiState.update {
                it.copy(wizard = w.copy(error = "Falta el campo obligatorio: ${missingRequired.name}"))
            }
            return
        }
        if (w.pendingStateToken.isNotEmpty() &&
            w.pendingOption?.required == true &&
            w.pendingOption?.defaultJson.isNullOrBlank() &&
            w.pendingAnswer.isBlank()
        ) {
            _uiState.update { it.copy(wizard = w.copy(error = "Debes responder: ${w.pendingOption?.name}")) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(wizard = it.wizard.copy(isSubmitting = true, error = null)) }
            val filteredParams = w.fieldValues.filterValues { it.isNotEmpty() }
            val res = if (w.isEditing) {
                container.rcClient.updateRemote(
                    name = cleanName,
                    parameters = filteredParams,
                    nonInteractive = true,
                    state = w.pendingStateToken.ifEmpty { null },
                    result = if (w.pendingStateToken.isNotEmpty()) w.pendingAnswer else null,
                )
            } else {
                container.rcClient.createRemote(
                    name = cleanName,
                    type = requireNotNull(provider).name,
                    parameters = filteredParams,
                    nonInteractive = true,
                    state = w.pendingStateToken.ifEmpty { null },
                    result = if (w.pendingStateToken.isNotEmpty()) w.pendingAnswer else null,
                )
            }

            res.fold(
                onSuccess = { resp ->
                    if (resp.error.isNotBlank()) {
                        _uiState.update {
                            it.copy(
                                wizard = it.wizard.copy(
                                    isSubmitting = false,
                                    error = LogSanitizer.sanitize(resp.error),
                                ),
                            )
                        }
                    } else if (resp.state.isNotBlank() && resp.option != null) {
                        val urlMatch = OAuthFlowHelper.extractHttpUrl(resp.option.help)
                        _uiState.update {
                            it.copy(
                                wizard = it.wizard.copy(
                                    isSubmitting = false,
                                    pendingStateToken = resp.state,
                                    pendingOption = resp.option,
                                    pendingAnswer = resp.option.valueStr
                                        .ifEmpty { resp.option.defaultJson?.takeIf { it != "null" }.orEmpty() },
                                    oauthUrlDetected = urlMatch,
                                ),
                            )
                        }
                    } else {
                        container.appendLog("INFO", "Remotes", "Remoto guardado: $cleanName")
                        _uiState.update {
                            it.copy(
                                showWizard = false,
                                wizard = WizardUiState(),
                                message = "Remoto '$cleanName' guardado correctamente.",
                            )
                        }
                        refreshRemotesAndProviders()
                    }
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            wizard = it.wizard.copy(
                                isSubmitting = false,
                                error = LogSanitizer.sanitize(error.message ?: "Error al configurar remoto"),
                            ),
                        )
                    }
                },
            )
        }
    }

    fun startReconnect(summary: RemoteSummary) {
        val provider = _uiState.value.providers.firstOrNull {
            it.name.equals(summary.type, ignoreCase = true) ||
                it.prefix.equals(summary.type, ignoreCase = true)
        }
        val started = reconnectController.start(summary, provider)
        if (!started) {
            _uiState.update {
                it.copy(
                    showReconnectDialog = true,
                    message = "Ya hay un proceso de reconexión en curso para '${reconnectController.state.value.remoteName}'.",
                )
            }
            return
        }
        _uiState.update { it.copy(showReconnectDialog = true, error = null) }
    }

    fun updateReconnectAnswer(value: String) {
        reconnectController.updatePendingAnswer(value)
    }

    fun submitReconnectAnswer() {
        reconnectController.submitAnswer()
    }

    fun markReconnectOAuthOpened() {
        reconnectController.markOAuthUrlOpened()
    }

    fun cancelReconnect() {
        reconnectController.cancel()
    }

    fun dismissReconnectDialog() {
        if (reconnectController.state.value.isActive) {
            reconnectController.cancel()
        }
        _uiState.update { it.copy(showReconnectDialog = false) }
        reconnectController.reset()
    }

    fun openEditFromReconnect() {
        val remoteName = reconnectController.state.value.remoteName
        val summary = _uiState.value.remotes.firstOrNull { it.name == remoteName } ?: return
        dismissReconnectDialog()
        openEditWizard(summary)
    }

    fun openOAuthUrlInCustomTab(context: Context, url: String) {
        if (!OAuthFlowHelper.isSafeBrowserUrl(url)) return
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return
        runCatching {
            CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, parsed)
        }.onFailure { error ->
            val safeErr = LogSanitizer.sanitize(error.message ?: "error desconocido")
            _uiState.update { it.copy(error = "No se pudo abrir Custom Tab: $safeErr") }
        }
    }

    fun testRemoteConnection(name: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(testingRemote = name, error = null) }
            val check = performConnectionCheck(name)
            _uiState.update { state ->
                val updated = state.remotes.map { r ->
                    if (r.name != name) {
                        r
                    } else {
                        r.copy(
                            fsInfo = check.fsInfo,
                            quota = check.quota,
                            testStatus = check.statusMessage,
                            healthStatus = check.healthStatus,
                        )
                    }
                }
                state.copy(testingRemote = null, remotes = updated)
            }
        }
    }

    private suspend fun performConnectionCheck(name: String): RemoteConnectionCheck {
        val eng = container.ensureEngineReady()
        if (eng !is EngineStatus.Ready) {
            val msg = when (eng) {
                is EngineStatus.NotBundled -> "Error: librclone.aar no está incluido en esta compilación."
                is EngineStatus.Error -> "Error: ${LogSanitizer.sanitize(eng.message)}"
                else -> "Error: motor rclone no listo."
            }
            return RemoteConnectionCheck(
                healthStatus = RemoteHealthStatus.UNAVAILABLE,
                statusMessage = msg,
            )
        }

        // Use real rclone RC operations: fsInfo (backend metadata) + list root (actual network/auth probe)
        val infoRes = container.rcClient.fsInfo(name)
        val listRes = if (infoRes.isSuccess) {
            container.rcClient.list(name, remotePath = "", recursive = false, showHash = false)
        } else {
            Result.failure(infoRes.exceptionOrNull() ?: IllegalStateException("fsinfo falló"))
        }
        val aboutRes = if (listRes.isSuccess) {
            container.rcClient.about(name)
        } else {
            Result.failure(IllegalStateException("about omitido"))
        }

        val check = when {
            infoRes.isFailure -> {
                val err = infoRes.exceptionOrNull()
                val safeMsg = LogSanitizer.sanitize(err?.message ?: "no se pudo consultar fsinfo")
                val health = RemoteErrorClassifier.classify(err, safeMsg)
                RemoteConnectionCheck(
                    healthStatus = health,
                    statusMessage = "${health.label}: $safeMsg",
                )
            }
            listRes.isFailure -> {
                val err = listRes.exceptionOrNull()
                val safeMsg = LogSanitizer.sanitize(err?.message ?: "fallo al listar raíz")
                val health = RemoteErrorClassifier.classify(err, safeMsg)
                RemoteConnectionCheck(
                    healthStatus = health,
                    statusMessage = "${health.label}: $safeMsg",
                    fsInfo = infoRes.getOrNull(),
                )
            }
            else -> {
                val info = infoRes.getOrThrow()
                val count = listRes.getOrThrow().size
                val hashes = if (info.hashes.isEmpty()) "sin hashes" else info.hashes.joinToString(",")
                RemoteConnectionCheck(
                    healthStatus = RemoteHealthStatus.CONNECTED,
                    statusMessage = "Conexión OK · $count elementos en raíz · hashes: $hashes",
                    fsInfo = info,
                    quota = aboutRes.getOrNull(),
                )
            }
        }

        container.appendLog(
            level = if (check.healthStatus == RemoteHealthStatus.CONNECTED) "INFO" else "WARN",
            tag = "Remotes",
            message = "Prueba conexión '$name' (${check.healthStatus.name}): ${check.statusMessage}",
        )
        return check
    }

    fun deleteRemote(name: String) {
        viewModelScope.launch {
            container.rcClient.deleteRemote(name).fold(
                onSuccess = {
                    container.appendLog("INFO", "Remotes", "Remoto eliminado: $name")
                    _uiState.update {
                        it.copy(
                            message = "Remoto '$name' eliminado.",
                            browser = if (it.browser?.remoteName == name) null else it.browser,
                        )
                    }
                    refreshRemotesAndProviders()
                },
                onFailure = { error ->
                    _uiState.update { it.copy(error = LogSanitizer.sanitize(error.message ?: "Error al eliminar remoto")) }
                },
            )
        }
    }

    fun openBrowser(remoteName: String, path: String = "") {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    browser = BrowserUiState(
                        remoteName = remoteName,
                        currentPath = path.trimStart('/'),
                        isLoading = true,
                    ),
                )
            }
            container.rcClient.list(remoteName, path, recursive = false, showHash = false).fold(
                onSuccess = { entries ->
                    _uiState.update {
                        it.copy(
                            browser = BrowserUiState(
                                remoteName = remoteName,
                                currentPath = path.trimStart('/'),
                                entries = entries,
                                isLoading = false,
                            ),
                        )
                    }
                },
                onFailure = { error ->
                    val safeMsg = LogSanitizer.sanitize(error.message ?: "No se pudo listar el directorio")
                    val health = RemotePathUtils.classifyListError(error, safeMsg)
                    val formatted = "${RemotePathUtils.userFriendlyErrorTitle(health)}: $safeMsg\n${RemotePathUtils.userFriendlyErrorHint(health)}"
                    _uiState.update {
                        it.copy(
                            browser = BrowserUiState(
                                remoteName = remoteName,
                                currentPath = path.trimStart('/'),
                                isLoading = false,
                                error = formatted,
                                errorHealth = health,
                            ),
                        )
                    }
                },
            )
        }
    }

    fun closeBrowser() {
        _uiState.update { it.copy(browser = null) }
    }

    fun createRemoteFolder(folderName: String) {
        val browser = _uiState.value.browser ?: return
        val clean = folderName.trim().trim('/')
        if (clean.isBlank()) return
        val target = if (browser.currentPath.isEmpty()) clean else "${browser.currentPath}/$clean"
        viewModelScope.launch {
            container.rcClient.mkdir(browser.remoteName, target).fold(
                onSuccess = {
                    _uiState.update { it.copy(message = "Carpeta '$clean' creada.") }
                    openBrowser(browser.remoteName, browser.currentPath)
                },
                onFailure = { err ->
                    _uiState.update { it.copy(error = LogSanitizer.sanitize(err.message ?: "Error al crear carpeta")) }
                },
            )
        }
    }

    fun deleteRemoteEntry(entry: RemoteEntry) {
        val browser = _uiState.value.browser ?: return
        viewModelScope.launch {
            val res = if (entry.isDir) {
                container.rcClient.purge(browser.remoteName, entry.path)
            } else {
                container.rcClient.deleteFile(browser.remoteName, entry.path)
            }
            res.fold(
                onSuccess = {
                    _uiState.update { it.copy(message = "'${entry.name}' eliminado del remoto.") }
                    openBrowser(browser.remoteName, browser.currentPath)
                },
                onFailure = { err ->
                    _uiState.update { it.copy(error = LogSanitizer.sanitize(err.message ?: "No se pudo eliminar")) }
                },
            )
        }
    }

    fun moveOrRenameEntry(entry: RemoteEntry, newRelativePath: String) {
        val browser = _uiState.value.browser ?: return
        val dst = newRelativePath.trim().trimStart('/')
        if (dst.isBlank()) return
        viewModelScope.launch {
            val fs = com.example.engine.RcloneRcClient.normalizeFs(browser.remoteName)
            container.rcClient.moveFile(fs, entry.path, fs, dst).fold(
                onSuccess = {
                    _uiState.update { it.copy(message = "Movido a '$dst'.") }
                    openBrowser(browser.remoteName, browser.currentPath)
                },
                onFailure = { err ->
                    _uiState.update { it.copy(error = LogSanitizer.sanitize(err.message ?: "No se pudo mover/renombrar")) }
                },
            )
        }
    }

    fun copyEntryTo(entry: RemoteEntry, dstRemote: String, dstRelativePath: String) {
        val browser = _uiState.value.browser ?: return
        val dst = dstRelativePath.trim().trimStart('/')
        if (dst.isBlank() || dstRemote.isBlank()) return
        viewModelScope.launch {
            val srcFs = com.example.engine.RcloneRcClient.normalizeFs(browser.remoteName)
            val dstFs = com.example.engine.RcloneRcClient.normalizeFs(dstRemote)
            container.rcClient.copyFile(srcFs, entry.path, dstFs, dst, async = false).fold(
                onSuccess = {
                    _uiState.update { it.copy(message = "Copiado a $dstRemote:$dst.") }
                    if (dstRemote == browser.remoteName) openBrowser(browser.remoteName, browser.currentPath)
                },
                onFailure = { err ->
                    _uiState.update { it.copy(error = LogSanitizer.sanitize(err.message ?: "No se pudo copiar")) }
                },
            )
        }
    }

    fun queueDownloadToSafTree(context: Context, entry: RemoteEntry, targetTreeUri: Uri) {
        val browser = _uiState.value.browser ?: return
        viewModelScope.launch {
            container.safBridge.persistTreePermission(targetTreeUri)
            container.database.transferTaskDao().insert(
                TransferTaskEntity(
                    jobGroupId = "dl_${System.currentTimeMillis()}",
                    direction = TransferDirection.REMOTE_TO_LOCAL.name,
                    sourceUri = targetTreeUri.toString(),
                    sourceName = entry.name,
                    relativePath = entry.path,
                    sourceSizeBytes = entry.size,
                    sourceLastModified = System.currentTimeMillis(),
                    remoteName = browser.remoteName,
                    remotePath = entry.path,
                    conflictPolicy = ConflictPolicy.RENAME.storageValue,
                    deleteSourceAfterVerify = false,
                    canSafDelete = false,
                    state = TransferState.DISCOVERED.name,
                ),
            )
            val prefs = container.preferencesRepository.preferences.first()
            TransferWorker.enqueue(context, prefs)
            _uiState.update { it.copy(message = "Descarga de '${entry.name}' añadida a la cola.") }
        }
    }

    fun openRemoteFile(context: Context, entry: RemoteEntry) {
        if (entry.isDir) return
        val browser = _uiState.value.browser ?: return
        val remoteSummary = _uiState.value.remotes.firstOrNull { it.name == browser.remoteName }
        val isCrypt = remoteSummary?.type.equals("crypt", ignoreCase = true)

        cancelOpenRemoteFile()

        openFileJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    error = null,
                    openFile = RemoteFileOpenState(
                        fileName = entry.name,
                        remoteName = browser.remoteName,
                        remotePath = entry.path,
                        isCryptRemote = isCrypt,
                        phase = OpenFilePhase.PREPARING,
                        totalBytes = entry.size.coerceAtLeast(0L),
                    ),
                )
            }

            val eng = container.ensureEngineReady()
            if (eng !is EngineStatus.Ready) {
                setOpenFileError(
                    if (eng is EngineStatus.NotBundled) {
                        "librclone.aar no está incluido en esta compilación."
                    } else {
                        "El motor rclone no está listo."
                    },
                )
                return@launch
            }

            val previewDir = withContext(Dispatchers.IO) {
                container.cacheManager.prepareOpenPreviewDir()
            }
            if (!RemoteFileOpener.hasAvailableDiskSpace(previewDir, entry.size)) {
                setOpenFileError("Espacio insuficiente en la caché privada para descargar temporalmente '${entry.name}'.")
                return@launch
            }

            // A unique file per open prevents reusing a prior viewer's decrypted/plaintext copy.
            val openNonce = UUID.randomUUID().toString()
            val safeName = RemoteFileOpener.buildSafeTempFileName(
                rawName = entry.name,
                uniqueKey = "${browser.remoteName}:${entry.path}:${entry.size}:${entry.modTime}:$openNonce",
            )
            val targetFile = File(previewDir, safeName)
            if (targetFile.exists() && !targetFile.delete()) {
                setOpenFileError("No se pudo preparar un archivo temporal nuevo para abrir.")
                return@launch
            }
            activeOpenTempFile = targetFile
            container.activeTempRegistry.markInUse(targetFile)

            val group = "kiwa_open_${System.currentTimeMillis()}"
            val srcFs = RcloneRcClient.normalizeFs(browser.remoteName)
            val handleRes = container.rcClient.copyFile(
                srcFs = srcFs,
                srcRemote = entry.path,
                dstFs = previewDir.absolutePath,
                dstRemote = targetFile.name,
                async = true,
                group = group,
            )

            val handle = handleRes.getOrElse { err ->
                cleanupFailedOpenTemp(targetFile)
                val safe = LogSanitizer.sanitize(err.message ?: "No se pudo iniciar la descarga temporal")
                val health = RemotePathUtils.classifyListError(err, safe)
                setOpenFileError("${RemotePathUtils.userFriendlyErrorTitle(health)}: $safe")
                return@launch
            }
            if (handle.jobId <= 0L) {
                cleanupFailedOpenTemp(targetFile)
                setOpenFileError("rclone no devolvió un identificador de descarga válido; se canceló la apertura.")
                return@launch
            }
            activeOpenJobId = handle.jobId

            _uiState.update { state ->
                state.copy(openFile = state.openFile?.copy(phase = OpenFilePhase.DOWNLOADING))
            }

            run {
                var finished = false
                while (!finished) {
                    delay(350)
                    val stats = container.rcClient.getCoreStats(group).getOrNull()
                    if (stats != null) {
                        val total = stats.totalBytes.takeIf { it > 0L } ?: entry.size.coerceAtLeast(0L)
                        val pct = if (total > 0L) {
                            ((stats.bytes * 100L) / total).toInt().coerceIn(0, 100)
                        } else {
                            null
                        }
                        _uiState.update { state ->
                            state.copy(
                                openFile = state.openFile?.copy(
                                    phase = OpenFilePhase.DOWNLOADING,
                                    progressPercent = pct,
                                    bytesTransferred = stats.bytes,
                                    totalBytes = total,
                                    speedBytesPerSec = stats.speedBytesPerSec,
                                ),
                            )
                        }
                    }

                    val status = container.rcClient.getJobStatus(handle.jobId).getOrElse { err ->
                        cleanupFailedOpenTemp(targetFile)
                        setOpenFileError(LogSanitizer.sanitize(err.message ?: "Error al consultar descarga"))
                        return@launch
                    }
                    if (status.finished) {
                        finished = true
                        if (!status.success || status.error.isNotBlank()) {
                            cleanupFailedOpenTemp(targetFile)
                            val safe = LogSanitizer.sanitize(status.error.ifBlank { "Error al descargar archivo" })
                            val health = RemotePathUtils.classifyListError(null, safe)
                            setOpenFileError("${RemotePathUtils.userFriendlyErrorTitle(health)}: $safe")
                            return@launch
                        }
                    }
                }
            }
            activeOpenJobId = null

            if (!targetFile.isFile) {
                cleanupFailedOpenTemp(targetFile)
                setOpenFileError("No se encontró el archivo descargado en la caché privada.")
                return@launch
            }
            if (entry.size > 0L && targetFile.length() != entry.size) {
                val actualBytes = targetFile.length()
                cleanupFailedOpenTemp(targetFile)
                setOpenFileError("La descarga no coincide con el tamaño remoto (esperado ${entry.size} B, recibido $actualBytes B). No se abrirá.")
                return@launch
            }

            _uiState.update { state ->
                state.copy(openFile = state.openFile?.copy(phase = OpenFilePhase.OPENING, progressPercent = 100))
            }

            val mimeType = RemoteFileOpener.detectMimeType(entry.name, entry.mimeType)
            val contentUri = runCatching {
                RemoteFileOpener.buildContentUri(context, previewDir, targetFile)
            }.getOrElse { err ->
                cleanupFailedOpenTemp(targetFile)
                setOpenFileError("No se pudo generar URI segura: ${LogSanitizer.sanitize(err.message ?: "error")}")
                return@launch
            }

            val viewIntent = RemoteFileOpener.buildViewIntent(
                uri = contentUri,
                mimeType = mimeType,
                addNewTaskFlag = context !is android.app.Activity,
            )

            // Keep decrypted/preview temp file protected for a grace window while external viewer reads it.
            container.activeTempRegistry.markGracePeriod(targetFile)

            try {
                context.startActivity(viewIntent)
                activeOpenTempFile = null
                _uiState.update {
                    it.copy(
                        openFile = null,
                        message = if (isCrypt) {
                            "Abierto desde caché privada descifrada (protegida 15 min antes de limpieza automática)."
                        } else {
                            "Abierto temporalmente desde caché privada (se limpiará automáticamente según política)."
                        },
                    )
                }
            } catch (_: ActivityNotFoundException) {
                cleanupFailedOpenTemp(targetFile)
                setOpenFileError(
                    "No hay ninguna aplicación instalada compatible para abrir '$mimeType'. Puedes usar «Descargar» para guardarlo en una carpeta.",
                )
            } catch (sec: SecurityException) {
                cleanupFailedOpenTemp(targetFile)
                setOpenFileError("Permiso denegado al abrir con visor externo: ${LogSanitizer.sanitize(sec.message ?: "error")}")
            } catch (e: Exception) {
                cleanupFailedOpenTemp(targetFile)
                setOpenFileError("No se pudo abrir el archivo: ${LogSanitizer.sanitize(e.message ?: "error")}")
            }
        }
    }

    fun cancelOpenRemoteFile() {
        openFileJob?.cancel()
        openFileJob = null
        val jobId = activeOpenJobId
        val tempFile = activeOpenTempFile
        activeOpenJobId = null
        activeOpenTempFile = null
        if (jobId != null) {
            viewModelScope.launch(Dispatchers.IO) {
                container.rcClient.stopJob(jobId)
            }
        }
        if (tempFile != null) {
            cleanupFailedOpenTemp(tempFile)
        }
        _uiState.update { it.copy(openFile = null) }
    }

    fun dismissOpenFileDialog() {
        if (_uiState.value.openFile?.phase == OpenFilePhase.DOWNLOADING ||
            _uiState.value.openFile?.phase == OpenFilePhase.PREPARING
        ) {
            cancelOpenRemoteFile()
        } else {
            activeOpenTempFile = null
            _uiState.update { it.copy(openFile = null) }
        }
    }

    private fun setOpenFileError(message: String) {
        _uiState.update { state ->
            state.copy(openFile = state.openFile?.copy(phase = OpenFilePhase.ERROR, error = message))
        }
    }

    private fun cleanupFailedOpenTemp(file: File) {
        container.activeTempRegistry.release(file)
        runCatching {
            if (file.exists()) file.delete()
        }
        if (activeOpenTempFile == file) {
            activeOpenTempFile = null
        }
    }

    fun clearMessages() {
        _uiState.update { it.copy(message = null, error = null) }
    }

    companion object {
        fun factory(container: KiwaSyncContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    RemotesViewModel(container) as T
            }
    }
}
