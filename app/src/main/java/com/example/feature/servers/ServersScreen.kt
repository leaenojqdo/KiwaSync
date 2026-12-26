package com.example.feature.servers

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
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.example.core.dlna.DirectPlayOnlyCapability
import com.example.core.dlna.DlnaProbeReport
import com.example.core.dlna.ObservedDlnaClient
import com.example.core.dlna.TvCompatibilityStatus
import com.example.core.serve.LocalServerConfig
import com.example.core.serve.LocalServerRuntimeInfo
import com.example.core.serve.LocalServerState
import com.example.core.serve.ServeTargetBuilder
import com.example.core.serve.ServerProtocol
import com.example.core.ui.components.KiwaKeyValueRow
import com.example.core.ui.components.KiwaPanel
import com.example.core.ui.components.KiwaRecessedWell
import com.example.core.ui.components.KiwaStatusBadge
import com.example.core.ui.components.KiwaTactileButton
import com.example.core.ui.components.StatusTone
import com.example.core.ui.theme.KiwaTheme
import com.example.engine.EngineStatus
import com.example.service.MulticastLockState

@Composable
fun ServersScreen(
    state: ServersUiState,
    viewModel: ServersViewModel,
    modifier: Modifier = Modifier,
) {
    val p = KiwaTheme.palette
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    var serverToDelete by remember { mutableStateOf<LocalServerConfig?>(null) }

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
                                text = "Compartir en red",
                                style = MaterialTheme.typography.headlineMedium,
                                color = p.textPrimary,
                            )
                            Text(
                                text = "Servidores locales oficiales rclone serve (WebDAV, HTTP y DLNA)",
                                style = MaterialTheme.typography.bodySmall,
                                color = p.textSecondary,
                            )
                        }
                        IconButton(
                            onClick = viewModel::refreshAll,
                            modifier = Modifier.testTag("servers_refresh_button"),
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = "Actualizar estado de servidores", tint = p.primary)
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    val badgePair = when {
                        state.engineStatus is EngineStatus.NotBundled ->
                            "AAR no incluido" to StatusTone.WARNING
                        state.capabilityError != null ->
                            "serve/* no disponible" to StatusTone.WARNING
                        state.supportedProtocols.isNotEmpty() ->
                            "Motor serve: ${state.supportedProtocols.sorted().joinToString(", ").uppercase()}" to StatusTone.SUCCESS
                        else ->
                            "Verificando rclone serve" to StatusTone.NEUTRAL
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        KiwaStatusBadge(label = badgePair.first, tone = badgePair.second)
                        KiwaStatusBadge(
                            label = if (state.activeCount == 1) "1 activo" else "${state.activeCount} activos",
                            tone = if (state.activeCount > 0) StatusTone.INFO else StatusTone.NEUTRAL,
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        KiwaKeyValueRow(
                            key = "Loopback seguro",
                            value = "127.0.0.1",
                            monoValue = true,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        KiwaKeyValueRow(
                            key = "IP local detectada",
                            value = if (state.lanAddresses.isEmpty()) "No detectada" else state.lanAddresses.joinToString(", "),
                            monoValue = true,
                        )
                        if (state.activeDlnaCount > 0 || state.multicastLockState.lastError != null) {
                            Spacer(modifier = Modifier.height(4.dp))
                            KiwaKeyValueRow(
                                key = "MulticastLock (SSDP)",
                                value = when {
                                    state.multicastLockState.lastError != null -> "Error"
                                    state.multicastLockState.isHeld -> "Activo"
                                    else -> "Inactivo"
                                },
                            )
                            state.multicastLockState.lastError?.let { mcErr ->
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(mcErr, style = MaterialTheme.typography.bodySmall, color = p.statusDanger)
                            }
                        }
                        if (state.capabilityError != null) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = state.capabilityError,
                                style = MaterialTheme.typography.bodySmall,
                                color = p.statusWarning,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        KiwaTactileButton(
                            label = "Nuevo servidor",
                            icon = Icons.Outlined.Add,
                            onClick = { viewModel.openCreateEditor(ServerProtocol.WEBDAV) },
                            primary = true,
                            testTag = "servers_create_button",
                            modifier = Modifier.weight(1f),
                        )
                        KiwaTactileButton(
                            label = "Nuevo DLNA",
                            icon = Icons.Outlined.Cast,
                            onClick = { viewModel.openCreateEditor(ServerProtocol.DLNA) },
                            primary = false,
                            testTag = "servers_create_dlna_button",
                            modifier = Modifier.weight(0.95f),
                        )
                    }

                    if (state.activeCount > 0) {
                        Spacer(modifier = Modifier.height(8.dp))
                        KiwaTactileButton(
                            label = "Detener todos",
                            icon = Icons.Outlined.Stop,
                            onClick = viewModel::stopAllServers,
                            primary = false,
                            testTag = "servers_stop_all_button",
                            modifier = Modifier.fillMaxWidth(),
                        )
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

            if (state.servers.isEmpty()) {
                item(key = "empty") {
                    KiwaPanel {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Dns, contentDescription = null, tint = p.textMuted)
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Aún no hay servidores configurados",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = p.textPrimary,
                                )
                                Text(
                                    text = "Crea un servidor WebDAV, HTTP o DLNA / UPnP para compartir cualquier remoto (incluidos crypt, union o agrupaciones combine) con TVs, Kodi u otras apps Android.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = p.textSecondary,
                                )
                            }
                        }
                    }
                }
            }

            items(state.servers, key = { it.id }) { server ->
                val runtime = state.runtimeStates[server.id] ?: LocalServerRuntimeInfo(server.id)
                LocalServerCard(
                    server = server,
                    runtime = runtime,
                    lanAddresses = state.lanAddresses,
                    multicastLockState = state.multicastLockState,
                    dlnaClients = if (server.protocol == ServerProtocol.DLNA && runtime.state == LocalServerState.RUNNING) {
                        state.dlnaClients
                    } else {
                        emptyList()
                    },
                    probeReport = state.dlnaProbeReports[server.id],
                    isProbing = server.id in state.probingServerIds,
                    onProbeDlna = { viewModel.probeDlnaServer(server) },
                    onStart = { viewModel.startServer(server.id) },
                    onStop = { viewModel.stopServer(server.id) },
                    onEdit = { viewModel.openEditEditor(server) },
                    onDelete = { serverToDelete = server },
                    onCopyUrl = { url ->
                        clipboardManager.setText(AnnotatedString(url))
                        viewModel.notifyCopiedUrl(url)
                    },
                )
            }

            if (ServerProtocol.plannedProtocols.isNotEmpty()) {
                item(key = "planned_protocols") {
                    KiwaPanel {
                        Text(
                            text = "Protocolos preparados en arquitectura",
                            style = MaterialTheme.typography.titleMedium,
                            color = p.textPrimary,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "FTP se integrará usando la misma API oficial serve/* de rclone sin rediseñar la app.",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.textSecondary,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        ServerProtocol.plannedProtocols.forEach { proto ->
                            KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(proto.displayName, style = MaterialTheme.typography.bodyMedium, color = p.textPrimary)
                                    KiwaStatusBadge(label = "Próximamente", tone = StatusTone.NEUTRAL)
                                }
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(proto.shortDescription, style = MaterialTheme.typography.labelSmall, color = p.textMuted)
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                        }
                    }
                }
            }

            item(key = "kodi_note") {
                KiwaPanel {
                    Text(
                        text = "Compatibilidad con TV, DLNA y Kodi",
                        style = MaterialTheme.typography.titleMedium,
                        color = p.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "${DirectPlayOnlyCapability.description} Los servidores rclone envían Range/Accept-Ranges para streaming progresivo sin descargar el archivo completo. La detección real en Smart TV (SSDP multicast) y la reproducción de cada códec deben verificarse en dispositivo físico con librclone.aar compilado.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.textSecondary,
                    )
                }
            }
        }
    }

    state.editor?.let { editor ->
        ServerEditorDialog(
            editor = editor,
            remotes = state.remotes,
            lanAddresses = state.lanAddresses,
            lanInterfaces = state.lanInterfaces,
            engineReady = state.engineStatus is EngineStatus.Ready,
            onUpdate = viewModel::updateEditor,
            onAddSource = viewModel::addGroupingSource,
            onUpdateSource = viewModel::updateGroupingSource,
            onRemoveSource = viewModel::removeGroupingSource,
            onBrowseFolder = viewModel::openFolderPicker,
            onSave = viewModel::saveEditor,
            onDismiss = viewModel::dismissEditor,
        )
    }

    state.folderPicker?.let { picker ->
        FolderPickerDialog(
            picker = picker,
            onNavigate = { nextPath -> viewModel.openFolderPicker(picker.remoteName, nextPath, picker.targetSourceIndex) },
            onConfirm = viewModel::confirmPickedFolder,
            onDismiss = viewModel::dismissFolderPicker,
        )
    }

    serverToDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { serverToDelete = null },
            title = { Text("Eliminar servidor '${target.name}'") },
            text = { Text("Se detendrá si está activo y se eliminará su configuración local. Los archivos en tus remotos no se modificarán.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteServer(target.id)
                        serverToDelete = null
                    },
                ) { Text("Eliminar", color = p.statusDanger) }
            },
            dismissButton = {
                TextButton(onClick = { serverToDelete = null }) { Text("Cancelar") }
            },
        )
    }
}

@Composable
private fun LocalServerCard(
    server: LocalServerConfig,
    runtime: LocalServerRuntimeInfo,
    lanAddresses: List<String>,
    multicastLockState: MulticastLockState,
    dlnaClients: List<ObservedDlnaClient>,
    probeReport: DlnaProbeReport?,
    isProbing: Boolean,
    onProbeDlna: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onCopyUrl: (String) -> Unit,
) {
    val p = KiwaTheme.palette
    val statusTone = when (runtime.state) {
        LocalServerState.RUNNING -> StatusTone.SUCCESS
        LocalServerState.STARTING -> StatusTone.INFO
        LocalServerState.ERROR -> StatusTone.DANGER
        LocalServerState.STOPPED -> StatusTone.NEUTRAL
    }
    val previewUrls = if (runtime.accessUrls.isNotEmpty()) {
        runtime.accessUrls
    } else {
        ServeTargetBuilder.buildAccessUrls(server, lanAddresses)
    }
    val isDlna = server.protocol == ServerProtocol.DLNA
    val isRunning = runtime.state == LocalServerState.RUNNING

    KiwaPanel(modifier = Modifier.fillMaxWidth().testTag("server_card_${server.id}")) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(server.name, style = MaterialTheme.typography.titleLarge, color = p.textPrimary)
                Text(server.targetDisplaySummary(), style = MaterialTheme.typography.bodySmall, color = p.textSecondary)
            }
            KiwaStatusBadge(label = runtime.state.displayLabel, tone = statusTone)
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KiwaStatusBadge(label = server.protocol.displayName.uppercase(), tone = StatusTone.INFO)
            KiwaStatusBadge(
                label = if (server.effectiveReadOnly) "Solo lectura" else "Lectura / Escritura",
                tone = if (server.effectiveReadOnly) StatusTone.NEUTRAL else StatusTone.WARNING,
            )
            if (server.authEnabled) {
                KiwaStatusBadge(label = "Auth básica", tone = StatusTone.SUCCESS)
            }
        }

        if (isDlna && server.isExposedBeyondLoopback) {
            Spacer(modifier = Modifier.height(8.dp))
            KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = p.statusWarning)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Red local (DLNA): cualquier televisor o dispositivo en esta LAN podrá navegar y reproducir el contenido compartido (solo lectura, sin contraseña).",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.statusWarning,
                    )
                }
            }
        } else if (server.isExposedBeyondLoopback) {
            Spacer(modifier = Modifier.height(8.dp))
            KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = p.statusWarning)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (server.authEnabled) {
                            "Escuchando fuera de 127.0.0.1 por HTTP sin cifrar (TLS). Úsalo solo en redes de confianza."
                        } else {
                            "Exposición de red local sin contraseña. Activa autenticación o usa 127.0.0.1."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = p.statusWarning,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
            KiwaKeyValueRow("Dirección", "${server.listenAddress}:${server.port}", monoValue = true)
            Spacer(modifier = Modifier.height(3.dp))
            KiwaKeyValueRow("Caché VFS", server.vfsCachePreset.displayName)
            if (isDlna) {
                Spacer(modifier = Modifier.height(3.dp))
                KiwaKeyValueRow("Nombre en TV", server.effectiveDlnaFriendlyName)
                Spacer(modifier = Modifier.height(3.dp))
                KiwaKeyValueRow(
                    "Interfaz / Anuncio",
                    "${server.dlnaInterfaceName.ifBlank { "Auto" }} · ${server.dlnaAnnounceIntervalSec}s",
                )
                if (server.dlnaUuid.isNotBlank()) {
                    Spacer(modifier = Modifier.height(3.dp))
                    KiwaKeyValueRow("UUID KiwaSync", server.dlnaUuid.take(18) + "…", monoValue = true)
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "UUID rclone: ${server.effectiveDlnaRcloneUuid}",
                    style = MaterialTheme.typography.labelSmall,
                    color = p.textMuted,
                )
                if (isRunning && multicastLockState.lastError != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Multicast: ${multicastLockState.lastError}",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.statusDanger,
                    )
                }
            }
            previewUrls.forEach { url ->
                val displayUrl = if (isDlna) "${url}rootDesc.xml" else url
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = displayUrl,
                        style = MaterialTheme.typography.labelSmall,
                        color = p.primary,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { onCopyUrl(displayUrl) }) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = "Copiar URL $displayUrl", tint = p.primary)
                    }
                }
            }
            Text(
                text = server.protocol.kodiHint,
                style = MaterialTheme.typography.labelSmall,
                color = p.textMuted,
            )
            runtime.errorMessage?.let { err ->
                Spacer(modifier = Modifier.height(6.dp))
                Text(err, style = MaterialTheme.typography.bodySmall, color = p.statusDanger)
            }
        }

        // Observed DLNA clients (real entries parsed from rclone logs; bounded ring buffer)
        if (isDlna && isRunning) {
            Spacer(modifier = Modifier.height(8.dp))
            KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Clientes DLNA observados (${dlnaClients.size})",
                    style = MaterialTheme.typography.labelLarge,
                    color = p.textPrimary,
                )
                if (dlnaClients.isEmpty()) {
                    Text(
                        text = "Ningún televisor o reproductor ha enviado peticiones aún (observado desde logs de rclone).",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.textMuted,
                    )
                } else {
                    dlnaClients.take(5).forEach { client ->
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = "${client.ipAddress} · ${client.lastAction} (${client.requestCount} pet.)",
                            style = MaterialTheme.typography.labelSmall,
                            color = p.textSecondary,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            KiwaTactileButton(
                label = if (isProbing) "Verificando DLNA…" else "Verificar DLNA y códecs",
                icon = Icons.Outlined.NetworkCheck,
                onClick = onProbeDlna,
                enabled = !isProbing,
                primary = false,
                testTag = "server_probe_dlna_${server.id}",
                modifier = Modifier.fillMaxWidth(),
            )
            probeReport?.let { report ->
                Spacer(modifier = Modifier.height(6.dp))
                KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                    if (report.error != null && !report.reachable) {
                        Text("Fallo al verificar: ${report.error}", style = MaterialTheme.typography.bodySmall, color = p.statusDanger)
                    } else {
                        Text(
                            text = "rootDesc.xml OK · CDS=${if (report.hasContentDirectory) "OK" else "NO"} · CMS=${if (report.hasConnectionManager) "OK" else "NO"} · Raíz: ${report.rootItemCount}/${report.rootTotalMatches}",
                            style = MaterialTheme.typography.labelSmall,
                            color = p.accentAqua,
                        )
                        report.error?.let { warn ->
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(warn, style = MaterialTheme.typography.labelSmall, color = p.statusWarning)
                        }
                        if (report.inspectedMedia.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            report.inspectedMedia.forEach { media ->
                                val toneColor = when (media.compatibilityStatus) {
                                    TvCompatibilityStatus.COMPATIBLE -> p.statusSuccess
                                    TvCompatibilityStatus.MAY_FAIL -> p.statusWarning
                                    TvCompatibilityStatus.LIKELY_INCOMPATIBLE -> p.statusDanger
                                    TvCompatibilityStatus.UNKNOWN -> p.textMuted
                                }
                                Text(
                                    text = "• ${media.fileName}: ${media.compatibilityStatus.label} (${media.videoCodec ?: media.mimeType}${media.audioCodec?.let { "/$it" }.orEmpty()})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = toneColor,
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val isStarting = runtime.state == LocalServerState.STARTING
            KiwaTactileButton(
                label = when {
                    isRunning -> "Detener"
                    isStarting -> "Iniciando…"
                    else -> "Iniciar"
                },
                icon = if (isRunning) Icons.Outlined.Stop else Icons.Outlined.PlayArrow,
                onClick = if (isRunning) onStop else onStart,
                enabled = !isStarting,
                primary = !isRunning,
                testTag = "server_toggle_${server.id}",
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = onEdit,
                modifier = Modifier.testTag("server_edit_${server.id}"),
            ) {
                Icon(Icons.Outlined.Edit, contentDescription = "Editar ${server.name}", tint = p.textSecondary)
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier.testTag("server_delete_${server.id}"),
            ) {
                Icon(Icons.Outlined.Delete, contentDescription = "Eliminar ${server.name}", tint = p.statusDanger)
            }
        }
    }
}
