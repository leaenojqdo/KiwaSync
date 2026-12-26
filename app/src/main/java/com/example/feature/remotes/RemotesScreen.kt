package com.example.feature.remotes

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.remote.RemotePathUtils
import com.example.core.ui.FormatUtils
import com.example.core.ui.components.KiwaKeyValueRow
import com.example.core.ui.components.KiwaPanel
import com.example.core.ui.components.KiwaRecessedWell
import com.example.core.ui.components.KiwaStatusBadge
import com.example.core.ui.components.KiwaTactileButton
import com.example.core.ui.components.StatusTone
import com.example.core.ui.theme.KiwaTheme
import com.example.engine.EngineStatus
import com.example.engine.RcloneProvider
import com.example.engine.RemoteEntry

@Composable
fun RemotesScreen(
    state: RemotesUiState,
    viewModel: RemotesViewModel,
    modifier: Modifier = Modifier,
) {
    val p = KiwaTheme.palette
    val context = LocalContext.current
    var remoteToDelete by remember { mutableStateOf<String?>(null) }
    var entryToDelete by remember { mutableStateOf<RemoteEntry?>(null) }
    var entryToMove by remember { mutableStateOf<RemoteEntry?>(null) }
    var moveTargetPath by remember { mutableStateOf("") }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var pendingDownloadEntry by remember { mutableStateOf<RemoteEntry?>(null) }

    val downloadTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        val entry = pendingDownloadEntry
        pendingDownloadEntry = null
        if (uri != null && entry != null) {
            viewModel.queueDownloadToSafTree(context, entry, uri)
        }
    }

    val activeBrowser = state.browser
    if (activeBrowser != null) {
        val navigateUpOrClose: () -> Unit = {
            if (activeBrowser.currentPath.isEmpty()) {
                viewModel.closeBrowser()
            } else {
                val parent = RemotePathUtils.parentPath(activeBrowser.currentPath)
                viewModel.openBrowser(activeBrowser.remoteName, parent)
            }
        }
        BackHandler(onBack = navigateUpOrClose)
        RemoteBrowserView(
            browser = activeBrowser,
            onBack = navigateUpOrClose,
            onRefresh = { viewModel.openBrowser(activeBrowser.remoteName, activeBrowser.currentPath) },
            onOpenDir = { viewModel.openBrowser(activeBrowser.remoteName, it.path) },
            onOpenFile = { viewModel.openRemoteFile(context, it) },
            onCreateFolder = {
                newFolderName = ""
                showNewFolderDialog = true
            },
            onMove = {
                entryToMove = it
                moveTargetPath = it.path
            },
            onDelete = { entryToDelete = it },
            onDownload = {
                pendingDownloadEntry = it
                downloadTreeLauncher.launch(null)
            },
            modifier = modifier,
        )
    } else {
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
                item(key = "header") {
                    KiwaPanel {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Remotos en la nube",
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = p.textPrimary,
                                )
                                Text(
                                    text = if (state.providers.isNotEmpty()) {
                                        "${state.providers.size} proveedores oficiales disponibles vía rclone"
                                    } else {
                                        "Descubrimiento dinámico desde config/providers"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = p.textSecondary,
                                )
                            }
                            IconButton(
                                onClick = viewModel::refreshRemotesAndProviders,
                                modifier = Modifier.testTag("refresh_remotes_button"),
                            ) {
                                Icon(Icons.Outlined.Refresh, contentDescription = "Actualizar remotos", tint = p.primary)
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        when (state.engineStatus) {
                            is EngineStatus.NotBundled -> {
                                KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                                    KiwaStatusBadge(label = "Motor librclone.aar ausente", tone = StatusTone.WARNING)
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = "No se muestran proveedores ficticios. En cuanto el workflow de GitHub Actions genere e incluya app/libs/librclone.aar, esta pantalla cargará dinámicamente todos los backends de rclone, creará/editará remotos reales y gestionará OAuth y exploración.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = p.textSecondary,
                                    )
                                }
                            }
                            is EngineStatus.Error -> {
                                KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                                    Text(
                                        text = state.engineStatus.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = p.statusDanger,
                                    )
                                }
                            }
                            else -> {
                                KiwaTactileButton(
                                    label = "Nuevo remoto (cualquier backend)",
                                    icon = Icons.Outlined.Add,
                                    onClick = viewModel::openCreateWizard,
                                    enabled = state.engineStatus is EngineStatus.Ready,
                                    testTag = "create_remote_button",
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        state.message?.let { msg ->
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

                if (state.isLoading) {
                    item(key = "loading") {
                        Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = p.primary)
                        }
                    }
                } else if (state.remotes.isEmpty() && state.engineStatus is EngineStatus.Ready) {
                    item(key = "empty") {
                        KiwaPanel {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Outlined.CloudQueue, contentDescription = null, tint = p.textMuted, modifier = Modifier.size(28.dp))
                                Spacer(modifier = Modifier.width(12.dp))
                                Column {
                                    Text("Aún no hay remotos configurados", style = MaterialTheme.typography.titleMedium, color = p.textPrimary)
                                    Text(
                                        "Pulsa 'Nuevo remoto' para configurar Google Drive, S3, SFTP, WebDAV, crypt o cualquier backend soportado por rclone.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = p.textSecondary,
                                    )
                                }
                            }
                        }
                    }
                }

                items(state.remotes, key = { it.name }) { remote ->
                    KiwaPanel {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(remote.name, style = MaterialTheme.typography.titleLarge, color = p.textPrimary)
                                Text("Backend: ${remote.type}", style = MaterialTheme.typography.bodySmall, color = p.textSecondary)
                            }
                            KiwaStatusBadge(label = remote.type.uppercase(), tone = StatusTone.INFO)
                        }

                        if (remote.healthStatus != RemoteHealthStatus.UNKNOWN || remote.testStatus != null || remote.quota != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                                if (remote.healthStatus != RemoteHealthStatus.UNKNOWN) {
                                    val tone = when (remote.healthStatus) {
                                        RemoteHealthStatus.CONNECTED -> StatusTone.SUCCESS
                                        RemoteHealthStatus.AUTH_EXPIRED,
                                        RemoteHealthStatus.PERMISSION_DENIED,
                                        RemoteHealthStatus.CONFIG_ERROR,
                                        -> StatusTone.DANGER
                                        RemoteHealthStatus.NETWORK_ERROR,
                                        RemoteHealthStatus.UNAVAILABLE,
                                        -> StatusTone.WARNING
                                        RemoteHealthStatus.UNKNOWN -> StatusTone.NEUTRAL
                                    }
                                    KiwaStatusBadge(label = remote.healthStatus.label, tone = tone)
                                    Spacer(modifier = Modifier.height(6.dp))
                                }
                                remote.testStatus?.let { statusText ->
                                    Text(
                                        text = statusText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = when (remote.healthStatus) {
                                            RemoteHealthStatus.CONNECTED -> p.statusSuccess
                                            RemoteHealthStatus.NETWORK_ERROR,
                                            RemoteHealthStatus.UNAVAILABLE,
                                            -> p.statusWarning
                                            RemoteHealthStatus.UNKNOWN -> if (statusText.startsWith("Error")) p.statusDanger else p.textSecondary
                                            else -> p.statusDanger
                                        },
                                    )
                                }
                                remote.quota?.let { q ->
                                    Spacer(modifier = Modifier.height(4.dp))
                                    val used = q.usedBytes?.let(FormatUtils::formatBytes) ?: "—"
                                    val free = q.freeBytes?.let(FormatUtils::formatBytes) ?: "—"
                                    KiwaKeyValueRow("Usado / Libre", "$used / $free", monoValue = true)
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            KiwaTactileButton(
                                label = "Explorar",
                                icon = Icons.Outlined.FolderOpen,
                                onClick = { viewModel.openBrowser(remote.name) },
                                primary = true,
                                modifier = Modifier.weight(0.95f),
                            )
                            val isTesting = state.testingRemote == remote.name
                            KiwaTactileButton(
                                label = if (isTesting) "Probando…" else "Probar conexión",
                                icon = Icons.Outlined.Speed,
                                onClick = { viewModel.testRemoteConnection(remote.name) },
                                enabled = !isTesting,
                                primary = false,
                                testTag = "test_remote_button_${remote.name}",
                                modifier = Modifier.weight(1.15f),
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            var menuExpanded by remember(remote.name) { mutableStateOf(false) }
                            Box {
                                IconButton(
                                    onClick = { menuExpanded = true },
                                    modifier = Modifier.testTag("remote_actions_menu_${remote.name}"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.MoreVert,
                                        contentDescription = "Más acciones para ${remote.name}",
                                        tint = p.textSecondary,
                                    )
                                }
                                DropdownMenu(
                                    expanded = menuExpanded,
                                    onDismissRequest = { menuExpanded = false },
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Reconectar") },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Outlined.VpnKey,
                                                contentDescription = null,
                                                tint = p.primary,
                                            )
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            viewModel.startReconnect(remote)
                                        },
                                        modifier = Modifier.testTag("reconnect_remote_action_${remote.name}"),
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Editar") },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Outlined.Edit,
                                                contentDescription = null,
                                                tint = p.textSecondary,
                                            )
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            viewModel.openEditWizard(remote)
                                        },
                                        modifier = Modifier.testTag("edit_remote_action_${remote.name}"),
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Eliminar", color = p.statusDanger) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Outlined.Delete,
                                                contentDescription = null,
                                                tint = p.statusDanger,
                                            )
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            remoteToDelete = remote.name
                                        },
                                        modifier = Modifier.testTag("delete_remote_action_${remote.name}"),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (state.showWizard) {
        RemoteWizardDialog(
            wizard = state.wizard,
            providers = state.providers,
            providerFilter = state.providerFilter,
            onFilterChange = viewModel::setProviderFilter,
            onNameChange = viewModel::updateWizardName,
            onSelectProvider = viewModel::selectWizardProvider,
            onFieldChange = viewModel::updateWizardField,
            onToggleAdvanced = viewModel::toggleWizardAdvanced,
            onAnswerChange = viewModel::updateWizardAnswer,
            onOpenOAuth = { url -> viewModel.openOAuthUrlInCustomTab(context, url) },
            onSubmit = viewModel::submitWizardStep,
            onDismiss = viewModel::closeWizard,
        )
    }

    if (state.showReconnectDialog) {
        ReconnectRemoteDialog(
            state = state.reconnect,
            onAnswerChange = viewModel::updateReconnectAnswer,
            onSubmitAnswer = viewModel::submitReconnectAnswer,
            onOpenOAuth = { url -> viewModel.openOAuthUrlInCustomTab(context, url) },
            onAutoOAuthOpened = viewModel::markReconnectOAuthOpened,
            onEditCredentials = viewModel::openEditFromReconnect,
            onCancel = viewModel::cancelReconnect,
            onDismiss = viewModel::dismissReconnectDialog,
        )
    }

    state.openFile?.let { openState ->
        OpenRemoteFileDialog(
            state = openState,
            onCancel = viewModel::cancelOpenRemoteFile,
            onDismiss = viewModel::dismissOpenFileDialog,
        )
    }

    remoteToDelete?.let { name ->
        AlertDialog(
            onDismissRequest = { remoteToDelete = null },
            title = { Text("Eliminar remoto '$name'") },
            text = { Text("Se eliminará la configuración del remoto en KiwaSync. Los archivos en la nube no se borrarán.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteRemote(name)
                    remoteToDelete = null
                }) { Text("Eliminar", color = p.statusDanger) }
            },
            dismissButton = {
                TextButton(onClick = { remoteToDelete = null }) { Text("Cancelar") }
            },
        )
    }

    if (showNewFolderDialog) {
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false },
            title = { Text("Nueva carpeta remota") },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    label = { Text("Nombre de la carpeta") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.createRemoteFolder(newFolderName)
                    showNewFolderDialog = false
                }) { Text("Crear") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolderDialog = false }) { Text("Cancelar") }
            },
        )
    }

    entryToMove?.let { entry ->
        AlertDialog(
            onDismissRequest = { entryToMove = null },
            title = { Text("Mover o renombrar") },
            text = {
                OutlinedTextField(
                    value = moveTargetPath,
                    onValueChange = { moveTargetPath = it },
                    label = { Text("Nueva ruta relativa") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.moveOrRenameEntry(entry, moveTargetPath)
                    entryToMove = null
                }) { Text("Aplicar") }
            },
            dismissButton = {
                TextButton(onClick = { entryToMove = null }) { Text("Cancelar") }
            },
        )
    }

    entryToDelete?.let { entry ->
        AlertDialog(
            onDismissRequest = { entryToDelete = null },
            title = { Text(if (entry.isDir) "Eliminar carpeta completa" else "Eliminar archivo remoto") },
            text = {
                Text("¿Seguro que deseas eliminar '${entry.path}' de la nube? Esta acción no se puede deshacer.")
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteRemoteEntry(entry)
                    entryToDelete = null
                }) { Text("Eliminar", color = p.statusDanger) }
            },
            dismissButton = {
                TextButton(onClick = { entryToDelete = null }) { Text("Cancelar") }
            },
        )
    }
}

@Composable
private fun RemoteBrowserView(
    browser: BrowserUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenDir: (RemoteEntry) -> Unit,
    onOpenFile: (RemoteEntry) -> Unit,
    onCreateFolder: () -> Unit,
    onMove: (RemoteEntry) -> Unit,
    onDelete: (RemoteEntry) -> Unit,
    onDownload: (RemoteEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = KiwaTheme.palette
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        KiwaPanel(contentPadding = PaddingValues(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Atrás", tint = p.textPrimary)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(browser.remoteName, style = MaterialTheme.typography.titleMedium, color = p.textPrimary)
                    Text(
                        text = RemotePathUtils.formatRemoteDisplayPath(browser.remoteName, browser.currentPath),
                        style = MaterialTheme.typography.labelSmall,
                        color = p.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onCreateFolder) {
                    Icon(Icons.Outlined.CreateNewFolder, contentDescription = "Nueva carpeta", tint = p.primary)
                }
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Refrescar", tint = p.textSecondary)
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (browser.isLoading) {
            Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = p.primary)
            }
        } else if (browser.error != null) {
            KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                Text(browser.error, style = MaterialTheme.typography.bodySmall, color = p.statusDanger)
            }
        } else if (browser.entries.isEmpty()) {
            KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                Text("Directorio vacío.", style = MaterialTheme.typography.bodyMedium, color = p.textSecondary)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(browser.entries, key = { it.path }) { entry ->
                    KiwaPanel(contentPadding = PaddingValues(12.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { if (entry.isDir) onOpenDir(entry) else onOpenFile(entry) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = if (entry.isDir) Icons.Outlined.Folder else Icons.Outlined.InsertDriveFile,
                                contentDescription = null,
                                tint = if (entry.isDir) p.primary else p.accentAqua,
                                modifier = Modifier.size(22.dp),
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = p.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (entry.isDir) "Carpeta" else FormatUtils.formatBytes(entry.size),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = p.textMuted,
                                )
                            }
                            if (!entry.isDir) {
                                IconButton(
                                    onClick = { onOpenFile(entry) },
                                    modifier = Modifier.testTag("open_remote_file_${entry.name}"),
                                ) {
                                    Icon(Icons.Outlined.OpenInNew, contentDescription = "Abrir", tint = p.accentAqua)
                                }
                                IconButton(onClick = { onDownload(entry) }) {
                                    Icon(Icons.Outlined.Download, contentDescription = "Descargar", tint = p.primary)
                                }
                            }
                            IconButton(onClick = { onMove(entry) }) {
                                Icon(Icons.Outlined.DriveFileMove, contentDescription = "Mover o renombrar", tint = p.textSecondary)
                            }
                            IconButton(onClick = { onDelete(entry) }) {
                                Icon(Icons.Outlined.Delete, contentDescription = "Eliminar", tint = p.statusDanger)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OpenRemoteFileDialog(
    state: RemoteFileOpenState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = KiwaTheme.palette
    val isInProgress = state.phase == OpenFilePhase.PREPARING ||
        state.phase == OpenFilePhase.DOWNLOADING ||
        state.phase == OpenFilePhase.OPENING
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (state.phase == OpenFilePhase.ERROR) "No se pudo abrir" else "Abrir archivo",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = state.fileName,
                    style = MaterialTheme.typography.titleMedium,
                    color = p.textPrimary,
                )
                Text(
                    text = RemotePathUtils.formatRemoteDisplayPath(state.remoteName, state.remotePath),
                    style = MaterialTheme.typography.labelSmall,
                    color = p.textSecondary,
                )
                if (state.isCryptRemote) {
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "Remoto cifrado (crypt): el archivo se descargará temporalmente descifrado en la caché privada de KiwaSync (.nomedia) para poder abrirlo.",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.statusWarning,
                        )
                    }
                }
                when (state.phase) {
                    OpenFilePhase.PREPARING -> {
                        Text(
                            "Preparando descarga temporal en caché privada (no es streaming directo)…",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.textSecondary,
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = p.primary)
                    }
                    OpenFilePhase.DOWNLOADING -> {
                        Text(
                            "Descargando temporalmente para abrir con otra app…",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.textSecondary,
                        )
                        val pct = state.progressPercent
                        if (pct != null) {
                            LinearProgressIndicator(
                                progress = { pct / 100f },
                                modifier = Modifier.fillMaxWidth(),
                                color = p.primary,
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = p.primary)
                        }
                        val totalText = if (state.totalBytes > 0L) FormatUtils.formatBytes(state.totalBytes) else "—"
                        Text(
                            text = "${FormatUtils.formatBytes(state.bytesTransferred)} / $totalText · ${FormatUtils.formatSpeed(state.speedBytesPerSec)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = p.textMuted,
                        )
                    }
                    OpenFilePhase.OPENING -> {
                        Text(
                            "Abriendo con aplicación compatible (URI segura content://)…",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.accentAqua,
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = p.accentAqua)
                    }
                    OpenFilePhase.ERROR -> {
                        Text(
                            text = state.error ?: "Error desconocido al abrir el archivo.",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.statusDanger,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (isInProgress) {
                TextButton(onClick = onCancel) { Text("Cancelar") }
            } else {
                TextButton(onClick = onDismiss) { Text("Cerrar") }
            }
        },
    )
}

@Composable
private fun RemoteWizardDialog(
    wizard: WizardUiState,
    providers: List<RcloneProvider>,
    providerFilter: String,
    onFilterChange: (String) -> Unit,
    onNameChange: (String) -> Unit,
    onSelectProvider: (com.example.engine.RcloneProvider) -> Unit,
    onFieldChange: (String, String) -> Unit,
    onToggleAdvanced: () -> Unit,
    onAnswerChange: (String) -> Unit,
    onOpenOAuth: (String) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = KiwaTheme.palette
    val filteredProviders = remember(providers, providerFilter) {
        if (providerFilter.isBlank()) {
            providers
        } else {
            val q = providerFilter.lowercase()
            providers.filter { it.name.lowercase().contains(q) || it.description.lowercase().contains(q) }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (wizard.isEditing) "Editar remoto '${wizard.remoteName}'" else "Configurar remoto rclone")
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (wizard.pendingStateToken.isNotEmpty() && wizard.pendingOption != null) {
                    Text(
                        text = "Paso interactivo de rclone (${wizard.pendingOption.name})",
                        style = MaterialTheme.typography.titleMedium,
                        color = p.primary,
                    )
                    Text(wizard.pendingOption.help, style = MaterialTheme.typography.bodySmall, color = p.textSecondary)
                    wizard.oauthUrlDetected?.let { url ->
                        KiwaTactileButton(
                            label = "Abrir autorización OAuth",
                            icon = Icons.Outlined.OpenInBrowser,
                            onClick = { onOpenOAuth(url) },
                            primary = false,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    RcloneDynamicOptionField(
                        option = wizard.pendingOption,
                        value = wizard.pendingAnswer,
                        onValueChange = onAnswerChange,
                    )
                } else {
                    if (!wizard.isEditing) {
                        OutlinedTextField(
                            value = wizard.remoteName,
                            onValueChange = onNameChange,
                            label = { Text("Nombre del remoto (sin espacios)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = providerFilter,
                            onValueChange = onFilterChange,
                            label = { Text("Filtrar proveedor (${providers.size})") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (wizard.selectedProvider == null) {
                            filteredProviders.forEach { prov ->
                                KiwaRecessedWell(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onSelectProvider(prov) },
                                ) {
                                    Text(prov.name, style = MaterialTheme.typography.titleMedium, color = p.primary)
                                    Text(prov.description, style = MaterialTheme.typography.bodySmall, color = p.textSecondary, maxLines = 2)
                                    if (prov.aliases.isNotEmpty()) {
                                        Text("Alias: ${prov.aliases.joinToString(", ")}", style = MaterialTheme.typography.labelSmall, color = p.textMuted)
                                    }
                                }
                            }
                        }
                    }

                    wizard.selectedProvider?.let { prov ->
                        Text("Proveedor: ${prov.name}", style = MaterialTheme.typography.titleMedium, color = p.primary)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Mostrar opciones avanzadas", style = MaterialTheme.typography.bodySmall)
                            Switch(checked = wizard.showAdvanced, onCheckedChange = { onToggleAdvanced() })
                        }
                        val opts = prov.options.filter { !it.advanced || wizard.showAdvanced }
                        opts.forEach { opt ->
                            RcloneDynamicOptionField(
                                option = opt,
                                value = wizard.fieldValues[opt.name].orEmpty(),
                                onValueChange = { onFieldChange(opt.name, it) },
                                providerName = prov.name,
                            )
                        }
                    }
                }

                wizard.error?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodySmall, color = p.statusDanger)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onSubmit, enabled = !wizard.isSubmitting) {
                Text(if (wizard.pendingStateToken.isNotEmpty()) "Continuar" else "Guardar")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )
}


@Composable
internal fun RcloneDynamicOptionField(
    option: com.example.engine.RcloneProviderOption,
    value: String,
    onValueChange: (String) -> Unit,
    providerName: String = "",
) {
    val p = KiwaTheme.palette
    val choices = if (option.detailedExamples.isEmpty()) {
        option.examples
    } else {
        option.detailedExamples.filter { example ->
            val filter = example.provider.trim()
            when {
                filter.isBlank() || providerName.isBlank() -> true
                filter.startsWith("!") -> filter.drop(1).split(',').none {
                    it.trim().equals(providerName, ignoreCase = true)
                }
                else -> filter.split(',').any {
                    it.trim().equals(providerName, ignoreCase = true)
                }
            }
        }.map { it.value to it.help }
    }
    val label = buildString {
        append(option.name)
        if (option.required) append(" *")
    }
    val metadata = buildList {
        add("Tipo: ${option.type}")
        if (option.groups.isNotBlank()) add("Grupo: ${option.groups}")
        if (option.fieldName.isNotBlank() && option.fieldName != option.name) add("Campo RC: ${option.fieldName}")
        if (option.shortOpt.isNotBlank()) add("Atajo: ${option.shortOpt}")
        if (option.isPath) add("Es una ruta del sistema")
        if (option.executable) add("rclone puede ejecutar el valor como programa")
        if (option.global) add("Opción global")
        if (option.written) add("rclone puede actualizar este valor")
    }.joinToString(" · ")

    if (option.exclusive) {
        var expanded by remember(option.name, providerName) { mutableStateOf(false) }
        Box(modifier = Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value = choices.firstOrNull { it.first == value }?.let { choice ->
                    if (choice.second.isBlank()) choice.first else "${choice.first} — ${choice.second}"
                } ?: value,
                onValueChange = {},
                readOnly = true,
                label = { Text(label) },
                supportingText = {
                    Column {
                        if (option.help.isNotBlank()) Text(option.help)
                        if (metadata.isNotBlank()) Text(metadata, style = MaterialTheme.typography.labelSmall)
                        if (option.defaultStr.isNotBlank()) Text("Predeterminado: ${option.defaultStr}", style = MaterialTheme.typography.labelSmall)
                        if (choices.isEmpty()) Text("rclone no ha proporcionado valores seleccionables para esta opción.", style = MaterialTheme.typography.labelSmall, color = p.statusWarning)
                    }
                },
                trailingIcon = {
                    IconButton(onClick = { expanded = true }, enabled = choices.isNotEmpty()) {
                        Icon(Icons.Outlined.ArrowDropDown, contentDescription = "Mostrar opciones")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.fillMaxWidth(0.92f),
            ) {
                if (!option.required && option.defaultJson.isNullOrBlank()) {
                    DropdownMenuItem(
                        text = { Text("Vacío") },
                        onClick = {
                            onValueChange("")
                            expanded = false
                        },
                    )
                }
                choices.forEach { (choiceValue, help) ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(choiceValue)
                                if (help.isNotBlank()) Text(help, style = MaterialTheme.typography.bodySmall, color = p.textSecondary)
                            }
                        },
                        onClick = {
                            onValueChange(choiceValue)
                            expanded = false
                        },
                    )
                }
            }
        }
    } else if (option.type.equals("bool", ignoreCase = true)) {
        val checked = (value.ifBlank { option.valueStr }).equals("true", ignoreCase = true)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, color = p.textPrimary)
                if (option.help.isNotBlank()) Text(option.help, style = MaterialTheme.typography.bodySmall, color = p.textSecondary)
                if (metadata.isNotBlank()) Text(metadata, style = MaterialTheme.typography.labelSmall, color = p.textMuted)
                if (option.defaultStr.isNotBlank()) Text("Predeterminado: ${option.defaultStr}", style = MaterialTheme.typography.labelSmall, color = p.textMuted)
            }
            Switch(
                checked = checked,
                onCheckedChange = { onValueChange(it.toString()) },
            )
        }
    } else {
        val normalizedType = option.type.lowercase()
        val keyboardType = when (normalizedType) {
            "int", "int64", "uint", "uint64", "integer" -> KeyboardType.Number
            "float64", "float32", "number" -> KeyboardType.Decimal
            else -> KeyboardType.Text
        }
        val isArray = normalizedType == "stringarray" || normalizedType == "string_array"
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            placeholder = if (option.defaultStr.isNotBlank()) {
                { Text("Predeterminado: ${option.defaultStr}") }
            } else null,
            supportingText = {
                Column {
                    if (option.help.isNotBlank()) Text(option.help)
                    if (metadata.isNotBlank()) Text(metadata, style = MaterialTheme.typography.labelSmall, color = p.textMuted)
                    if (choices.isNotEmpty()) {
                        Text(
                            "Ejemplos: " + choices.joinToString(", ") { it.first },
                            style = MaterialTheme.typography.labelSmall,
                            color = p.textSecondary,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (isArray) Text("Lista: introduce los valores separados por comas.", style = MaterialTheme.typography.labelSmall)
                    if (option.isPath) Text("Introduce la ruta que rclone debe utilizar; el selector SAF no equivale a una ruta POSIX.", style = MaterialTheme.typography.labelSmall)
                    if (option.executable) Text("Aviso: este campo puede indicar un ejecutable externo.", style = MaterialTheme.typography.labelSmall, color = p.statusWarning)
                }
            },
            visualTransformation = if (option.isPassword || option.sensitive) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            singleLine = !isArray,
            minLines = if (isArray) 2 else 1,
            maxLines = if (isArray) 4 else 1,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
