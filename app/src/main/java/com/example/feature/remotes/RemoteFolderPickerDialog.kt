package com.example.feature.remotes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.remote.RemotePathUtils
import com.example.core.security.LogSanitizer
import com.example.core.ui.components.KiwaRecessedWell
import com.example.core.ui.components.KiwaStatusBadge
import com.example.core.ui.components.KiwaTactileButton
import com.example.core.ui.components.StatusTone
import com.example.core.ui.theme.KiwaTheme
import com.example.engine.RemoteEntry
import kotlinx.coroutines.launch

/**
 * Reusable remote + folder picker dialog backed by real rclone RC `operations/list`.
 * Preserves each remote's logical root (never injects hardcoded subfolders) and surfaces
 * classified auth/network/permission errors instead of showing a fake empty directory.
 */
@Composable
fun RemoteFolderPickerDialog(
    title: String,
    availableRemotes: List<String>,
    initialRemote: String,
    initialPath: String = "",
    onListEntries: suspend (remoteName: String, path: String) -> Result<List<RemoteEntry>>,
    onConfirmSelection: (remoteName: String, relativePath: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = KiwaTheme.palette
    val scope = rememberCoroutineScope()

    var selectedRemote by remember(availableRemotes, initialRemote) {
        mutableStateOf(
            initialRemote.takeIf { it.isNotBlank() && (availableRemotes.isEmpty() || it in availableRemotes) }
                ?: availableRemotes.firstOrNull().orEmpty(),
        )
    }
    var currentPath by remember(selectedRemote, initialPath) {
        mutableStateOf(
            if (selectedRemote == initialRemote) {
                runCatching { RemotePathUtils.normalizeRelativePath(initialPath) }.getOrDefault("")
            } else {
                ""
            },
        )
    }
    var directories by remember { mutableStateOf<List<RemoteEntry>>(emptyList()) }
    var fileCount by remember { mutableStateOf(0) }
    var isLoading by remember { mutableStateOf(false) }
    var errorHealth by remember { mutableStateOf<RemoteHealthStatus?>(null) }
    var errorDetail by remember { mutableStateOf<String?>(null) }
    var reloadNonce by remember { mutableStateOf(0) }
    var dropdownExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(selectedRemote, currentPath, reloadNonce) {
        if (selectedRemote.isBlank()) {
            directories = emptyList()
            fileCount = 0
            errorHealth = null
            errorDetail = null
            isLoading = false
            return@LaunchedEffect
        }
        isLoading = true
        errorHealth = null
        errorDetail = null
        val res = onListEntries(selectedRemote, currentPath)
        res.fold(
            onSuccess = { entries ->
                directories = entries.filter { it.isDir }.sortedBy { it.name.lowercase() }
                fileCount = entries.count { !it.isDir }
                errorHealth = null
                errorDetail = null
            },
            onFailure = { err ->
                directories = emptyList()
                fileCount = 0
                val safeMsg = LogSanitizer.sanitize(err.message ?: "No se pudo listar la carpeta")
                errorHealth = RemotePathUtils.classifyListError(err, safeMsg)
                errorDetail = safeMsg
            },
        )
        isLoading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(title, style = MaterialTheme.typography.titleLarge, color = p.textPrimary)
                Text(
                    text = "Raíz lógica del remoto respetada tal como está configurada en rclone.",
                    style = MaterialTheme.typography.labelSmall,
                    color = p.textSecondary,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Remote selector dropdown
                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = selectedRemote,
                        onValueChange = {},
                        readOnly = true,
                        enabled = availableRemotes.isNotEmpty(),
                        label = { Text("Nube / remoto") },
                        placeholder = {
                            Text(if (availableRemotes.isEmpty()) "No hay remotos configurados" else "Seleccionar remoto")
                        },
                        trailingIcon = {
                            IconButton(
                                onClick = { dropdownExpanded = !dropdownExpanded },
                                enabled = availableRemotes.isNotEmpty(),
                            ) {
                                Icon(Icons.Outlined.ArrowDropDown, contentDescription = "Cambiar remoto")
                            }
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("folder_picker_remote_field"),
                    )
                    DropdownMenu(
                        expanded = dropdownExpanded,
                        onDismissRequest = { dropdownExpanded = false },
                        modifier = Modifier.fillMaxWidth(0.9f),
                    ) {
                        availableRemotes.forEach { remote ->
                            DropdownMenuItem(
                                text = { Text(remote) },
                                onClick = {
                                    dropdownExpanded = false
                                    if (remote != selectedRemote) {
                                        selectedRemote = remote
                                        currentPath = ""
                                    }
                                },
                            )
                        }
                    }
                }

                // Breadcrumb & current logical path bar
                KiwaRecessedWell(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(
                            onClick = { currentPath = RemotePathUtils.parentPath(currentPath) },
                            enabled = currentPath.isNotEmpty() && !isLoading,
                            modifier = Modifier.testTag("folder_picker_up_button"),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = "Subir carpeta",
                                tint = if (currentPath.isNotEmpty()) p.textPrimary else p.textMuted,
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = RemotePathUtils.formatRemoteDisplayPath(selectedRemote, currentPath),
                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                color = p.accentAqua,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("folder_picker_current_path"),
                            )
                            Text(
                                text = if (currentPath.isEmpty()) "Raíz lógica" else "Subcarpeta",
                                style = MaterialTheme.typography.labelSmall,
                                color = p.textMuted,
                            )
                        }
                        IconButton(
                            onClick = { reloadNonce++ },
                            enabled = selectedRemote.isNotBlank() && !isLoading,
                            modifier = Modifier.testTag("folder_picker_refresh_button"),
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = "Recargar carpeta", tint = p.textSecondary)
                        }
                    }
                }

                // Directory listing / loading / classified error states
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 280.dp),
                ) {
                    when {
                        selectedRemote.isBlank() -> {
                            KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    "Configura o importa al menos un remoto en la pestaña Remotos.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = p.textSecondary,
                                )
                            }
                        }

                        isLoading -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 28.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator(color = p.primary, modifier = Modifier.size(28.dp))
                                Text(
                                    "Listando carpetas reales en rclone…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = p.textSecondary,
                                )
                            }
                        }

                        errorHealth != null -> {
                            val health = errorHealth!!
                            val tone = when (health) {
                                RemoteHealthStatus.AUTH_EXPIRED,
                                RemoteHealthStatus.PERMISSION_DENIED,
                                RemoteHealthStatus.CONFIG_ERROR,
                                -> StatusTone.DANGER
                                else -> StatusTone.WARNING
                            }
                            KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Outlined.WarningAmber,
                                        contentDescription = null,
                                        tint = if (tone == StatusTone.DANGER) p.statusDanger else p.statusWarning,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    KiwaStatusBadge(label = health.label, tone = tone)
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = RemotePathUtils.userFriendlyErrorTitle(health),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = p.textPrimary,
                                )
                                Text(
                                    text = RemotePathUtils.userFriendlyErrorHint(health),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = p.textSecondary,
                                )
                                errorDetail?.let { detail ->
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = detail,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = p.statusDanger,
                                        maxLines = 4,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                KiwaTactileButton(
                                    label = "Volver a intentar",
                                    icon = Icons.Outlined.Refresh,
                                    onClick = { scope.launch { reloadNonce++ } },
                                    primary = false,
                                    testTag = "folder_picker_retry_button",
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        directories.isEmpty() -> {
                            KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = if (fileCount == 0) {
                                        "Carpeta vacía. Puedes seleccionar esta carpeta directamente."
                                    } else {
                                        "No hay subcarpetas aquí ($fileCount archivos). Puedes seleccionar esta carpeta."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = p.textSecondary,
                                    modifier = Modifier.testTag("folder_picker_empty_message"),
                                )
                            }
                        }

                        else -> {
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(directories, key = { it.path }) { dir ->
                                    KiwaRecessedWell(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                currentPath = runCatching {
                                                    RemotePathUtils.normalizeRelativePath(dir.path)
                                                }.getOrDefault(dir.path.trim('/'))
                                            }
                                            .testTag("folder_picker_item_${dir.name}"),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(
                                                imageVector = Icons.Outlined.Folder,
                                                contentDescription = null,
                                                tint = p.primary,
                                                modifier = Modifier.size(20.dp),
                                            )
                                            Spacer(modifier = Modifier.width(10.dp))
                                            Text(
                                                text = dir.name,
                                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                                color = p.textPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirmSelection(selectedRemote, currentPath) },
                enabled = selectedRemote.isNotBlank() && !isLoading && errorHealth == null,
                modifier = Modifier.testTag("folder_picker_confirm_button"),
            ) {
                Text(if (currentPath.isEmpty()) "Usar raíz lógica" else "Seleccionar esta carpeta")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("folder_picker_cancel_button"),
            ) {
                Text("Cancelar")
            }
        },
    )
}
