package com.example.feature.transfers

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.core.remote.RemotePathUtils
import com.example.core.transfer.ConflictPolicy
import com.example.core.transfer.TransferState
import com.example.core.ui.FormatUtils
import com.example.core.ui.components.KiwaKeyValueRow
import com.example.core.ui.components.KiwaPanel
import com.example.core.ui.components.KiwaRecessedWell
import com.example.core.ui.components.KiwaSegmentedControl
import com.example.core.ui.components.KiwaStatusBadge
import com.example.core.ui.components.KiwaTactileButton
import com.example.core.ui.components.SegmentedOption
import com.example.core.ui.components.StatusTone
import com.example.core.ui.theme.KiwaTheme
import com.example.data.db.TransferTaskEntity
import com.example.engine.EngineStatus

@Composable
fun TransfersScreen(
    state: TransfersUiState,
    viewModel: TransfersViewModel,
    modifier: Modifier = Modifier,
) {
    val p = KiwaTheme.palette
    val context = LocalContext.current

    var pendingSafMode by remember { mutableStateOf(TransferOperationMode.COPY_ONLY) }
    var showSyncDialog by remember { mutableStateOf(false) }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.onSafTreeSelected(uri, pendingSafMode)
        }
    }

    val tabOptions = listOf(
        SegmentedOption(TransfersTab.QUEUE, "Cola (${state.tasks.size})", "transfers_tab_queue"),
        SegmentedOption(TransfersTab.FOLDERS, "Carpetas", "transfers_tab_folders"),
        SegmentedOption(TransfersTab.HISTORY, "Historial", "transfers_tab_history"),
    )

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 640.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "hero") {
                KiwaPanel {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Traspasos",
                                style = MaterialTheme.typography.headlineMedium,
                                color = p.textPrimary,
                            )
                            Text(
                                text = "Elige claramente entre copiar, archivar con borrado verificado o sincronizar.",
                                style = MaterialTheme.typography.bodySmall,
                                color = p.textSecondary,
                            )
                        }
                        KiwaStatusBadge(
                            label = "Liberado: ${FormatUtils.formatBytes(state.totalFreedBytes)}",
                            tone = StatusTone.SUCCESS,
                        )
                    }

                    if (state.engineStatus is EngineStatus.NotBundled) {
                        Spacer(modifier = Modifier.height(10.dp))
                        KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "Puedes explorar y preparar carpetas SAF desde ya; la subida, verificación y sincronización real se ejecutarán cuando app/libs/librclone.aar esté enlazado.",
                                style = MaterialTheme.typography.bodySmall,
                                color = p.statusWarning,
                            )
                        }
                    }

                    state.notice?.let { msg ->
                        Spacer(modifier = Modifier.height(8.dp))
                        KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                            Text(msg, style = MaterialTheme.typography.bodySmall, color = p.accentAqua)
                        }
                    }
                    state.error?.let { err ->
                        Spacer(modifier = Modifier.height(8.dp))
                        KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                            Text(err, style = MaterialTheme.typography.bodySmall, color = p.statusDanger)
                        }
                    }
                }
            }

            // A. Copy only (SAF -> cloud, never deletes)
            item(key = "op_copy") {
                OperationCard(
                    title = "A. Copiar a la nube",
                    badge = "Sin borrar origen",
                    badgeTone = StatusTone.SUCCESS,
                    description = "Selecciona una carpeta local del teléfono (SAF) y una carpeta del remoto. Copia y verifica integridad sin eliminar nada del dispositivo.",
                    actionLabel = "Copiar carpeta a la nube",
                    actionIcon = Icons.Outlined.CloudUpload,
                    primary = true,
                    enabled = true,
                    testTag = "copy_to_cloud_button",
                    onAction = {
                        pendingSafMode = TransferOperationMode.COPY_ONLY
                        folderPickerLauncher.launch(null)
                    },
                )
            }

            // B. Archive and free space (SAF -> cloud, optional delete OFF by default)
            item(key = "op_archive") {
                OperationCard(
                    title = "B. Archivar y liberar espacio",
                    badge = "Borrado opcional",
                    badgeTone = StatusTone.WARNING,
                    description = "Copia verificada desde SAF. El borrado de originales está desactivado por defecto y solo ocurre si todas las comprobaciones tienen éxito.",
                    actionLabel = "Archivar carpeta SAF",
                    actionIcon = Icons.Outlined.VerifiedUser,
                    primary = false,
                    enabled = true,
                    testTag = "pick_saf_folder_button",
                    onAction = {
                        pendingSafMode = TransferOperationMode.ARCHIVE_AND_FREE
                        folderPickerLauncher.launch(null)
                    },
                )
            }

            // C. Remote-to-remote sync (advanced, unidirectional, potentially destructive)
            item(key = "op_sync") {
                OperationCard(
                    title = "C. Sincronizar entre remotos",
                    badge = "Avanzada · sync/sync",
                    badgeTone = StatusTone.DANGER,
                    description = "Sincronización unidireccional de una nube a otra. Puede eliminar archivos de la nube de destino que no existan en la nube de origen. Requiere vista previa antes de ejecutar.",
                    actionLabel = "Configurar sincronización",
                    actionIcon = Icons.Outlined.Sync,
                    primary = false,
                    enabled = state.engineStatus is EngineStatus.Ready,
                    testTag = "open_sync_dialog_button",
                    onAction = { showSyncDialog = true },
                )
            }

            item(key = "queue_controls") {
                KiwaPanel(contentPadding = PaddingValues(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        KiwaTactileButton(
                            label = "Reanudar cola",
                            icon = Icons.Outlined.PlayArrow,
                            onClick = { viewModel.startQueueWorker(context) },
                            primary = false,
                            enabled = state.engineStatus is EngineStatus.Ready && state.tasks.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                        )
                        KiwaTactileButton(
                            label = "Pausar",
                            icon = Icons.Outlined.Pause,
                            onClick = { viewModel.cancelQueueWorker(context) },
                            primary = false,
                            modifier = Modifier.weight(0.7f),
                        )
                    }
                }
            }

            item(key = "tabs") {
                KiwaSegmentedControl(
                    options = tabOptions,
                    selected = state.activeTab,
                    onSelect = viewModel::selectTab,
                )
            }

            when (state.activeTab) {
                TransfersTab.QUEUE -> {
                    if (state.tasks.isEmpty()) {
                        item(key = "queue_empty") {
                            KiwaPanel {
                                Text("La cola persistente está vacía.", style = MaterialTheme.typography.titleMedium, color = p.textPrimary)
                                Text(
                                    "Usa «Copiar a la nube» o «Archivar y liberar espacio» para añadir archivos con verificación.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = p.textSecondary,
                                )
                            }
                        }
                    } else {
                        item(key = "queue_actions") {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = viewModel::clearFinishedFromQueue) {
                                    Icon(Icons.Outlined.CleaningServices, contentDescription = null)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Limpiar finalizadas")
                                }
                            }
                        }
                        items(state.tasks, key = { it.id }) { task ->
                            TaskCard(
                                task = task,
                                onRetry = { viewModel.retryTask(context, task) },
                            )
                        }
                    }
                }

                TransfersTab.FOLDERS -> {
                    if (state.folders.isEmpty()) {
                        item(key = "folders_empty") {
                            KiwaPanel {
                                Text("No hay carpetas SAF vinculadas.", style = MaterialTheme.typography.titleMedium, color = p.textPrimary)
                                Text(
                                    "Al elegir una carpeta, KiwaSync conserva el permiso persistente para analizarla y reanudar copias tras reinicios.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = p.textSecondary,
                                )
                            }
                        }
                    } else {
                        items(state.folders, key = { it.treeUri }) { folder ->
                            KiwaPanel {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(folder.displayName, style = MaterialTheme.typography.titleMedium, color = p.textPrimary)
                                        Text(
                                            "Destino: ${RemotePathUtils.formatRemoteDisplayPath(folder.remoteName, folder.remoteSubPath)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = p.textSecondary,
                                        )
                                    }
                                    KiwaStatusBadge(
                                        label = if (folder.hasPermission) "Permiso activo" else "Revocado",
                                        tone = if (folder.hasPermission) StatusTone.SUCCESS else StatusTone.DANGER,
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                                    KiwaKeyValueRow("Espacio liberado", FormatUtils.formatBytes(folder.totalFreedBytes), monoValue = true)
                                    Spacer(modifier = Modifier.height(4.dp))
                                    KiwaKeyValueRow("Eliminar tras verificar", if (folder.deleteAfterVerify) "Activado" else "Conservar original")
                                    Spacer(modifier = Modifier.height(4.dp))
                                    KiwaKeyValueRow("Política de conflictos", ConflictPolicy.fromStorage(folder.conflictPolicy).label)
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    KiwaTactileButton(
                                        label = if (folder.deleteAfterVerify) "Analizar y archivar" else "Analizar y copiar",
                                        icon = Icons.Outlined.FolderOpen,
                                        onClick = { viewModel.scanExistingFolder(folder) },
                                        primary = false,
                                        modifier = Modifier.weight(1f),
                                    )
                                    IconButton(onClick = { viewModel.revokeFolder(folder) }) {
                                        Icon(Icons.Outlined.DeleteOutline, contentDescription = "Revocar carpeta", tint = p.statusDanger)
                                    }
                                }
                            }
                        }
                    }
                }

                TransfersTab.HISTORY -> {
                    if (state.history.isEmpty()) {
                        item(key = "history_empty") {
                            KiwaPanel {
                                Text("Sin registros en el historial.", style = MaterialTheme.typography.titleMedium, color = p.textPrimary)
                                Text(
                                    "Cada archivo verificado, retenido o fallido queda auditado aquí de forma persistente.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = p.textSecondary,
                                )
                            }
                        }
                    } else {
                        items(state.history, key = { it.id }) { h ->
                            val tone = when (h.finalState) {
                                TransferState.COMPLETED.name -> StatusTone.SUCCESS
                                TransferState.RETAINED.name -> StatusTone.WARNING
                                else -> StatusTone.DANGER
                            }
                            KiwaPanel(contentPadding = PaddingValues(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        h.sourceName,
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = p.textPrimary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    KiwaStatusBadge(label = h.finalState, tone = tone)
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(RemotePathUtils.formatRemoteDisplayFromFs(h.destination), style = MaterialTheme.typography.labelSmall, color = p.textSecondary)
                                h.verificationMethod?.let {
                                    Text("Verificación: $it", style = MaterialTheme.typography.labelSmall, color = p.accentAqua)
                                }
                                h.detailMessage?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = p.textMuted)
                                }
                                if (h.sourceDeleted) {
                                    Text(
                                        "Original eliminado · Liberado ${FormatUtils.formatBytes(h.freedBytes)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = p.statusSuccess,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    state.scanPreview?.let { preview ->
        SafTransferDialog(
            preview = preview,
            availableRemotes = state.availableRemotes,
            onListRemoteFolders = viewModel::listRemoteFolders,
            onConfirm = { remoteName, subPath, policy, deleteAfterVerify, verifyHash ->
                viewModel.enqueueArchiveJob(context, preview, remoteName, subPath, policy, deleteAfterVerify, verifyHash)
            },
            onDismiss = viewModel::dismissScanPreview,
        )
    }

    if (showSyncDialog) {
        SyncRemotesDialog(
            availableRemotes = state.availableRemotes,
            preview = state.syncPreview,
            onListRemoteFolders = viewModel::listRemoteFolders,
            onRunDryRun = viewModel::runSyncDryRun,
            onInvalidatePreview = viewModel::dismissSyncPreview,
            onConfirmSync = { src, dst ->
                viewModel.confirmAndExecuteSync(src, dst)
                showSyncDialog = false
            },
            onDismiss = {
                viewModel.dismissSyncPreview()
                showSyncDialog = false
            },
        )
    }
}

@Composable
private fun OperationCard(
    title: String,
    badge: String,
    badgeTone: StatusTone,
    description: String,
    actionLabel: String,
    actionIcon: androidx.compose.ui.graphics.vector.ImageVector,
    primary: Boolean,
    enabled: Boolean,
    testTag: String,
    onAction: () -> Unit,
) {
    val p = KiwaTheme.palette
    KiwaPanel {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = p.textPrimary,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            KiwaStatusBadge(label = badge, tone = badgeTone)
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = p.textSecondary,
        )
        Spacer(modifier = Modifier.height(10.dp))
        KiwaTactileButton(
            label = actionLabel,
            icon = actionIcon,
            onClick = onAction,
            primary = primary,
            enabled = enabled,
            testTag = testTag,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun TaskCard(
    task: TransferTaskEntity,
    onRetry: () -> Unit,
) {
    val p = KiwaTheme.palette
    val stateEnum = runCatching { TransferState.valueOf(task.state) }.getOrDefault(TransferState.DISCOVERED)
    val tone = when (stateEnum) {
        TransferState.VERIFIED, TransferState.COMPLETED -> StatusTone.SUCCESS
        TransferState.UPLOADING, TransferState.STAGING, TransferState.STAGED -> StatusTone.INFO
        TransferState.UPLOADED_UNVERIFIED, TransferState.DELETE_PENDING, TransferState.RETAINED -> StatusTone.WARNING
        TransferState.FAILED -> StatusTone.DANGER
        TransferState.DISCOVERED -> StatusTone.NEUTRAL
    }
    val progress = if (task.sourceSizeBytes > 0L) {
        (task.bytesTransferred.toFloat() / task.sourceSizeBytes.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }

    KiwaPanel(contentPadding = PaddingValues(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                task.sourceName,
                style = MaterialTheme.typography.titleMedium,
                color = p.textPrimary,
                modifier = Modifier.weight(1f),
            )
            KiwaStatusBadge(label = task.state, tone = tone)
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            RemotePathUtils.formatRemoteDisplayPath(task.remoteName, task.remotePath),
            style = MaterialTheme.typography.labelSmall,
            color = p.textSecondary,
        )
        Spacer(modifier = Modifier.height(6.dp))
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth(),
            color = p.primary,
            trackColor = p.recessedBg,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                "${FormatUtils.formatBytes(task.bytesTransferred)} / ${FormatUtils.formatBytes(task.sourceSizeBytes)}",
                style = MaterialTheme.typography.labelSmall,
                color = p.textMuted,
            )
            Text(
                FormatUtils.formatSpeed(task.speedBytesPerSec),
                style = MaterialTheme.typography.labelSmall,
                color = p.accentAqua,
            )
        }
        if (task.verificationPassed) {
            Spacer(modifier = Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.VerifiedUser, contentDescription = null, tint = p.statusSuccess)
                Spacer(modifier = Modifier.width(6.dp))
                Text("Verificado: ${task.verificationMethod}", style = MaterialTheme.typography.labelSmall, color = p.statusSuccess)
            }
        }
        task.errorMessage?.let { err ->
            Spacer(modifier = Modifier.height(6.dp))
            Text(err, style = MaterialTheme.typography.bodySmall, color = if (stateEnum == TransferState.RETAINED) p.statusWarning else p.statusDanger)
        }
        if (stateEnum == TransferState.FAILED || stateEnum == TransferState.RETAINED) {
            Spacer(modifier = Modifier.height(8.dp))
            KiwaTactileButton(
                label = "Reintentar verificación / envío",
                icon = Icons.Outlined.Refresh,
                onClick = onRetry,
                primary = false,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
