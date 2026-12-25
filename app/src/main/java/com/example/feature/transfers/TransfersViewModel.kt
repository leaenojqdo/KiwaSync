package com.example.feature.transfers

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.KiwaSyncContainer
import com.example.core.saf.SafDocumentEntry
import com.example.core.security.LogSanitizer
import com.example.core.transfer.ConflictPolicy
import com.example.core.transfer.TransferDirection
import com.example.core.transfer.TransferState
import com.example.data.db.SafFolderEntity
import com.example.data.db.TransferHistoryEntity
import com.example.data.db.TransferTaskEntity
import com.example.engine.EngineStatus
import com.example.engine.RcloneRcClient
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

@Immutable
data class SafScanPreview(
    val treeUri: Uri,
    val displayName: String,
    val entries: List<SafDocumentEntry>,
    val totalBytes: Long,
    val deletableCount: Int,
)

@Immutable
data class SyncPreviewState(
    val srcFs: String,
    val dstFs: String,
    val dryRunOutput: String,
    val isRunning: Boolean = false,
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
     * Step 1 of safe local storage liberation: persist SAF permission & scan files without deleting anything.
     */
    fun onSafTreeSelected(treeUri: Uri) {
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
        onSafTreeSelected(Uri.parse(folder.treeUri))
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
     * Enforces explicit conflict policy and verification-before-delete flags.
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
        val cleanRemote = remoteName.trim()
        if (cleanRemote.isBlank()) {
            errorFlow.value = "Selecciona un remoto destino válido antes de archivar."
            return
        }
        val cleanSub = remoteSubPath.trim().trim('/')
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
                    deleteAfterVerify = deleteAfterVerify,
                    verifyWithHash = verifyWithHash,
                    hasPermission = true,
                    lastScannedAt = System.currentTimeMillis(),
                ),
            )

            val groupId = "archive_${System.currentTimeMillis()}"
            var insertedCount = 0
            var skippedDupes = 0

            for (doc in preview.entries) {
                val targetPath = if (cleanSub.isEmpty()) doc.relativePath else "$cleanSub/${doc.relativePath}"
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
                        deleteSourceAfterVerify = deleteAfterVerify,
                        canSafDelete = doc.canDelete,
                        state = TransferState.DISCOVERED.name,
                        safFolderTreeUri = treeStr,
                    ),
                )
                insertedCount++
            }

            scanPreviewFlow.value = null
            if (insertedCount > 0) {
                val prefs = container.preferencesRepository.preferences.first()
                TransferWorker.enqueue(context, prefs)
                noticeFlow.value = if (skippedDupes > 0) {
                    "$insertedCount archivos en cola ($skippedDupes ya registrados)."
                } else {
                    "$insertedCount archivos añadidos a la cola segura de KiwaSync."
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
     * Mandatory dry-run preview before any destructive unidirectional sync.
     */
    fun runSyncDryRun(srcRemote: String, srcPath: String, dstRemote: String, dstPath: String) {
        val srcFs = "${RcloneRcClient.normalizeFs(srcRemote)}${srcPath.trim('/')}"
        val dstFs = "${RcloneRcClient.normalizeFs(dstRemote)}${dstPath.trim('/')}"
        viewModelScope.launch {
            syncPreviewFlow.value = SyncPreviewState(srcFs = srcFs, dstFs = dstFs, dryRunOutput = "Ejecutando vista previa (dry-run)…", isRunning = true)
            val res = container.rcClient.syncDir(
                srcFs = srcFs,
                dstFs = dstFs,
                dryRun = true,
                maxDelete = 50,
                group = "kiwa_sync_dryrun",
                async = false,
            )
            syncPreviewFlow.value = res.fold(
                onSuccess = { handle ->
                    val stats = container.rcClient.getCoreStats("kiwa_sync_dryrun").getOrNull()
                    val summary = if (stats != null) {
                        "Dry-run completado (job #${handle.jobId}):\n" +
                            "Transferencias estimadas: ${stats.totalTransfers}\n" +
                            "Comprobaciones: ${stats.checks}\n" +
                            "Errores: ${stats.errors}\n" +
                            "Confirma solo si estás seguro de aplicar estos cambios."
                    } else {
                        "Vista previa completada correctamente sin modificar archivos."
                    }
                    SyncPreviewState(srcFs = srcFs, dstFs = dstFs, dryRunOutput = summary, isRunning = false)
                },
                onFailure = { err ->
                    SyncPreviewState(
                        srcFs = srcFs,
                        dstFs = dstFs,
                        dryRunOutput = "Error en vista previa: ${LogSanitizer.sanitize(err.message ?: "fallo")}",
                        isRunning = false,
                    )
                },
            )
        }
    }

    fun confirmAndExecuteSync(srcFs: String, dstFs: String) {
        viewModelScope.launch {
            val res = container.rcClient.syncDir(
                srcFs = srcFs,
                dstFs = dstFs,
                dryRun = false,
                maxDelete = 50,
                group = "kiwa_sync_exec",
                async = true,
            )
            syncPreviewFlow.value = null
            res.fold(
                onSuccess = { handle ->
                    container.appendLog("INFO", "Sync", "Sincronización iniciada (job #${handle.jobId}): $srcFs → $dstFs")
                    noticeFlow.value = "Sincronización iniciada en rclone (job #${handle.jobId})."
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
        fun factory(container: KiwaSyncContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    TransfersViewModel(container) as T
            }
    }
}
