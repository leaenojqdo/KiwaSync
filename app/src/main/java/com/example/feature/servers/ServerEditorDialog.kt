package com.example.feature.servers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Folder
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.core.dlna.DlnaDeviceXml
import com.example.core.serve.LocalServerConfig
import com.example.core.serve.NetworkInterfaceInfo
import com.example.core.serve.ServeTargetMode
import com.example.core.serve.ServerProtocol
import com.example.core.serve.ServerValidator
import com.example.core.serve.VfsCachePreset
import com.example.core.ui.components.KiwaRecessedWell
import com.example.core.ui.components.KiwaSegmentedControl
import com.example.core.ui.components.KiwaTactileButton
import com.example.core.ui.components.SegmentedOption
import com.example.core.ui.theme.KiwaTheme

@Composable
internal fun ServerEditorDialog(
    editor: ServerEditorState,
    remotes: List<RemoteOptionItem>,
    lanAddresses: List<String>,
    lanInterfaces: List<NetworkInterfaceInfo>,
    engineReady: Boolean,
    onUpdate: ((ServerEditorState) -> ServerEditorState) -> Unit,
    onAddSource: () -> Unit,
    onUpdateSource: (Int, (com.example.core.serve.ServerSource) -> com.example.core.serve.ServerSource) -> Unit,
    onRemoveSource: (Int) -> Unit,
    onBrowseFolder: (remoteName: String, path: String, sourceIndex: Int?) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = KiwaTheme.palette

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (editor.isEditing) "Editar servidor local" else "Nuevo servidor local",
                style = MaterialTheme.typography.titleLarge,
                color = p.textPrimary,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = editor.name,
                    onValueChange = { v -> onUpdate { it.copy(name = v) } },
                    label = { Text("Nombre del servidor") },
                    placeholder = { Text("Ej. Cine Kodi, TV Salón") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("server_name_input"),
                )

                Text("Protocolo (rclone serve)", style = MaterialTheme.typography.labelLarge, color = p.textPrimary)
                KiwaSegmentedControl(
                    options = ServerProtocol.activeProtocols.map { proto ->
                        SegmentedOption(
                            value = proto,
                            label = if (proto == ServerProtocol.DLNA) "DLNA" else proto.displayName,
                            testTag = "server_proto_${proto.rcloneType}",
                        )
                    },
                    selected = editor.protocol,
                    onSelect = { proto ->
                        onUpdate { ed ->
                            val newPort = if (!ed.isEditing && ed.portText == ed.protocol.defaultPort.toString()) {
                                proto.defaultPort.toString()
                            } else {
                                ed.portText
                            }
                            val firstLan = lanInterfaces.firstOrNull { it.isPrivateLan } ?: lanInterfaces.firstOrNull()
                            val newListen = if (proto == ServerProtocol.DLNA && !ed.isEditing && ed.listenAddress == LocalServerConfig.DEFAULT_LISTEN_ADDRESS) {
                                firstLan?.ipv4Address ?: LocalServerConfig.ALL_IPV4_ADDRESS
                            } else {
                                ed.listenAddress
                            }
                            val newIface = if (proto == ServerProtocol.DLNA && ed.dlnaInterfaceName.isBlank()) {
                                firstLan?.name.orEmpty()
                            } else {
                                ed.dlnaInterfaceName
                            }
                            ed.copy(
                                protocol = proto,
                                portText = newPort,
                                listenAddress = newListen,
                                dlnaInterfaceName = newIface,
                                readOnly = if (!proto.supportsWrite) true else ed.readOnly,
                                authEnabled = if (!proto.supportsBasicAuth) false else ed.authEnabled,
                            )
                        }
                    },
                )
                Text(editor.protocol.shortDescription, style = MaterialTheme.typography.bodySmall, color = p.textSecondary)

                // DLNA-specific configuration
                if (editor.protocol == ServerProtocol.DLNA) {
                    Text("Configuración DLNA / UPnP AV", style = MaterialTheme.typography.labelLarge, color = p.textPrimary)
                    OutlinedTextField(
                        value = editor.dlnaFriendlyName,
                        onValueChange = { v -> onUpdate { it.copy(dlnaFriendlyName = v) } },
                        label = { Text("Nombre visible en TV / Kodi") },
                        placeholder = { Text(editor.name.ifBlank { "KiwaSync Media" }) },
                        supportingText = { Text("Si creas varios servidores DLNA, usa nombres distintos.") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("server_dlna_friendly_name_input"),
                    )
                    DlnaInterfaceSelectorField(
                        selectedInterface = editor.dlnaInterfaceName,
                        interfaces = lanInterfaces,
                        onSelect = { iface ->
                            onUpdate { ed ->
                                ed.copy(
                                    dlnaInterfaceName = iface?.name.orEmpty(),
                                    listenAddress = iface?.ipv4Address ?: ed.listenAddress,
                                )
                            }
                        },
                    )
                    OutlinedTextField(
                        value = editor.dlnaAnnounceIntervalText,
                        onValueChange = { v -> onUpdate { it.copy(dlnaAnnounceIntervalText = v.filter { ch -> ch.isDigit() }.take(4)) } },
                        label = { Text("Intervalo anuncio SSDP (30–3600 s)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("server_dlna_interval_input"),
                    )
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        val effectiveName = editor.dlnaFriendlyName.trim().ifBlank { editor.name.trim().ifBlank { "KiwaSync Media" } }
                        Text(
                            text = if (editor.dlnaUuid.isNotBlank()) {
                                "UUID KiwaSync: ${editor.dlnaUuid}"
                            } else {
                                "UUID estable: se asignará al guardar y no cambiará al renombrar."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = p.textSecondary,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "UUID rclone (MD5 del nombre): ${DlnaDeviceXml.computeRcloneMd5Uuid(effectiveName)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = p.textMuted,
                        )
                    }
                }

                // Content selection mode
                Text("Contenido compartido", style = MaterialTheme.typography.labelLarge, color = p.textPrimary)
                KiwaSegmentedControl(
                    options = listOf(
                        SegmentedOption(ServeTargetMode.SINGLE_REMOTE, "Remoto", "server_mode_single"),
                        SegmentedOption(ServeTargetMode.GROUPING_COMBINE, "Combine", "server_mode_combine"),
                        SegmentedOption(ServeTargetMode.GROUPING_UNION, "Union", "server_mode_union"),
                    ),
                    selected = editor.targetMode,
                    onSelect = { mode -> onUpdate { it.copy(targetMode = mode) } },
                )
                Text(editor.targetMode.shortDescription, style = MaterialTheme.typography.bodySmall, color = p.textSecondary)

                when (editor.targetMode) {
                    ServeTargetMode.SINGLE_REMOTE -> {
                        RemoteSelectorField(
                            label = "Remoto configurado",
                            selectedRemote = editor.remoteName,
                            remotes = remotes,
                            onSelectRemote = { name -> onUpdate { it.copy(remoteName = name) } },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedTextField(
                                value = editor.remotePath,
                                onValueChange = { v -> onUpdate { it.copy(remotePath = v) } },
                                label = { Text("Carpeta (opcional)") },
                                placeholder = { Text("Raíz si se deja vacío") },
                                singleLine = true,
                                modifier = Modifier.weight(1f).testTag("server_remote_path_input"),
                            )
                            IconButton(
                                onClick = { onBrowseFolder(editor.remoteName, editor.remotePath, null) },
                                enabled = engineReady && editor.remoteName.isNotBlank(),
                                modifier = Modifier.testTag("server_browse_folder_button"),
                            ) {
                                Icon(Icons.Outlined.FolderOpen, contentDescription = "Elegir carpeta remota", tint = p.primary)
                            }
                        }
                    }

                    ServeTargetMode.GROUPING_COMBINE, ServeTargetMode.GROUPING_UNION -> {
                        editor.sources.forEachIndexed { idx, src ->
                            KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "Origen #${idx + 1}",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = p.primary,
                                    )
                                    IconButton(onClick = { onRemoveSource(idx) }) {
                                        Icon(Icons.Outlined.Delete, contentDescription = "Quitar origen", tint = p.statusDanger)
                                    }
                                }
                                if (editor.targetMode == ServeTargetMode.GROUPING_COMBINE) {
                                    OutlinedTextField(
                                        value = src.mountName,
                                        onValueChange = { v -> onUpdateSource(idx) { it.copy(mountName = v) } },
                                        label = { Text("Nombre de carpeta virtual") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                }
                                RemoteSelectorField(
                                    label = "Remoto",
                                    selectedRemote = src.remoteName,
                                    remotes = remotes,
                                    onSelectRemote = { name -> onUpdateSource(idx) { it.copy(remoteName = name) } },
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    OutlinedTextField(
                                        value = src.remotePath,
                                        onValueChange = { v -> onUpdateSource(idx) { it.copy(remotePath = v) } },
                                        label = { Text("Subcarpeta (opcional)") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                    IconButton(
                                        onClick = { onBrowseFolder(src.remoteName, src.remotePath, idx) },
                                        enabled = engineReady && src.remoteName.isNotBlank(),
                                    ) {
                                        Icon(Icons.Outlined.FolderOpen, contentDescription = "Elegir carpeta", tint = p.primary)
                                    }
                                }
                            }
                        }
                        KiwaTactileButton(
                            label = "Añadir carpeta / nube",
                            icon = Icons.Outlined.Add,
                            onClick = onAddSource,
                            primary = false,
                            testTag = "server_add_source_button",
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                // Network listen address & port
                Text("Red y puerto", style = MaterialTheme.typography.labelLarge, color = p.textPrimary)
                ListenAddressSelector(
                    selected = editor.listenAddress,
                    lanAddresses = lanAddresses,
                    onSelect = { addr -> onUpdate { it.copy(listenAddress = addr) } },
                )
                OutlinedTextField(
                    value = editor.listenAddress,
                    onValueChange = { v -> onUpdate { it.copy(listenAddress = v.trim()) } },
                    label = { Text("Dirección de escucha") },
                    supportingText = {
                        Text(
                            if (editor.protocol == ServerProtocol.DLNA) {
                                "Usa tu IP Wi-Fi/LAN para que televisores y Kodi encuentren el servidor."
                            } else {
                                "Predeterminado: 127.0.0.1 (solo este dispositivo)."
                            },
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("server_listen_addr_input"),
                )
                OutlinedTextField(
                    value = editor.portText,
                    onValueChange = { v -> onUpdate { it.copy(portText = v.filter { ch -> ch.isDigit() }.take(5)) } },
                    label = { Text("Puerto (${ServerValidator.MIN_PORT}–${ServerValidator.MAX_PORT})") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("server_port_input"),
                )

                // Read-only toggle (default ON; forced ON for HTTP/DLNA)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Solo lectura (recomendado)", style = MaterialTheme.typography.bodyMedium, color = p.textPrimary)
                        Text(
                            text = when (editor.protocol) {
                                ServerProtocol.WEBDAV -> "Evita borrados o cambios accidentales desde Kodi o exploradores."
                                ServerProtocol.DLNA -> "DLNA es siempre de solo lectura y sin transcodificación."
                                else -> "El protocolo ${editor.protocol.displayName} siempre es de solo lectura."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = p.textSecondary,
                        )
                    }
                    Switch(
                        checked = if (!editor.protocol.supportsWrite) true else editor.readOnly,
                        enabled = editor.protocol.supportsWrite,
                        onCheckedChange = { checked -> onUpdate { it.copy(readOnly = checked) } },
                        modifier = Modifier.testTag("server_readonly_switch"),
                    )
                }

                // Optional HTTP Basic Auth (not supported by DLNA/UPnP)
                if (editor.protocol.supportsBasicAuth) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Autenticación (usuario y contraseña)", style = MaterialTheme.typography.bodyMedium, color = p.textPrimary)
                            Text(
                                "La contraseña se cifra con Android Keystore antes de guardarse.",
                                style = MaterialTheme.typography.labelSmall,
                                color = p.textSecondary,
                            )
                        }
                        Switch(
                            checked = editor.authEnabled,
                            onCheckedChange = { checked -> onUpdate { it.copy(authEnabled = checked) } },
                            modifier = Modifier.testTag("server_auth_switch"),
                        )
                    }
                    if (editor.authEnabled) {
                        OutlinedTextField(
                            value = editor.authUsername,
                            onValueChange = { v -> onUpdate { it.copy(authUsername = v) } },
                            label = { Text("Usuario") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("server_auth_user_input"),
                        )
                        OutlinedTextField(
                            value = editor.passwordInput,
                            onValueChange = { v -> onUpdate { it.copy(passwordInput = v, clearStoredPassword = false) } },
                            label = {
                                Text(
                                    if (editor.hasStoredPassword && editor.passwordInput.isEmpty()) {
                                        "Contraseña (ya guardada; déjalo vacío para mantenerla)"
                                    } else {
                                        "Contraseña"
                                    },
                                )
                            },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("server_auth_pass_input"),
                        )
                    }
                }

                // Streaming VFS cache preset
                Text("Caché VFS para streaming", style = MaterialTheme.typography.labelLarge, color = p.textPrimary)
                KiwaSegmentedControl(
                    options = listOf(
                        SegmentedOption(VfsCachePreset.STREAM_OFF, "Directo", "server_vfs_off"),
                        SegmentedOption(VfsCachePreset.MINIMAL, "Mínima", "server_vfs_minimal"),
                        SegmentedOption(VfsCachePreset.FULL_BOUNDED, "512 MiB", "server_vfs_full"),
                    ),
                    selected = editor.vfsCachePreset,
                    onSelect = { preset -> onUpdate { it.copy(vfsCachePreset = preset) } },
                )
                Text(editor.vfsCachePreset.shortDescription, style = MaterialTheme.typography.bodySmall, color = p.textSecondary)

                // Warnings & validation errors
                if (editor.validationWarnings.isNotEmpty()) {
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        editor.validationWarnings.forEach { warning ->
                            Row(verticalAlignment = Alignment.Top) {
                                Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = p.statusWarning)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(warning, style = MaterialTheme.typography.bodySmall, color = p.statusWarning)
                            }
                        }
                    }
                }
                if (editor.validationErrors.isNotEmpty()) {
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        editor.validationErrors.forEach { error ->
                            Text("• $error", style = MaterialTheme.typography.bodySmall, color = p.statusDanger)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onSave,
                enabled = !editor.isSaving && editor.validationErrors.isEmpty(),
                modifier = Modifier.testTag("server_save_button"),
            ) {
                Text(if (editor.isSaving) "Guardando…" else "Guardar")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )
}

@Composable
private fun DlnaInterfaceSelectorField(
    selectedInterface: String,
    interfaces: List<NetworkInterfaceInfo>,
    onSelect: (NetworkInterfaceInfo?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val p = KiwaTheme.palette

    Column(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = selectedInterface.ifBlank { "Automática (interfaces activas)" },
            onValueChange = {},
            readOnly = true,
            label = { Text("Interfaz SSDP multicast") },
            trailingIcon = {
                IconButton(onClick = { expanded = true }) {
                    Icon(Icons.Outlined.ArrowDropDown, contentDescription = "Elegir interfaz de red")
                }
            },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = true },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("Automática (interfaces con multicast)") },
                onClick = {
                    onSelect(null)
                    expanded = false
                },
            )
            interfaces.forEach { iface ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text("${iface.name} (${iface.ipv4Address})", fontWeight = FontWeight.SemiBold)
                            Text(
                                text = buildString {
                                    append(if (iface.supportsMulticast) "Multicast OK" else "Sin flag multicast")
                                    append(if (iface.isPrivateLan) " · LAN privada" else " · No privada")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = p.textSecondary,
                            )
                        }
                    },
                    onClick = {
                        onSelect(iface)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun RemoteSelectorField(
    label: String,
    selectedRemote: String,
    remotes: List<RemoteOptionItem>,
    onSelectRemote: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val p = KiwaTheme.palette

    Column(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = selectedRemote,
            onValueChange = onSelectRemote,
            label = { Text(label) },
            placeholder = { Text(if (remotes.isEmpty()) "Nombre del remoto (sin ':')" else "Selecciona o escribe un remoto") },
            trailingIcon = if (remotes.isNotEmpty()) {
                {
                    IconButton(onClick = { expanded = true }) {
                        Icon(Icons.Outlined.ArrowDropDown, contentDescription = "Mostrar remotos")
                    }
                }
            } else null,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            remotes.forEach { remote ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(remote.name, fontWeight = FontWeight.SemiBold)
                            Text("Backend: ${remote.type}", style = MaterialTheme.typography.labelSmall, color = p.textSecondary)
                        }
                    },
                    onClick = {
                        onSelectRemote(remote.name)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun ListenAddressSelector(
    selected: String,
    lanAddresses: List<String>,
    onSelect: (String) -> Unit,
) {
    val quickOptions = remember(lanAddresses) {
        buildList {
            add(SegmentedOption(LocalServerConfig.DEFAULT_LISTEN_ADDRESS, "Local", "server_addr_loopback"))
            val firstLan = lanAddresses.firstOrNull()
            if (firstLan != null) {
                add(SegmentedOption(firstLan, "Wi-Fi / LAN", "server_addr_lan"))
            }
            add(SegmentedOption(LocalServerConfig.ALL_IPV4_ADDRESS, "Todas (0.0.0.0)", "server_addr_all"))
        }
    }
    KiwaSegmentedControl(
        options = quickOptions,
        selected = selected,
        onSelect = onSelect,
    )
}

@Composable
internal fun FolderPickerDialog(
    picker: FolderPickerState,
    onNavigate: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = KiwaTheme.palette
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Carpeta en ${picker.remoteName}") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        enabled = picker.currentPath.isNotEmpty(),
                        onClick = {
                            val parent = picker.currentPath.substringBeforeLast('/', "")
                            onNavigate(parent)
                        },
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Subir nivel", tint = p.textPrimary)
                    }
                    Text(
                        text = if (picker.currentPath.isEmpty()) "/" else "/${picker.currentPath}",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.textSecondary,
                    )
                }

                when {
                    picker.isLoading -> CircularProgressIndicator(color = p.primary)
                    picker.error != null -> Text(picker.error, style = MaterialTheme.typography.bodySmall, color = p.statusDanger)
                    picker.entries.isEmpty() -> Text("Sin subcarpetas en esta ruta.", style = MaterialTheme.typography.bodySmall, color = p.textMuted)
                    else -> picker.entries.forEach { dir ->
                        KiwaRecessedWell(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onNavigate(dir.path) },
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Outlined.Folder, contentDescription = null, tint = p.primary)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(dir.name, style = MaterialTheme.typography.bodyMedium, color = p.textPrimary)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Usar esta carpeta")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )
}
