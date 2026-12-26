package com.example.feature.transfers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.remote.RemotePathUtils
import com.example.core.transfer.ConflictPolicy
import com.example.core.ui.FormatUtils
import com.example.core.ui.components.KiwaKeyValueRow
import com.example.core.ui.components.KiwaRecessedWell
import com.example.core.ui.components.KiwaStatusBadge
import com.example.core.ui.components.KiwaTactileButton
import com.example.core.ui.components.StatusTone
import com.example.core.ui.theme.KiwaTheme
import com.example.engine.RemoteEntry
import com.example.feature.remotes.RemoteFolderPickerDialog

@Composable
internal fun RemoteDropdownField(
    label: String,
    selectedRemote: String,
    availableRemotes: List<String>,
    onRemoteSelected: (String) -> Unit,
    testTag: String? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = selectedRemote,
            onValueChange = {},
            readOnly = true,
            enabled = availableRemotes.isNotEmpty(),
            label = { Text(label) },
            placeholder = {
                Text(if (availableRemotes.isEmpty()) "No hay remotos configurados" else "Seleccionar nube")
            },
            trailingIcon = {
                IconButton(
                    onClick = { expanded = !expanded },
                    enabled = availableRemotes.isNotEmpty(),
                ) {
                    Icon(Icons.Outlined.ArrowDropDown, contentDescription = "Mostrar remotos")
                }
            },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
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
internal fun SafTransferDialog(
    preview: SafScanPreview,
    availableRemotes: List<String>,
    onListRemoteFolders: suspend (String, String) -> Result<List<RemoteEntry>>,
    onConfirm: (String, String, ConflictPolicy, Boolean, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = KiwaTheme.palette
    val isCopyOnly = preview.mode == TransferOperationMode.COPY_ONLY

    var remoteName by remember(availableRemotes) { mutableStateOf(availableRemotes.firstOrNull().orEmpty()) }
    var subPath by remember(preview.displayName) { mutableStateOf(preview.displayName) }
    var conflictPolicy by remember { mutableStateOf(ConflictPolicy.SKIP) }
    // Safe default: NEVER delete originals until user explicitly enables it in ARCHIVE_AND_FREE mode.
    var deleteAfterVerify by remember(isCopyOnly) { mutableStateOf(false) }
    var verifyHash by remember { mutableStateOf(true) }
    var showFolderPicker by remember { mutableStateOf(false) }
    var showDeleteConfirmation by remember { mutableStateOf(false) }

    val formattedDest = RemotePathUtils.formatRemoteDisplayPath(remoteName, subPath)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(
                    text = if (isCopyOnly) {
                        "Copiar '${preview.displayName}' a la nube"
                    } else {
                        "Archivar '${preview.displayName}'"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    color = p.textPrimary,
                )
                Text(
                    text = if (isCopyOnly) {
                        "Copia segura: no se eliminará ningún archivo del teléfono."
                    } else {
                        "Verificación obligatoria antes de cualquier borrado opcional."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isCopyOnly) p.statusSuccess else p.statusWarning,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                    KiwaKeyValueRow("Archivos encontrados", "${preview.entries.size}", monoValue = true)
                    Spacer(modifier = Modifier.height(4.dp))
                    KiwaKeyValueRow("Tamaño total", FormatUtils.formatBytes(preview.totalBytes), monoValue = true)
                    if (!isCopyOnly) {
                        Spacer(modifier = Modifier.height(4.dp))
                        KiwaKeyValueRow("Con soporte borrado SAF", "${preview.deletableCount}/${preview.entries.size}", monoValue = true)
                    }
                }

                RemoteDropdownField(
                    label = "Nube de destino",
                    selectedRemote = remoteName,
                    availableRemotes = availableRemotes,
                    onRemoteSelected = {
                        if (it != remoteName) {
                            remoteName = it
                        }
                    },
                    testTag = "saf_dialog_remote_field",
                )

                KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                    Text("Carpeta de destino", style = MaterialTheme.typography.labelSmall, color = p.textSecondary)
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = formattedDest,
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        color = p.accentAqua,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("saf_dialog_dest_display"),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    KiwaTactileButton(
                        label = "Explorar carpetas del remoto",
                        icon = Icons.Outlined.FolderOpen,
                        onClick = { showFolderPicker = true },
                        enabled = remoteName.isNotBlank(),
                        primary = false,
                        testTag = "saf_dialog_browse_button",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                OutlinedTextField(
                    value = subPath,
                    onValueChange = { subPath = it },
                    label = { Text("Subcarpeta dentro del remoto (opcional)") },
                    supportingText = { Text("Vacío = raíz lógica del remoto.") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Text("Política de conflictos", style = MaterialTheme.typography.labelLarge, color = p.textPrimary)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    ConflictPolicy.entries.forEach { pol ->
                        TextButton(onClick = { conflictPolicy = pol }) {
                            Text(
                                text = if (conflictPolicy == pol) "[${pol.label.take(7)}]" else pol.label.take(7),
                                color = if (conflictPolicy == pol) p.primary else p.textSecondary,
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Verificar integridad remota (tamaño/hash o lectura)",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = verifyHash, onCheckedChange = { verifyHash = it })
                }

                if (!isCopyOnly) {
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Eliminar original tras verificar",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (deleteAfterVerify) p.statusDanger else p.textPrimary,
                                )
                                Text(
                                    text = "Desactivado por defecto. Si falla la subida, verificación, permiso SAF o cambia el archivo local, se conserva.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = p.textSecondary,
                                )
                            }
                            Switch(
                                checked = deleteAfterVerify,
                                onCheckedChange = { deleteAfterVerify = it },
                                modifier = Modifier.testTag("archive_delete_toggle"),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (!isCopyOnly && deleteAfterVerify) {
                        showDeleteConfirmation = true
                    } else {
                        onConfirm(remoteName, subPath, conflictPolicy, false, verifyHash)
                    }
                },
                enabled = remoteName.isNotBlank() && preview.entries.isNotEmpty(),
                modifier = Modifier.testTag("saf_dialog_confirm_button"),
            ) {
                Text(
                    text = when {
                        isCopyOnly -> "Copiar a la nube"
                        deleteAfterVerify -> "Revisar y archivar"
                        else -> "Archivar (conservar origen)"
                    },
                    color = if (!isCopyOnly && deleteAfterVerify) p.statusDanger else p.primary,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )

    if (showFolderPicker) {
        RemoteFolderPickerDialog(
            title = "Elegir carpeta de destino",
            availableRemotes = availableRemotes,
            initialRemote = remoteName,
            initialPath = subPath,
            onListEntries = onListRemoteFolders,
            onConfirmSelection = { chosenRemote, chosenPath ->
                remoteName = chosenRemote
                subPath = chosenPath
                showFolderPicker = false
            },
            onDismiss = { showFolderPicker = false },
        )
    }

    if (showDeleteConfirmation) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirmation = false },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = p.statusDanger)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Confirmar eliminación tras verificar")
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Has activado «Eliminar original tras verificar». KiwaSync eliminará del teléfono solo los archivos cuya copia en $formattedDest haya sido verificada correctamente.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        KiwaKeyValueRow("Carpeta local", preview.displayName)
                        Spacer(modifier = Modifier.height(4.dp))
                        KiwaKeyValueRow("Archivos elegibles", "${preview.deletableCount} de ${preview.entries.size}", monoValue = true)
                        Spacer(modifier = Modifier.height(4.dp))
                        KiwaKeyValueRow("Tamaño total analizado", FormatUtils.formatBytes(preview.totalBytes), monoValue = true)
                    }
                    Text(
                        text = "Si ocurre cualquier error de red, verificación, permiso SAF o modificación local, el original se conservará.",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.textSecondary,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirmation = false
                        onConfirm(remoteName, subPath, conflictPolicy, true, verifyHash)
                    },
                    modifier = Modifier.testTag("archive_confirm_delete_button"),
                ) {
                    Text("Confirmar y encolar", color = p.statusDanger)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirmation = false }) { Text("Volver") }
            },
        )
    }
}

private enum class SyncPickerTarget { SOURCE, DESTINATION }

@Composable
internal fun SyncRemotesDialog(
    availableRemotes: List<String>,
    preview: SyncPreviewState?,
    onListRemoteFolders: suspend (String, String) -> Result<List<RemoteEntry>>,
    onRunDryRun: (String, String, String, String) -> Unit,
    onInvalidatePreview: () -> Unit,
    onConfirmSync: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = KiwaTheme.palette
    var srcRemote by remember(availableRemotes) { mutableStateOf(availableRemotes.firstOrNull().orEmpty()) }
    var srcPath by remember { mutableStateOf("") }
    var dstRemote by remember(availableRemotes) {
        mutableStateOf(availableRemotes.getOrNull(1) ?: availableRemotes.firstOrNull().orEmpty())
    }
    var dstPath by remember { mutableStateOf("") }
    var pickerTarget by remember { mutableStateOf<SyncPickerTarget?>(null) }
    var showDestructiveConfirm by remember { mutableStateOf(false) }

    val srcDisplay = RemotePathUtils.formatRemoteDisplayPath(srcRemote, srcPath)
    val dstDisplay = RemotePathUtils.formatRemoteDisplayPath(dstRemote, dstPath)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text("Sincronizar entre remotos", style = MaterialTheme.typography.titleLarge, color = p.textPrimary)
                Spacer(modifier = Modifier.height(4.dp))
                KiwaStatusBadge(label = "Avanzada · Unidireccional · Puede eliminar", tone = StatusTone.DANGER)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "rclone sync/sync hace que la «Nube de destino» quede idéntica a la «Nube de origen». Los archivos que existan en el destino pero no en el origen pueden eliminarse. Nunca se convierte en sincronización bidireccional ni en copia silenciosa.",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.textSecondary,
                )

                // Source section
                KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                    Text("Origen (solo lectura)", style = MaterialTheme.typography.labelLarge, color = p.primary)
                    Spacer(modifier = Modifier.height(6.dp))
                    RemoteDropdownField(
                        label = "Nube de origen",
                        selectedRemote = srcRemote,
                        availableRemotes = availableRemotes,
                        onRemoteSelected = {
                            if (it != srcRemote) {
                                srcRemote = it
                                srcPath = ""
                                onInvalidatePreview()
                            }
                        },
                        testTag = "sync_src_remote_field",
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Carpeta de origen: $srcDisplay",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        color = p.accentAqua,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("sync_src_folder_display"),
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    KiwaTactileButton(
                        label = "Elegir carpeta de origen",
                        icon = Icons.Outlined.FolderOpen,
                        onClick = { pickerTarget = SyncPickerTarget.SOURCE },
                        enabled = srcRemote.isNotBlank(),
                        primary = false,
                        testTag = "sync_pick_src_folder_button",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                // Destination section
                KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                    Text("Destino (puede perder archivos)", style = MaterialTheme.typography.labelLarge, color = p.statusDanger)
                    Spacer(modifier = Modifier.height(6.dp))
                    RemoteDropdownField(
                        label = "Nube de destino",
                        selectedRemote = dstRemote,
                        availableRemotes = availableRemotes,
                        onRemoteSelected = {
                            if (it != dstRemote) {
                                dstRemote = it
                                dstPath = ""
                                onInvalidatePreview()
                            }
                        },
                        testTag = "sync_dst_remote_field",
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Carpeta de destino: $dstDisplay",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        color = p.accentAqua,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("sync_dst_folder_display"),
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    KiwaTactileButton(
                        label = "Elegir carpeta de destino",
                        icon = Icons.Outlined.FolderOpen,
                        onClick = { pickerTarget = SyncPickerTarget.DESTINATION },
                        enabled = dstRemote.isNotBlank(),
                        primary = false,
                        testTag = "sync_pick_dst_folder_button",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                preview?.let { pv ->
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        if (pv.isRunning) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = p.primary)
                                Text(pv.dryRunOutput, style = MaterialTheme.typography.bodySmall, color = p.textPrimary)
                            }
                        } else {
                            KiwaStatusBadge(
                                label = if (pv.isReliable) "Vista previa completada" else "Previsualización no fiable",
                                tone = if (pv.isReliable) StatusTone.WARNING else StatusTone.DANGER,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = pv.dryRunOutput,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (pv.isReliable) p.textPrimary else p.statusDanger,
                                modifier = Modifier.testTag("sync_preview_summary"),
                            )
                            pv.diffPreview?.let { diff ->
                                if (diff.toDelete.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = "Archivos en destino que podrían eliminarse (${diff.toDelete.size} · ${FormatUtils.formatBytes(diff.deletedTotalBytes)}):",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = p.statusDanger,
                                    )
                                    diff.toDelete.take(6).forEach { entry ->
                                        Text(
                                            text = "• ${entry.path}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = p.textSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (diff.toDelete.size > 6) {
                                        Text(
                                            text = "… y ${diff.toDelete.size - 6} archivos más.",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = p.textMuted,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            val canExecute = preview != null && !preview.isRunning && preview.isReliable && preview.srcFs.isNotBlank() && preview.dstFs.isNotBlank()
            if (canExecute) {
                TextButton(
                    onClick = { showDestructiveConfirm = true },
                    modifier = Modifier.testTag("sync_review_execute_button"),
                ) {
                    Text("Ejecutar sync/sync", color = p.statusDanger)
                }
            } else {
                TextButton(
                    onClick = { onRunDryRun(srcRemote, srcPath, dstRemote, dstPath) },
                    enabled = srcRemote.isNotBlank() && dstRemote.isNotBlank() && preview?.isRunning != true,
                    modifier = Modifier.testTag("sync_preview_button"),
                ) {
                    Text("Previsualizar cambios")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )

    pickerTarget?.let { target ->
        RemoteFolderPickerDialog(
            title = if (target == SyncPickerTarget.SOURCE) "Carpeta de origen" else "Carpeta de destino",
            availableRemotes = availableRemotes,
            initialRemote = if (target == SyncPickerTarget.SOURCE) srcRemote else dstRemote,
            initialPath = if (target == SyncPickerTarget.SOURCE) srcPath else dstPath,
            onListEntries = onListRemoteFolders,
            onConfirmSelection = { chosenRemote, chosenPath ->
                if (target == SyncPickerTarget.SOURCE) {
                    srcRemote = chosenRemote
                    srcPath = chosenPath
                } else {
                    dstRemote = chosenRemote
                    dstPath = chosenPath
                }
                onInvalidatePreview()
                pickerTarget = null
            },
            onDismiss = { pickerTarget = null },
        )
    }

    if (showDestructiveConfirm && preview != null) {
        val deleteCount = preview.diffPreview?.toDelete?.size ?: preview.dryRunDeletes ?: 0
        AlertDialog(
            onDismissRequest = { showDestructiveConfirm = false },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = p.statusDanger)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Confirmar sincronización destructiva")
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Esta operación ejecutará rclone sync/sync unidireccional desde:",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        KiwaKeyValueRow("Nube/carpeta origen", RemotePathUtils.formatRemoteDisplayPath(preview.srcRemote, preview.srcPath))
                        Spacer(modifier = Modifier.height(4.dp))
                        KiwaKeyValueRow("Nube/carpeta destino", RemotePathUtils.formatRemoteDisplayPath(preview.dstRemote, preview.dstPath))
                        Spacer(modifier = Modifier.height(4.dp))
                        KiwaKeyValueRow("Eliminaciones previstas", "$deleteCount archivos", monoValue = true)
                    }
                    Text(
                        text = "Los archivos del destino que no existan en el origen podrían desaparecer permanentemente. MaxDelete=${TransfersViewModel.DEFAULT_SYNC_MAX_DELETE} es solo un tope parcial y NO protege contra la pérdida de hasta ${TransfersViewModel.DEFAULT_SYNC_MAX_DELETE} archivos.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.statusDanger,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDestructiveConfirm = false
                        onConfirmSync(preview.srcFs, preview.dstFs)
                    },
                    modifier = Modifier.testTag("sync_final_confirm_button"),
                ) {
                    Text("Sí, sincronizar", color = p.statusDanger)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDestructiveConfirm = false }) { Text("Cancelar") }
            },
        )
    }
}
