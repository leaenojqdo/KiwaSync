package com.example.feature.transfers

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.KiwaSyncContainer
import com.example.core.remote.RemotePathUtils
import com.example.core.remote.SyncDiffCalculator
import com.example.core.remote.SyncDiffPreview
import com.example.core.saf.SafDocumentEntry
import com.example.core.security.LogSanitizer
import com.example.core.transfer.ConflictPolicy
import com.example.core.transfer.TransferDirection
import com.example.core.transfer.TransferState
import com.example.data.db.SafFolderEntity
import com.example.data.db.TransferHistoryEntity
import com.example.data.db.TransferTaskEntity
import com.example.engine.EngineStatus
import com.example.engine.RemoteEntry
import com.example.feature.remotes.RemoteHealthStatus
import com.example.worker.TransferWorker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class TransfersTab(val label: String) {
    QUEUE("Cola"),
    FOLDERS("Carpetas SAF"),
    HISTORY("Historial"),
}

enum class TransferOperationMode(
    val title: String,
    val subtitle: String,
) {
    COPY_ONLY(
        title = "Copiar a la nube",
        subtitle = "Copia archivos del teléfono al remoto. Nunca elimina originales.",
    ),
    ARCHIVE_AND_FREE(
        title = "Archivar y liberar espacio",
        subtitle = "Copia verificada con opción de eliminar originales tras comprobar integridad.",
    ),
}

@Immutable
data class SafScanPreview(
    val treeUri: Uri,
    val displayName: String,
    val entries: List<SafDocumentEntry>,
    val totalBytes: Long,
    val deletableCount: Int,
    val mode: TransferOperationMode = TransferOperationMode.COPY_ONLY,
)

@Immutable
data class SyncPreviewState(
    val srcRemote: String,
    val srcPath: String,
    val dstRemote: String,
    val dstPath: String,
    val srcFs: String,
    val dstFs: String,
    val dryRunOutput: String,
    val diffPreview: SyncDiffPreview? = null,
    val dryRunDeletes: Int? = null,
    val dryRunDeletedDirs: Int? = null,
    val dryRunTransfers: Int? = null,
    val dryRunChecks: Int? = null,
    val dryRunErrors: Int? = null,
    val isRunning: Boolean = false,
    val isReliable: Boolean = false,
    val errorHealth: RemoteHealthStatus? = null,
)

@Immutable
data class TransfersUiState(
    val activeTab: TransfersTab = TransfersTab.QUEUE,
    val engineStatus: EngineStatus = EngineStatus.Uninitialized,
    val tasks: List<TransferTaskEntity> = emptyList(),
    val folders: List<SafFolderEntity> = emptyList(),
    val history: List<TransferHistoryEntity> = emptyList(),
    val totalFreedBytes: Long = 0L,
    val availableRemotes: List<String> = emptyList(),
    val scanPreview: SafScanPreview? = null,
    val syncPreview: SyncPreviewState? = null,
    val isBusy: Boolean = false,
    val notice: String? = null,
    val error: String? = null,
)

class TransfersViewModel(
    private val container: KiwaSyncContainer,
) : ViewModel() {

    private val tabFlow = MutableStateFlow(TransfersTab.QUEUE)
    private val remotesFlow = MutableStateFlow<List<String>>(emptyList())
    private val scanPreviewFlow = MutableStateFlow<SafScanPreview?>(null)
    private val syncPreviewFlow = MutableStateFlow<SyncPreviewState?>(null)
    private val busyFlow = MutableStateFlow(false)
    private val noticeFlow = MutableStateFlow<String?>(null)
    private val errorFlow = MutableStateFlow<String?>(null)

    private val db = container.database

    private val dbCombined = combine(
        db.transferTaskDao().observeAll(),
        db.safFolderDao().observeAll(),
        db.transferHistoryDao().observeRecent(),
        db.transferHistoryDao().observeTotalFreedBytes(),
    ) { tasks, folders, history, freed ->
        DbBundle(tasks, folders, history, freed)
    }

    val uiState: StateFlow<TransfersUiState> = combine(
        tabFlow,
        container.rcloneEngine.status,
        dbCombined,
        combine(remotesFlow, scanPreviewFlow, syncPreviewFlow) { r, scan, sync -> Triple(r, scan, sync) },
        combine(busyFlow, noticeFlow, errorFlow) { b, n, e -> Triple(b, n, e) },
    ) { tab, engine, dbData, (remotes, scan, sync), (busy, notice, error) ->
        TransfersUiState(
            activeTab = tab,
            engineStatus = engine,
            tasks = dbData.tasks,
            folders = dbData.folders,
            history = dbData.history,
            totalFreedBytes = dbData.totalFreedBytes,
            availableRemotes = remotes,
            scanPreview = scan,
            syncPreview = sync,
            isBusy = busy,
            notice = notice,
            error = error,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TransfersUiState(),
    )

    init {
        refreshRemotes()
        refreshFolderPermissions()
        viewModelScope.launch {
            var lastSeen = container.configRevision.value
            container.configRevision.collect { rev ->
                if (rev != lastSeen) {
                    lastSeen = rev
                    refreshRemotes()
                }
            }
        }
    }

    fun selectTab(tab: TransfersTab) {
        tabFlow.value = tab
    }

    fun refreshRemotes() {
        viewModelScope.launch {
            val eng = container.ensureEngineReady()
            if (eng is EngineStatus.Ready) {
                remotesFlow.value = container.rcClient.listRemotes().getOrDefault(emptyList())
            }
        }
    }

    suspend fun listRemoteFolders(remoteName: String, path: String): Result<List<RemoteEntry>> {
        val eng = container.ensureEngineReady()
        if (eng !is EngineStatus.Ready) {
            return Result.failure(
                IllegalStateException(
                    when (eng) {
                        is EngineStatus.NotBundled -> "librclone.aar no está incluido en esta compilación."
                        is EngineStatus.Error -> LogSanitizer.sanitize(eng.message)
                        else -> "Motor rclone no inicializado."
                    },
                ),
            )
        }
        val cleanRemote = RemotePathUtils.cleanRemoteName(remoteName)
        val cleanPath = runCatching { RemotePathUtils.normalizeRelativePath(path) }.getOrElse {
            return Result.failure(it)
        }
        return container.rcClient.list(
            fs = RemotePathUtils.normalizeFsForList(cleanRemote),
            remotePath = cleanPath,
            recursive = false,
            showHash = false,
        )
    }

    fun refreshFolderPermissions() {
        viewModelScope.launch {
            val folders = db.safFolderDao().observeAll().first()
            folders.forEach { folder ->
                val ok = container.safBridge.hasPersistedReadPermission(Uri.parse(folder.treeUri))
                if (ok != folder.hasPermission) {
                    db.safFolderDao().updatePermission(folder.treeUri, ok)
                }
            }
        }
    }

    /**
     * Scans a SAF folder without deleting anything and prepares either COPY_ONLY or ARCHIVE_AND_FREE flow.
     */
    fun onSafTreeSelected(treeUri: Uri, mode: TransferOperationMode = TransferOperationMode.COPY_ONLY) {
        viewModelScope.launch {
            busyFlow.value = true
            errorFlow.value = null
            noticeFlow.value = null
            val persisted = container.safBridge.persistTreePermission(treeUri)
            if (!persisted) {
                busyFlow.value = false
                errorFlow.value = "No se pudo conservar el permiso persistente para esta carpeta."
                return@launch
            }
            val displayName = container.safBridge.resolveTreeDisplayName(treeUri)
            container.safBridge.enumerateFiles(treeUri).fold(
                onSuccess = { entries ->
                    val total = entries.sumOf { it.sizeBytes.coerceAtLeast(0L) }
                    val deletable = entries.count { it.canDelete }
                    scanPreviewFlow.value = SafScanPreview(
                        treeUri = treeUri,
                        displayName = displayName,
                        entries = entries,
                        totalBytes = total,
                        deletableCount = deletable,
                        mode = mode,
                    )
                    refreshRemotes()
                },
                onFailure = { err ->
                    errorFlow.value = LogSanitizer.sanitize(err.message ?: "No se pudo analizar la carpeta SAF")
                },
            )
            busyFlow.value = false
        }
    }

    fun scanExistingFolder(folder: SafFolderEntity) {
        val mode = if (folder.deleteAfterVerify) {
            TransferOperationMode.ARCHIVE_AND_FREE
        } else {
            TransferOperationMode.COPY_ONLY
        }
        onSafTreeSelected(Uri.parse(folder.treeUri), mode)
    }

    fun revokeFolder(folder: SafFolderEntity) {
        viewModelScope.launch {
            container.safBridge.releaseTreePermission(Uri.parse(folder.treeUri))
            db.safFolderDao().deleteByUri(folder.treeUri)
            noticeFlow.value = "Carpeta '${folder.displayName}' retirada de KiwaSync."
        }
    }

    fun dismissScanPreview() {
        scanPreviewFlow.value = null
    }

    /**
     * Enqueues all scanned SAF files into Room with persistent state DISCOVERED and starts WorkManager.
     * Enforces that COPY_ONLY NEVER deletes source originals.
     */
    fun enqueueArchiveJob(
        context: Context,
        preview: SafScanPreview,
        remoteName: String,
        remoteSubPath: String,
        conflictPolicy: ConflictPolicy,
        deleteAfterVerify: Boolean,
        verifyWithHash: Boolean,
    ) {
        val cleanRemote = RemotePathUtils.cleanRemoteName(remoteName)
        if (cleanRemote.isBlank()) {
            errorFlow.value = "Selecciona una nube de destino válida."
            return
        }
        val cleanSub = runCatching { RemotePathUtils.normalizeRelativePath(remoteSubPath) }.getOrElse { err ->
            errorFlow.value = err.message ?: "Ruta de destino no válida."
            return
        }
        // Safety invariant: COPY_ONLY can NEVER delete local originals.
        val effectiveDeleteAfterVerify = if (preview.mode == TransferOperationMode.COPY_ONLY) {
            false
        } else {
            deleteAfterVerify
        }

        viewModelScope.launch {
            busyFlow.value = true
            errorFlow.value = null
            val treeStr = preview.treeUri.toString()
            db.safFolderDao().upsert(
                SafFolderEntity(
                    treeUri = treeStr,
                    displayName = preview.displayName,
                    remoteName = cleanRemote,
                    remoteSubPath = cleanSub,
                    conflictPolicy = conflictPolicy.storageValue,
                    deleteAfterVerify = effectiveDeleteAfterVerify,
                    verifyWithHash = verifyWithHash,
                    hasPermission = true,
                    lastScannedAt = System.currentTimeMillis(),
                ),
            )

            val groupId = if (effectiveDeleteAfterVerify) {
                "archive_${System.currentTimeMillis()}"
            } else {
                "copy_${System.currentTimeMillis()}"
            }
            var insertedCount = 0
            var skippedDupes = 0

            for (doc in preview.entries) {
                val targetPath = RemotePathUtils.joinRemotePath(cleanSub, doc.relativePath)
                val existing = db.transferTaskDao().findDuplicateActiveOrDone(doc.uri, cleanRemote, targetPath)
                if (existing != null) {
                    skippedDupes++
                    continue
                }
                db.transferTaskDao().insert(
                    TransferTaskEntity(
                        jobGroupId = groupId,
                        direction = TransferDirection.LOCAL_TO_REMOTE.name,
                        sourceUri = doc.uri,
                        sourceName = doc.displayName,
                        relativePath = doc.relativePath,
                        sourceSizeBytes = doc.sizeBytes,
                        sourceLastModified = doc.lastModified,
                        remoteName = cleanRemote,
                        remotePath = targetPath,
                        conflictPolicy = conflictPolicy.storageValue,
                        deleteSourceAfterVerify = effectiveDeleteAfterVerify,
                        canSafDelete = doc.canDelete,
                        state = TransferState.DISCOVERED.name,
                        safFolderTreeUri = treeStr,
                    ),
                )
                insertedCount++
            }

            scanPreviewFlow.value = null
            val displayDest = RemotePathUtils.formatRemoteDisplayPath(cleanRemote, cleanSub)
            if (insertedCount > 0) {
                val prefs = container.preferencesRepository.preferences.first()
                TransferWorker.enqueue(context, prefs)
                val modeDesc = if (effectiveDeleteAfterVerify) {
                    "archivar y eliminar solo tras verificar"
                } else {
                    "copiar sin eliminar originales"
                }
                noticeFlow.value = if (skippedDupes > 0) {
                    "$insertedCount archivos en cola → $displayDest ($modeDesc · $skippedDupes ya registrados)."
                } else {
                    "$insertedCount archivos en cola → $displayDest ($modeDesc)."
                }
                tabFlow.value = TransfersTab.QUEUE
            } else {
                noticeFlow.value = "No había archivos nuevos por encolar ($skippedDupes duplicados omitidos)."
            }
            busyFlow.value = false
        }
    }

    fun startQueueWorker(context: Context) {
        viewModelScope.launch {
            val prefs = container.preferencesRepository.preferences.first()
            TransferWorker.enqueue(context, prefs)
            noticeFlow.value = "Cola de transferencias reanudada con recuperación automática."
        }
    }

    fun cancelQueueWorker(context: Context) {
        TransferWorker.cancelAll(context)
        noticeFlow.value = "Ejecución pausada. Los originales y el estado persistente permanecen intactos."
    }

    fun retryTask(context: Context, task: TransferTaskEntity) {
        viewModelScope.launch {
            db.transferTaskDao().update(
                task.copy(
                    state = TransferState.UPLOADED_UNVERIFIED.name,
                    retryCount = 0,
                    errorMessage = null,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            val prefs = container.preferencesRepository.preferences.first()
            TransferWorker.enqueue(context, prefs)
        }
    }

    fun clearFinishedFromQueue() {
        viewModelScope.launch {
            db.transferTaskDao().clearFinishedFromQueue()
            noticeFlow.value = "Tareas finalizadas limpiadas de la vista de cola (el historial permanece guardado)."
        }
    }

    /**
     * Mandatory preview before unidirectional `sync/sync`.
     * Uses real recursive `operations/list` diff PLUS real `sync/sync` with `DryRun=true`
     * on a unique stats group. If either step fails, marks preview as NOT reliable.
     */
    fun runSyncDryRun(srcRemote: String, srcPath: String, dstRemote: String, dstPath: String) {
        val cleanSrcRemote = RemotePathUtils.cleanRemoteName(srcRemote)
        val cleanDstRemote = RemotePathUtils.cleanRemoteName(dstRemote)
        if (cleanSrcRemote.isBlank() || cleanDstRemote.isBlank()) {
            syncPreviewFlow.value = SyncPreviewState(
                srcRemote = cleanSrcRemote,
                srcPath = srcPath,
                dstRemote = cleanDstRemote,
                dstPath = dstPath,
                srcFs = "",
                dstFs = "",
                dryRunOutput = "Selecciona tanto la nube de origen como la nube de destino.",
                isRunning = false,
                isReliable = false,
            )
            return
        }

        val srcFs = runCatching { RemotePathUtils.buildRcloneFs(cleanSrcRemote, srcPath) }.getOrElse { err ->
            syncPreviewFlow.value = SyncPreviewState(
                srcRemote = cleanSrcRemote,
                srcPath = srcPath,
                dstRemote = cleanDstRemote,
                dstPath = dstPath,
                srcFs = "",
                dstFs = "",
                dryRunOutput = "Carpeta de origen no válida: ${err.message}",
                isRunning = false,
                isReliable = false,
            )
            return
        }
        val dstFs = runCatching { RemotePathUtils.buildRcloneFs(cleanDstRemote, dstPath) }.getOrElse { err ->
            syncPreviewFlow.value = SyncPreviewState(
                srcRemote = cleanSrcRemote,
                srcPath = srcPath,
                dstRemote = cleanDstRemote,
                dstPath = dstPath,
                srcFs = srcFs,
                dstFs = "",
                dryRunOutput = "Carpeta de destino no válida: ${err.message}",
                isRunning = false,
                isReliable = false,
            )
            return
        }

        if (srcFs == dstFs) {
            syncPreviewFlow.value = SyncPreviewState(
                srcRemote = cleanSrcRemote,
                srcPath = srcPath,
                dstRemote = cleanDstRemote,
                dstPath = dstPath,
                srcFs = srcFs,
                dstFs = dstFs,
                dryRunOutput = "El origen y el destino son idénticos. Elige carpetas o nubes distintas.",
                isRunning = false,
                isReliable = false,
            )
            return
        }

        val srcDisplay = RemotePathUtils.formatRemoteDisplayPath(cleanSrcRemote, srcPath)
        val dstDisplay = RemotePathUtils.formatRemoteDisplayPath(cleanDstRemote, dstPath)

        viewModelScope.launch {
            syncPreviewFlow.value = SyncPreviewState(
                srcRemote = cleanSrcRemote,
                srcPath = srcPath,
                dstRemote = cleanDstRemote,
                dstPath = dstPath,
                srcFs = srcFs,
                dstFs = dstFs,
                dryRunOutput = "Calculando diferencias reales y ejecutando dry-run en rclone…",
                isRunning = true,
                isReliable = false,
            )

            val srcListRes = container.rcClient.list(srcFs, "", recursive = true, showHash = false)
            if (srcListRes.isFailure) {
                val err = srcListRes.exceptionOrNull()
                val safe = LogSanitizer.sanitize(err?.message ?: "error al listar origen")
                val health = RemotePathUtils.classifyListError(err, safe)
                syncPreviewFlow.value = SyncPreviewState(
                    srcRemote = cleanSrcRemote,
                    srcPath = srcPath,
                    dstRemote = cleanDstRemote,
                    dstPath = dstPath,
                    srcFs = srcFs,
                    dstFs = dstFs,
                    dryRunOutput = "Previsualización no fiable: no se pudo listar $srcDisplay (${health.label}).\n$safe",
                    isRunning = false,
                    isReliable = false,
                    errorHealth = health,
                )
                return@launch
            }

            val dstListRes = container.rcClient.list(dstFs, "", recursive = true, showHash = false)
            if (dstListRes.isFailure) {
                val err = dstListRes.exceptionOrNull()
                val safe = LogSanitizer.sanitize(err?.message ?: "error al listar destino")
                val health = RemotePathUtils.classifyListError(err, safe)
                syncPreviewFlow.value = SyncPreviewState(
                    srcRemote = cleanSrcRemote,
                    srcPath = srcPath,
                    dstRemote = cleanDstRemote,
                    dstPath = dstPath,
                    srcFs = srcFs,
                    dstFs = dstFs,
                    dryRunOutput = "Previsualización no fiable: no se pudo listar $dstDisplay (${health.label}).\n$safe",
                    isRunning = false,
                    isReliable = false,
                    errorHealth = health,
                )
                return@launch
            }

            val diff = SyncDiffCalculator.compute(
                srcEntries = srcListRes.getOrThrow(),
                dstEntries = dstListRes.getOrThrow(),
            )

            // Use a unique stats group per dry-run so rclone never mixes stale errors/counts.
            val dryRunGroup = "kiwa_sync_dryrun_${System.currentTimeMillis()}"
            val res = container.rcClient.syncDir(
                srcFs = srcFs,
                dstFs = dstFs,
                dryRun = true,
                maxDelete = DEFAULT_SYNC_MAX_DELETE,
                group = dryRunGroup,
                async = false,
            )

            syncPreviewFlow.value = res.fold(
                onSuccess = { handle ->
                    val statsResult = container.rcClient.getCoreStats(dryRunGroup)
                    val stats = statsResult.getOrNull()
                    val reliable = SyncDiffCalculator.isDryRunReliable(
                        statsAvailable = stats != null,
                        statsErrors = stats?.errors,
                        statsDeletes = stats?.deletes,
                        expectedFileDeletes = diff.toDelete.size,
                    )
                    val summary = buildString {
                        append("Vista previa real completada (job #${handle.jobId}).\n")
                        append("Origen: $srcDisplay\n")
                        append("Destino: $dstDisplay\n")
                        append("Copiar nuevos: ${diff.toCopy.size} · Revisar/actualizar: ${diff.toUpdateOrCheck.size}\n")
                        append("Archivos a ELIMINAR en destino: ${diff.toDelete.size}")
                        if (stats != null) {
                            append(" (stats dry-run: deletes=${stats.deletes}, deletedDirs=${stats.deletedDirs}, errors=${stats.errors})")
                        }
                        if (!reliable) {
                            val reason = when {
                                stats == null -> "no se pudieron obtener estadísticas RC (${LogSanitizer.sanitize(statsResult.exceptionOrNull()?.message ?: "respuesta vacía")})"
                                stats.errors != 0 -> "rclone informó ${stats.errors} errores"
                                else -> "el contador de eliminaciones de rclone (${stats.deletes}) no coincide con los ${diff.toDelete.size} archivos detectados"
                            }
                            append("\nADVERTENCIA: $reason. La vista previa NO es fiable y se bloqueará la sincronización.")
                        }
                        append("\nNota: MaxDelete=$DEFAULT_SYNC_MAX_DELETE NO impide perder hasta $DEFAULT_SYNC_MAX_DELETE archivos.")
                    }
                    SyncPreviewState(
                        srcRemote = cleanSrcRemote,
                        srcPath = srcPath,
                        dstRemote = cleanDstRemote,
                        dstPath = dstPath,
                        srcFs = srcFs,
                        dstFs = dstFs,
                        dryRunOutput = summary,
                        diffPreview = diff.copy(
                            isReliable = reliable,
                            reliabilityNote = if (reliable) {
                                diff.reliabilityNote
                            } else {
                                "rclone notificó errores durante el dry-run; no puede garantizarse que sea seguro."
                            },
                        ),
                        dryRunDeletes = stats?.deletes,
                        dryRunDeletedDirs = stats?.deletedDirs,
                        dryRunTransfers = stats?.totalTransfers,
                        dryRunChecks = stats?.checks,
                        dryRunErrors = stats?.errors,
                        isRunning = false,
                        isReliable = reliable,
                    )
                },
                onFailure = { err ->
                    val safe = LogSanitizer.sanitize(err.message ?: "fallo")
                    val health = RemotePathUtils.classifyListError(err, safe)
                    SyncPreviewState(
                        srcRemote = cleanSrcRemote,
                        srcPath = srcPath,
                        dstRemote = cleanDstRemote,
                        dstPath = dstPath,
                        srcFs = srcFs,
                        dstFs = dstFs,
                        dryRunOutput = "Previsualización no fiable: el dry-run de rclone falló (${health.label}).\n$safe",
                        diffPreview = diff.copy(
                            isReliable = false,
                            reliabilityNote = "El dry-run de rclone falló; no se recomienda ejecutar sync/sync.",
                        ),
                        isRunning = false,
                        isReliable = false,
                        errorHealth = health,
                    )
                },
            )
        }
    }

    fun confirmAndExecuteSync(srcFs: String, dstFs: String) {
        val preview = syncPreviewFlow.value
        val matchesCurrentPreview = preview != null && preview.srcFs == srcFs && preview.dstFs == dstFs &&
            preview.isReliable && preview.diffPreview?.isReliable == true && !preview.isRunning
        if (!matchesCurrentPreview) {
            errorFlow.value = "Sincronización bloqueada: la vista previa no existe, no es fiable o no corresponde a estas rutas. Vuelve a calcularla."
            return
        }
        viewModelScope.launch {
            val execGroup = "kiwa_sync_exec_${System.currentTimeMillis()}"
            val res = container.rcClient.syncDir(
                srcFs = srcFs,
                dstFs = dstFs,
                dryRun = false,
                maxDelete = DEFAULT_SYNC_MAX_DELETE,
                group = execGroup,
                async = true,
            )
            syncPreviewFlow.value = null
            res.fold(
                onSuccess = { handle ->
                    val srcDisplay = RemotePathUtils.formatRemoteDisplayFromFs(srcFs)
                    val dstDisplay = RemotePathUtils.formatRemoteDisplayFromFs(dstFs)
                    container.appendLog("INFO", "Sync", "Sincronización unidireccional iniciada (job #${handle.jobId}): $srcDisplay → $dstDisplay")
                    noticeFlow.value = "Sincronización iniciada (job #${handle.jobId}): $srcDisplay → $dstDisplay"
                },
                onFailure = { err ->
                    errorFlow.value = LogSanitizer.sanitize(err.message ?: "No se pudo iniciar la sincronización")
                },
            )
        }
    }

    fun dismissSyncPreview() {
        syncPreviewFlow.value = null
    }

    fun clearNotices() {
        noticeFlow.value = null
        errorFlow.value = null
    }

    private data class DbBundle(
        val tasks: List<TransferTaskEntity>,
        val folders: List<SafFolderEntity>,
        val history: List<TransferHistoryEntity>,
        val totalFreedBytes: Long,
    )

    companion object {
        const val DEFAULT_SYNC_MAX_DELETE = 50

        fun factory(container: KiwaSyncContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    TransfersViewModel(container) as T
            }
    }
}
