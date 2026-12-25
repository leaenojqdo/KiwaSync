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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.onSafTreeSelected(uri)
        }
    }

    var showSyncDialog by remember { mutableStateOf(false) }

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
                                text = "Liberar espacio y traspasos",
                                style = MaterialTheme.typography.headlineMedium,
                                color = p.textPrimary,
                            )
                            Text(
                                text = "Verificación obligatoria antes de eliminar originales SAF",
                                style = MaterialTheme.typography.bodySmall,
                                color = p.textSecondary,
                            )
                        }
                        KiwaStatusBadge(
                            label = "Liberado: ${FormatUtils.formatBytes(state.totalFreedBytes)}",
                            tone = StatusTone.SUCCESS,
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        KiwaTactileButton(
                            label = "Elegir carpeta SAF",
                            icon = Icons.Outlined.CreateNewFolder,
                            onClick = { folderPickerLauncher.launch(null) },
                            primary = true,
                            testTag = "pick_saf_folder_button",
                            modifier = Modifier.weight(1f),
                        )
                        KiwaTactileButton(
                            label = "Sync (dry-run)",
                            icon = Icons.Outlined.Sync,
                            onClick = { showSyncDialog = true },
                            primary = false,
                            enabled = state.engineStatus is EngineStatus.Ready,
                            testTag = "open_sync_dialog_button",
                            modifier = Modifier.weight(0.85f),
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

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
                            modifier = Modifier.weight(0.65f),
                        )
                    }

                    if (state.engineStatus is EngineStatus.NotBundled) {
                        Spacer(modifier = Modifier.height(10.dp))
                        KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "Puedes explorar y preparar carpetas SAF desde ya; la subida y verificación remota real se ejecutará cuando app/libs/librclone.aar esté enlazado en la compilación.",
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
                                    "Selecciona una carpeta local con SAF para analizar archivos y planificar una transferencia verificada.",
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
                                            "Destino: ${folder.remoteName}:${folder.remoteSubPath}",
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
                                        label = "Analizar y archivar",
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
                                Text(h.destination, style = MaterialTheme.typography.labelSmall, color = p.textSecondary)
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
        SafArchiveDialog(
            preview = preview,
            availableRemotes = state.availableRemotes,
            onConfirm = { remoteName, subPath, policy, deleteAfterVerify, verifyHash ->
                viewModel.enqueueArchiveJob(context, preview, remoteName, subPath, policy, deleteAfterVerify, verifyHash)
            },
            onDismiss = viewModel::dismissScanPreview,
        )
    }

    if (showSyncDialog) {
        SyncDialog(
            availableRemotes = state.availableRemotes,
            preview = state.syncPreview,
            onRunDryRun = viewModel::runSyncDryRun,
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
            "${task.remoteName}:${task.remotePath}",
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


@Composable
private fun RemoteDropdownField(
    label: String,
    selectedRemote: String,
    availableRemotes: List<String>,
    onRemoteSelected: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = selectedRemote,
            onValueChange = {},
            readOnly = true,
            enabled = availableRemotes.isNotEmpty(),
            label = { Text(label) },
            placeholder = { Text(if (availableRemotes.isEmpty()) "No hay remotos importados" else "Seleccionar remoto") },
            trailingIcon = {
                IconButton(
                    onClick = { expanded = !expanded },
                    enabled = availableRemotes.isNotEmpty(),
                ) {
                    Icon(Icons.Outlined.ArrowDropDown, contentDescription = "Mostrar remotos")
                }
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.fillMaxWidth(0.92f),
        ) {
            availableRemotes.forEach { remote ->
                DropdownMenuItem(
                    text = { Text(remote) },
                    onClick = {
                        onRemoteSelected(remote)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun SafArchiveDialog(
    preview: SafScanPreview,
    availableRemotes: List<String>,
    onConfirm: (String, String, ConflictPolicy, Boolean, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var remoteName by remember(availableRemotes) { mutableStateOf(availableRemotes.firstOrNull().orEmpty()) }
    var subPath by remember { mutableStateOf(preview.displayName) }
    var conflictPolicy by remember { mutableStateOf(ConflictPolicy.SKIP) }
    var deleteAfterVerify by remember { mutableStateOf(false) } // Seguro por defecto: conservar original
    var verifyHash by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Archivar '${preview.displayName}'") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                    KiwaKeyValueRow("Archivos encontrados", "${preview.entries.size}", monoValue = true)
                    Spacer(modifier = Modifier.height(4.dp))
                    KiwaKeyValueRow("Tamaño total", FormatUtils.formatBytes(preview.totalBytes), monoValue = true)
                    Spacer(modifier = Modifier.height(4.dp))
                    KiwaKeyValueRow("Con soporte borrado SAF", "${preview.deletableCount}/${preview.entries.size}", monoValue = true)
                }

                RemoteDropdownField(
                    label = "Remoto destino",
                    selectedRemote = remoteName,
                    availableRemotes = availableRemotes,
                    onRemoteSelected = { remoteName = it },
                )
                OutlinedTextField(
                    value = subPath,
                    onValueChange = { subPath = it },
                    label = { Text("Subcarpeta en la nube") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Política de conflictos", style = MaterialTheme.typography.labelLarge)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    ConflictPolicy.entries.forEach { pol ->
                        TextButton(onClick = { conflictPolicy = pol }) {
                            Text(if (conflictPolicy == pol) "[${pol.label.take(7)}]" else pol.label.take(7))
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Verificar hash/lectura remota", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(checked = verifyHash, onCheckedChange = { verifyHash = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Eliminar original tras verificar", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Si falla cualquier comprobación de tamaño, hash o inmutabilidad, el archivo local se conserva.",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    Switch(checked = deleteAfterVerify, onCheckedChange = { deleteAfterVerify = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(remoteName, subPath, conflictPolicy, deleteAfterVerify, verifyHash) },
                enabled = remoteName.isNotBlank() && preview.entries.isNotEmpty(),
            ) {
                Text("Añadir a cola segura")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )
}

@Composable
private fun SyncDialog(
    availableRemotes: List<String>,
    preview: SyncPreviewState?,
    onRunDryRun: (String, String, String, String) -> Unit,
    onConfirmSync: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var srcRemote by remember(availableRemotes) { mutableStateOf(availableRemotes.firstOrNull().orEmpty()) }
    var srcPath by remember { mutableStateOf("") }
    var dstRemote by remember(availableRemotes) { mutableStateOf(availableRemotes.getOrNull(1) ?: availableRemotes.firstOrNull().orEmpty()) }
    var dstPath by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sincronización unidireccional segura") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Siempre se ejecuta una vista previa (dry-run) y se aplica límite MaxDelete=50 antes de ejecutar cambios.",
                    style = MaterialTheme.typography.bodySmall,
                )
                RemoteDropdownField(
                    label = "Remoto origen",
                    selectedRemote = srcRemote,
                    availableRemotes = availableRemotes,
                    onRemoteSelected = { srcRemote = it },
                )
                OutlinedTextField(value = srcPath, onValueChange = { srcPath = it }, label = { Text("Ruta origen") }, singleLine = true)
                RemoteDropdownField(
                    label = "Remoto destino",
                    selectedRemote = dstRemote,
                    availableRemotes = availableRemotes,
                    onRemoteSelected = { dstRemote = it },
                )
                OutlinedTextField(value = dstPath, onValueChange = { dstPath = it }, label = { Text("Ruta destino") }, singleLine = true)
                preview?.let {
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        Text(it.dryRunOutput, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        },
        confirmButton = {
            if (preview != null && !preview.isRunning && !preview.dryRunOutput.startsWith("Error")) {
                TextButton(onClick = { onConfirmSync(preview.srcFs, preview.dstFs) }) {
                    Text("Ejecutar sync")
                }
            } else {
                TextButton(
                    onClick = { onRunDryRun(srcRemote, srcPath, dstRemote, dstPath) },
                    enabled = srcRemote.isNotBlank() && dstRemote.isNotBlank(),
                ) {
                    Text("Vista previa")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )
}
