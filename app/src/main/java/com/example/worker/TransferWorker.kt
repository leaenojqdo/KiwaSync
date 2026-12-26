package com.example.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.KiwaSyncApplication
import com.example.R
import com.example.core.security.LogSanitizer
import com.example.core.transfer.ConflictPolicy
import com.example.core.transfer.ConflictResolution
import com.example.core.transfer.GuardContext
import com.example.core.transfer.LocalDigestSnapshot
import com.example.core.transfer.TransferDirection
import com.example.core.transfer.TransferState
import com.example.core.transfer.TransferStateMachine
import com.example.core.transfer.VerificationEngine
import com.example.core.transfer.VerificationOutcome
import com.example.data.db.DiagnosticLogEntity
import com.example.data.db.TransferHistoryEntity
import com.example.data.db.TransferTaskEntity
import com.example.data.preferences.AppPreferences
import com.example.engine.EngineStatus
import com.example.engine.RcloneRcClient
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * WorkManager worker running real rclone transfer jobs with:
 * - Foreground service (`dataSync`) notification compliance for Android 11-16
 * - Automatic crash/reboot recovery via [TransferStateMachine.recoveryStateFor]
 * - Streaming SAF staging & SHA-256/MD5/SHA-1 digest verification
 * - Mandatory remote verification BEFORE deleting any local SAF original
 */
class TransferWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? KiwaSyncApplication ?: return Result.failure()
        val c = app.container
        val db = c.database
        val taskDao = db.transferTaskDao()
        val historyDao = db.transferHistoryDao()
        val folderDao = db.safFolderDao()
        val logDao = db.diagnosticLogDao()
        val saf = c.safBridge
        val prefs = c.preferencesRepository.preferences.first()

        ensureNotificationChannel()
        setForeground(createForegroundInfo("Preparando cola de KiwaSync…", 0, 0, true))

        // Ensure engine is initialized with vault config
        val engineStatus = c.ensureEngineReady()
        if (engineStatus !is EngineStatus.Ready) {
            val msg = when (engineStatus) {
                is EngineStatus.NotBundled -> "Motor librclone.aar no está incluido en esta compilación."
                is EngineStatus.Error -> engineStatus.message
                else -> "Motor rclone no listo ($engineStatus)."
            }
            logDao.insert(DiagnosticLogEntity(level = "ERROR", tag = "Worker", sanitizedMessage = LogSanitizer.sanitize(msg)))
            return Result.failure()
        }

        // Apply runtime options (transfers + bandwidth limit)
        val bwLimitStr = if (prefs.bandwidthLimitMbPerSec > 0) "${prefs.bandwidthLimitMbPerSec}M" else "0"
        c.rcClient.setRuntimeOptions(
            transfers = prefs.maxConcurrentTransfers,
            bwLimit = bwLimitStr,
        )

        // 1. RECOVERY PHASE: reconcile any interrupted tasks after crash, kill, or reboot
        val inFlight = taskDao.getInFlight()
        for (task in inFlight) {
            val curState = runCatching { TransferState.valueOf(task.state) }.getOrDefault(TransferState.DISCOVERED)
            val stagedIntact = task.stagedFilePath?.let { p ->
                val f = File(p)
                f.exists() && f.length() == task.sourceSizeBytes
            } ?: false
            val recovered = TransferStateMachine.recoveryStateFor(curState, stagedIntact)
            if (recovered != curState) {
                taskDao.update(
                    task.copy(
                        state = recovered.name,
                        rcloneJobId = null,
                        errorMessage = "Recuperado tras interrupción ($curState → $recovered).",
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                logDao.insert(
                    DiagnosticLogEntity(
                        level = "INFO",
                        tag = "Recovery",
                        sanitizedMessage = "Tarea #${task.id} (${task.sourceName}): $curState → $recovered",
                    ),
                )
            }
        }

        val verifier = VerificationEngine(c.rcClient)
        var anyRetryNeeded = false

        // 2. PROCESS QUEUE
        val pending = taskDao.getPendingOrInFlight()
        for ((index, initialTask) in pending.withIndex()) {
            if (isStopped) {
                initialTask.rcloneJobId?.let { jobId ->
                    c.rcClient.stopJob(jobId)
                }
                logDao.insert(DiagnosticLogEntity(level = "INFO", tag = "Worker", sanitizedMessage = "Ejecución pausada por el sistema/usuario."))
                return Result.retry()
            }

            setForeground(
                createForegroundInfo(
                    title = "Procesando ${initialTask.sourceName} (${index + 1}/${pending.size})",
                    progress = 0,
                    max = 100,
                    indeterminate = true,
                ),
            )

            // Protect remote-download .part files for the full task lifetime; manual and periodic cleanup share this registry.
            val activeDownloadTemp = if (initialTask.direction == TransferDirection.REMOTE_TO_LOCAL.name) {
                File(c.configVault.tempDir, "dl_${initialTask.id}.part")
            } else null
            activeDownloadTemp?.let(c.activeTempRegistry::markInUse)
            val shouldRetry = try {
                processSingleTask(
                    initialTask = initialTask,
                    rcClient = c.rcClient,
                    saf = saf,
                    verifier = verifier,
                    taskDao = taskDao,
                    historyDao = historyDao,
                    folderDao = folderDao,
                    logDao = logDao,
                    tempDir = c.configVault.tempDir,
                    taskIndex = index + 1,
                    totalTasks = pending.size,
                )
            } finally {
                activeDownloadTemp?.let(c.activeTempRegistry::release)
            }
            if (shouldRetry) anyRetryNeeded = true
        }

        // Only delete orphan staging files NOT belonging to active tasks
        val protectedPaths = taskDao.getActiveStagedPaths().toSet()
        c.configVault.wipeTempFiles(protectedPaths)
        logDao.trimOld()

        return if (anyRetryNeeded) Result.retry() else Result.success()
    }

    private suspend fun processSingleTask(
        initialTask: TransferTaskEntity,
        rcClient: RcloneRcClient,
        saf: com.example.core.saf.SafStorageBridge,
        verifier: VerificationEngine,
        taskDao: com.example.data.db.TransferTaskDao,
        historyDao: com.example.data.db.TransferHistoryDao,
        folderDao: com.example.data.db.SafFolderDao,
        logDao: com.example.data.db.DiagnosticLogDao,
        tempDir: File,
        taskIndex: Int,
        totalTasks: Int,
    ): Boolean {
        var task = initialTask
        val direction = runCatching { TransferDirection.valueOf(task.direction) }
            .getOrDefault(TransferDirection.LOCAL_TO_REMOTE)

        if (direction == TransferDirection.REMOTE_TO_LOCAL) {
            return processDownloadTask(task, rcClient, saf, taskDao, historyDao, logDao, tempDir)
        }

        var currentState = runCatching { TransferState.valueOf(task.state) }
            .getOrDefault(TransferState.DISCOVERED)
        val srcUri = Uri.parse(task.sourceUri)
        val remoteFs = RcloneRcClient.normalizeFs(task.remoteName)

        try {
            // Check conflict policy BEFORE uploading if not already in UPLOADED_UNVERIFIED / VERIFIED
            if (currentState == TransferState.DISCOVERED || currentState == TransferState.STAGED) {
                val remoteParent = task.remotePath.substringBeforeLast('/', "")
                val existingList = rcClient.list(remoteFs, remoteParent, recursive = false, showHash = false)
                    .getOrDefault(emptyList())
                    .map { it.path }
                    .toSet()
                val policy = ConflictPolicy.fromStorage(task.conflictPolicy)
                when (val resolution = TransferStateMachine.resolveConflictPath(task.remotePath, existingList, policy)) {
                    is ConflictResolution.Skip -> {
                        task = task.copy(
                            state = TransferState.RETAINED.name,
                            errorMessage = resolution.reason,
                            updatedAt = System.currentTimeMillis(),
                            completedAt = System.currentTimeMillis(),
                        )
                        taskDao.update(task)
                        recordHistory(historyDao, task, sourceDeleted = false, freedBytes = 0L, detail = resolution.reason)
                        return false
                    }
                    is ConflictResolution.Fail -> {
                        task = task.copy(
                            state = TransferState.FAILED.name,
                            errorMessage = resolution.reason,
                            updatedAt = System.currentTimeMillis(),
                            completedAt = System.currentTimeMillis(),
                        )
                        taskDao.update(task)
                        recordHistory(historyDao, task, sourceDeleted = false, freedBytes = 0L, detail = resolution.reason)
                        return false
                    }
                    is ConflictResolution.Proceed -> {
                        if (resolution.resolvedRemotePath != task.remotePath) {
                            task = task.copy(remotePath = resolution.resolvedRemotePath, updatedAt = System.currentTimeMillis())
                            taskDao.update(task)
                        }
                    }
                }
            }

            // STEP A: Stage from SAF with bounded streaming & SHA-256/MD5/SHA-1 computation
            if (currentState == TransferState.DISCOVERED) {
                val freshMeta = saf.inspectDocumentMetadata(srcUri)
                if (freshMeta == null) {
                    task = task.copy(
                        state = TransferState.FAILED.name,
                        errorMessage = "Archivo SAF inaccesible o permiso revocado. Se conserva el estado para revisión.",
                        updatedAt = System.currentTimeMillis(),
                    )
                    taskDao.update(task)
                    task.safFolderTreeUri?.let { folderDao.updatePermission(it, false) }
                    recordHistory(historyDao, task, sourceDeleted = false, freedBytes = 0L, detail = task.errorMessage)
                    return false
                }

                currentState = TransferState.STAGING
                task = task.copy(
                    state = currentState.name,
                    canSafDelete = freshMeta.canDelete,
                    sourceSizeBytes = freshMeta.sizeBytes,
                    sourceLastModified = freshMeta.lastModified,
                    updatedAt = System.currentTimeMillis(),
                )
                taskDao.update(task)

                val staged = saf.stageFileForUpload(
                    documentUri = srcUri,
                    expectedSizeBytes = freshMeta.sizeBytes,
                    tempDir = tempDir,
                    taskId = task.id,
                ).getOrElse { error ->
                    task = task.copy(
                        state = TransferState.RETAINED.name,
                        errorMessage = LogSanitizer.sanitize(error.message ?: "Error al preparar staging"),
                        updatedAt = System.currentTimeMillis(),
                    )
                    taskDao.update(task)
                    recordHistory(historyDao, task, sourceDeleted = false, freedBytes = 0L, detail = task.errorMessage)
                    return false
                }

                currentState = TransferState.STAGED
                task = task.copy(
                    state = currentState.name,
                    stagedFilePath = staged.stagedFile.absolutePath,
                    sourceSizeBytes = staged.bytesCopied,
                    sourceSha256 = staged.sha256Hex,
                    sourceMd5 = staged.md5Hex,
                    sourceSha1 = staged.sha1Hex,
                    updatedAt = System.currentTimeMillis(),
                )
                taskDao.update(task)
            }

            // STEP B: Upload staged file via rclone RC async job
            if (currentState == TransferState.STAGED) {
                val stagedFile = task.stagedFilePath?.let(::File)
                if (stagedFile == null || !stagedFile.exists()) {
                    task = task.copy(state = TransferState.DISCOVERED.name, stagedFilePath = null, updatedAt = System.currentTimeMillis())
                    taskDao.update(task)
                    return true
                }

                val group = "kiwa_task_${task.id}"
                val jobHandle = rcClient.copyFile(
                    srcFs = stagedFile.parentFile?.absolutePath ?: tempDir.absolutePath,
                    srcRemote = stagedFile.name,
                    dstFs = remoteFs,
                    dstRemote = task.remotePath,
                    async = true,
                    group = group,
                ).getOrElse { error ->
                    return handleFailureOrRetry(task, taskDao, historyDao, logDao, error.message ?: "Error al iniciar subida")
                }

                currentState = TransferState.UPLOADING
                task = task.copy(
                    state = currentState.name,
                    rcloneJobId = jobHandle.jobId,
                    updatedAt = System.currentTimeMillis(),
                )
                taskDao.update(task)

                // Poll job status & real transfer statistics
                while (true) {
                    if (isStopped) {
                        rcClient.stopJob(jobHandle.jobId)
                        return true
                    }
                    delay(700L)
                    val stats = rcClient.getCoreStats(group).getOrNull()
                    if (stats != null) {
                        val pct = if (task.sourceSizeBytes > 0L) {
                            ((stats.bytes * 100L) / task.sourceSizeBytes).toInt().coerceIn(0, 100)
                        } else {
                            0
                        }
                        task = task.copy(
                            bytesTransferred = stats.bytes,
                            speedBytesPerSec = stats.speedBytesPerSec,
                            updatedAt = System.currentTimeMillis(),
                        )
                        taskDao.update(task)
                        setForeground(
                            createForegroundInfo(
                                title = "Subiendo ${task.sourceName} ($taskIndex/$totalTasks)",
                                progress = pct,
                                max = 100,
                                indeterminate = false,
                            ),
                        )
                    }
                    val status = rcClient.getJobStatus(jobHandle.jobId).getOrNull()
                    if (status != null && status.finished) {
                        if (!status.success) {
                            return handleFailureOrRetry(task, taskDao, historyDao, logDao, status.error.ifBlank { "Error en rclone copyfile" })
                        }
                        break
                    }
                }

                currentState = TransferState.UPLOADED_UNVERIFIED
                task = task.copy(
                    state = currentState.name,
                    bytesTransferred = task.sourceSizeBytes,
                    rcloneJobId = null,
                    updatedAt = System.currentTimeMillis(),
                )
                taskDao.update(task)
            }

            // STEP C: Mandatory remote verification (size + hash or readback fallback + source immutability)
            if (currentState == TransferState.UPLOADED_UNVERIFIED) {
                val freshMeta = saf.inspectDocumentMetadata(srcUri)
                val outcome = verifier.verifyRemoteObject(
                    remoteFs = remoteFs,
                    remotePath = task.remotePath,
                    originalSnapshot = LocalDigestSnapshot(
                        sizeBytes = task.sourceSizeBytes,
                        lastModified = task.sourceLastModified,
                        sha256Hex = task.sourceSha256,
                        md5Hex = task.sourceMd5,
                        sha1Hex = task.sourceSha1,
                    ),
                    currentSourceSize = freshMeta?.sizeBytes,
                    currentSourceLastModified = freshMeta?.lastModified,
                    fallbackTempDir = tempDir,
                    availableTempBytes = saf.availableStagingBytes(tempDir),
                )

                when (outcome) {
                    is VerificationOutcome.Failed -> {
                        task = task.copy(
                            state = TransferState.RETAINED.name,
                            verificationPassed = false,
                            remoteSizeBytes = outcome.remoteSizeBytes,
                            errorMessage = outcome.reason,
                            updatedAt = System.currentTimeMillis(),
                            completedAt = System.currentTimeMillis(),
                        )
                        taskDao.update(task)
                        cleanupTaskStaging(task)
                        recordHistory(historyDao, task, sourceDeleted = false, freedBytes = 0L, detail = outcome.reason)
                        return false
                    }
                    is VerificationOutcome.Verified -> {
                        currentState = TransferState.VERIFIED
                        task = task.copy(
                            state = currentState.name,
                            verificationPassed = true,
                            verificationMethod = outcome.method,
                            remoteSizeBytes = outcome.remoteSizeBytes,
                            remoteHashType = outcome.matchedHashType,
                            remoteHashValue = outcome.matchedHashValue,
                            canSafDelete = freshMeta?.canDelete ?: task.canSafDelete,
                            updatedAt = System.currentTimeMillis(),
                        )
                        taskDao.update(task)
                    }
                }
            }

            // STEP D: Delete source ONLY when every single state-machine guard passes
            if (currentState == TransferState.VERIFIED) {
                val guard = GuardContext(
                    verificationPassed = task.verificationPassed,
                    deleteSourceAfterVerify = task.deleteSourceAfterVerify,
                    canSafDelete = task.canSafDelete,
                    sourceUnchanged = true,
                )

                if (TransferStateMachine.canTransition(TransferState.VERIFIED, TransferState.DELETE_PENDING, guard)) {
                    currentState = TransferState.DELETE_PENDING
                    task = task.copy(state = currentState.name, updatedAt = System.currentTimeMillis())
                    taskDao.update(task)

                    val deleted = saf.deleteDocument(srcUri).getOrDefault(false)
                    cleanupTaskStaging(task)
                    if (deleted) {
                        val freed = task.sourceSizeBytes.coerceAtLeast(0L)
                        task = task.copy(
                            state = TransferState.COMPLETED.name,
                            errorMessage = null,
                            updatedAt = System.currentTimeMillis(),
                            completedAt = System.currentTimeMillis(),
                        )
                        taskDao.update(task)
                        task.safFolderTreeUri?.let { folderDao.addFreedBytes(it, freed) }
                        recordHistory(
                            historyDao,
                            task,
                            sourceDeleted = true,
                            freedBytes = freed,
                            detail = "Verificado (${task.verificationMethod}) y original eliminado.",
                        )
                    } else {
                        task = task.copy(
                            state = TransferState.RETAINED.name,
                            errorMessage = "Copia verificada, pero el proveedor SAF no permitió eliminar el original.",
                            updatedAt = System.currentTimeMillis(),
                            completedAt = System.currentTimeMillis(),
                        )
                        taskDao.update(task)
                        recordHistory(historyDao, task, sourceDeleted = false, freedBytes = 0L, detail = task.errorMessage)
                    }
                } else {
                    // Original kept intentionally or SAF doesn't allow delete
                    cleanupTaskStaging(task)
                    val msg = if (!task.deleteSourceAfterVerify) {
                        "Copia verificada (${task.verificationMethod}). Original conservado según configuración."
                    } else {
                        "Copia verificada (${task.verificationMethod}), pero SAF no permite eliminar este archivo. Original conservado."
                    }
                    task = task.copy(
                        state = TransferState.COMPLETED.name,
                        errorMessage = null,
                        updatedAt = System.currentTimeMillis(),
                        completedAt = System.currentTimeMillis(),
                    )
                    taskDao.update(task)
                    recordHistory(historyDao, task, sourceDeleted = false, freedBytes = 0L, detail = msg)
                }
            }
            return false
        } catch (e: Exception) {
            return handleFailureOrRetry(task, taskDao, historyDao, logDao, e.message ?: "Error inesperado")
        }
    }

    private suspend fun processDownloadTask(
        initialTask: TransferTaskEntity,
        rcClient: RcloneRcClient,
        saf: com.example.core.saf.SafStorageBridge,
        taskDao: com.example.data.db.TransferTaskDao,
        historyDao: com.example.data.db.TransferHistoryDao,
        logDao: com.example.data.db.DiagnosticLogDao,
        tempDir: File,
    ): Boolean {
        var task = initialTask.copy(state = TransferState.UPLOADING.name, updatedAt = System.currentTimeMillis())
        taskDao.update(task)
        val tmpFile = File(tempDir, "dl_${task.id}.part")
        return try {
            val remoteFs = RcloneRcClient.normalizeFs(task.remoteName)
            val res = rcClient.copyFile(
                srcFs = remoteFs,
                srcRemote = task.remotePath,
                dstFs = tempDir.absolutePath,
                dstRemote = tmpFile.name,
                async = false,
            )
            if (res.isFailure || !tmpFile.exists()) {
                return handleFailureOrRetry(
                    task,
                    taskDao,
                    historyDao,
                    logDao,
                    res.exceptionOrNull()?.message ?: "Descarga remota fallida",
                )
            }
            val destTree = Uri.parse(task.sourceUri)
            val writeRes = saf.writeFileToTree(destTree, task.sourceName, "application/octet-stream", tmpFile)
            tmpFile.delete()
            if (writeRes.isFailure) {
                return handleFailureOrRetry(
                    task,
                    taskDao,
                    historyDao,
                    logDao,
                    writeRes.exceptionOrNull()?.message ?: "Error al escribir archivo descargado en SAF",
                )
            }
            task = task.copy(
                state = TransferState.COMPLETED.name,
                bytesTransferred = task.sourceSizeBytes,
                verificationPassed = true,
                verificationMethod = "DOWNLOAD_COMPLETE",
                updatedAt = System.currentTimeMillis(),
                completedAt = System.currentTimeMillis(),
            )
            taskDao.update(task)
            recordHistory(historyDao, task, sourceDeleted = false, freedBytes = 0L, detail = "Descarga completada.")
            false
        } catch (e: Exception) {
            tmpFile.delete()
            handleFailureOrRetry(task, taskDao, historyDao, logDao, e.message ?: "Error en descarga")
        }
    }

    private suspend fun handleFailureOrRetry(
        task: TransferTaskEntity,
        taskDao: com.example.data.db.TransferTaskDao,
        historyDao: com.example.data.db.TransferHistoryDao,
        logDao: com.example.data.db.DiagnosticLogDao,
        rawError: String,
    ): Boolean {
        val clean = LogSanitizer.sanitize(rawError)
        val nextRetry = task.retryCount + 1
        val canRetry = nextRetry <= task.maxRetries
        val updated = task.copy(
            state = if (canRetry) TransferState.UPLOADED_UNVERIFIED.name else TransferState.FAILED.name,
            retryCount = nextRetry,
            errorMessage = clean,
            rcloneJobId = null,
            updatedAt = System.currentTimeMillis(),
            completedAt = if (canRetry) null else System.currentTimeMillis(),
        )
        taskDao.update(updated)
        logDao.insert(
            DiagnosticLogEntity(
                level = if (canRetry) "WARN" else "ERROR",
                tag = "Transfer",
                sanitizedMessage = "Tarea #${task.id} (${task.sourceName}) fallo $nextRetry/${task.maxRetries}: $clean",
            ),
        )
        if (!canRetry) {
            recordHistory(historyDao, updated, sourceDeleted = false, freedBytes = 0L, detail = clean)
        }
        return canRetry
    }

    private suspend fun recordHistory(
        historyDao: com.example.data.db.TransferHistoryDao,
        task: TransferTaskEntity,
        sourceDeleted: Boolean,
        freedBytes: Long,
        detail: String?,
    ) {
        historyDao.insert(
            TransferHistoryEntity(
                taskId = task.id,
                sourceName = task.sourceName,
                destination = "${task.remoteName}:${task.remotePath}",
                direction = task.direction,
                sizeBytes = task.sourceSizeBytes,
                finalState = task.state,
                verificationMethod = task.verificationMethod,
                sourceDeleted = sourceDeleted,
                freedBytes = freedBytes,
                detailMessage = detail?.let(LogSanitizer::sanitize),
            ),
        )
    }

    private fun cleanupTaskStaging(task: TransferTaskEntity) {
        task.stagedFilePath?.let { path ->
            runCatching { File(path).delete() }
        }
    }

    private fun ensureNotificationChannel() {
        val nm = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Transferencias KiwaSync",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    private fun createForegroundInfo(
        title: String,
        progress: Int,
        max: Int,
        indeterminate: Boolean,
    ): ForegroundInfo {
        val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("KiwaSync")
            .setContentText(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(max, progress, indeterminate)
            .build()
        return ForegroundInfo(
            NOTIFICATION_ID,
            notif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    companion object {
        const val UNIQUE_WORK_NAME = "kiwasync_transfer_queue"
        private const val CHANNEL_ID = "kiwasync_transfers"
        private const val NOTIFICATION_ID = 2042

        fun enqueue(context: Context, prefs: AppPreferences) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(
                    if (prefs.unmeteredNetworkOnly) NetworkType.UNMETERED else NetworkType.CONNECTED,
                )
                .setRequiresBatteryNotLow(prefs.requireBatteryNotLow)
                .build()

            val request = OneTimeWorkRequestBuilder<TransferWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(
                    androidx.work.BackoffPolicy.EXPONENTIAL,
                    30L,
                    TimeUnit.SECONDS,
                )
                .build()

            WorkManager.getInstance(context)
                .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
        }
    }
}
