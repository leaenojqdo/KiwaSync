package com.example.feature.settings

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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.MainUiState
import com.example.MainViewModel
import com.example.RcloneImportPrompt
import com.example.core.security.ConfigEncryptionStatus
import com.example.core.security.VaultState
import com.example.core.storage.CacheManager
import com.example.core.transfer.ConflictPolicy
import com.example.core.ui.FormatUtils
import com.example.core.ui.components.KiwaKeyValueRow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.example.core.ui.components.KiwaPanel
import com.example.core.ui.components.KiwaRecessedWell
import com.example.core.ui.components.KiwaSegmentedControl
import com.example.core.ui.components.KiwaStatusBadge
import com.example.core.ui.components.KiwaTactileButton
import com.example.core.ui.components.SegmentedOption
import com.example.core.ui.components.StatusTone
import com.example.core.ui.theme.KiwaTheme
import com.example.core.ui.theme.ThemeMode
import com.example.core.update.UpdateStatus
import com.example.engine.EngineStatus

@Composable
fun SettingsScreen(
    state: MainUiState,
    viewModel: MainViewModel,
    modifier: Modifier = Modifier,
) {
    val p = KiwaTheme.palette
    val context = LocalContext.current

    var pendingVaultExportUri by remember { mutableStateOf<Uri?>(null) }
    var pendingVaultImportUri by remember { mutableStateOf<Uri?>(null) }
    var pendingRcloneExportUri by remember { mutableStateOf<Uri?>(null) }
    var confirmRestorePrevious by remember { mutableStateOf(false) }
    var confirmResetVault by remember { mutableStateOf(false) }

    val rcloneImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.inspectSelectedRcloneConfig(context, uri)
        }
    }

    val rcloneExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) {
            pendingRcloneExportUri = uri
        }
    }

    val vaultExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri != null) {
            pendingVaultExportUri = uri
        }
    }

    val vaultImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            pendingVaultImportUri = uri
        }
    }

    val themeOptions = listOf(
        SegmentedOption(ThemeMode.SYSTEM, "Sistema", "theme_option_system"),
        SegmentedOption(ThemeMode.LIGHT, "Claro", "theme_option_light"),
        SegmentedOption(ThemeMode.DARK, "Oscuro", "theme_option_dark"),
    )
    val concurrencyOptions = (1..4).map { SegmentedOption(it, "$it", "concurrency_option_$it") }
    val bwOptions = listOf(
        SegmentedOption(0, "Libre", "bw_option_0"),
        SegmentedOption(2, "2M", "bw_option_2"),
        SegmentedOption(5, "5M", "bw_option_5"),
        SegmentedOption(15, "15M", "bw_option_15"),
    )

    val cacheLimitOptions = CacheManager.ALLOWED_TEMP_LIMIT_OPTIONS_MB.map { mb ->
        SegmentedOption(mb, "${mb}M", "cache_limit_option_$mb")
    }

    LaunchedEffect(Unit) {
        viewModel.refreshStorageBreakdown()
    }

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
            item(key = "appearance") {
                KiwaPanel {
                    Text("Apariencia visual", style = MaterialTheme.typography.titleLarge, color = p.textPrimary)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "Temas propios claro y oscuro sin colores dinámicos del sistema.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    KiwaSegmentedControl(themeOptions, state.preferences.themeMode, viewModel::setThemeMode)
                }
            }

            item(key = "transfers_prefs") {
                KiwaPanel {
                    Text("Transferencias, red y batería", style = MaterialTheme.typography.titleLarge, color = p.textPrimary)
                    Spacer(modifier = Modifier.height(10.dp))
                    Text("Concurrencia máxima", style = MaterialTheme.typography.titleMedium, color = p.textPrimary)
                    Spacer(modifier = Modifier.height(6.dp))
                    KiwaSegmentedControl(concurrencyOptions, state.preferences.maxConcurrentTransfers, viewModel::setMaxConcurrentTransfers)
                    Spacer(modifier = Modifier.height(10.dp))
                    Text("Límite de velocidad (MB/s)", style = MaterialTheme.typography.titleMedium, color = p.textPrimary)
                    Spacer(modifier = Modifier.height(6.dp))
                    KiwaSegmentedControl(bwOptions, state.preferences.bandwidthLimitMbPerSec, viewModel::setBandwidthLimitMbPerSec)
                    Spacer(modifier = Modifier.height(10.dp))
                    SettingSwitch("Solo Wi‑Fi / red no medida", "Evita consumir datos móviles en cola.", state.preferences.unmeteredNetworkOnly, viewModel::setUnmeteredOnly)
                    SettingSwitch("Respetar batería baja", "Pausa transferencias automáticas con poca batería.", state.preferences.requireBatteryNotLow, viewModel::setRequireBatteryNotLow)
                    SettingSwitch("Verificar hash/lectura por defecto", "Exige integridad remota antes de completar.", state.preferences.verifyWithHashByDefault, viewModel::setVerifyWithHashByDefault)
                    SettingSwitch("Conservar originales por defecto", "Desactiva el borrado automático hasta que lo habilites.", state.preferences.keepOriginalsByDefault, viewModel::setKeepOriginalsByDefault)
                    SettingSwitch("Reducir transiciones", "Ahorra GPU en dispositivos modestos.", state.preferences.reduceMotion, viewModel::setReduceMotion, "reduce_motion_switch")
                    Spacer(modifier = Modifier.height(6.dp))
                    Text("Política de conflictos por defecto", style = MaterialTheme.typography.titleMedium, color = p.textPrimary)
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        ConflictPolicy.entries.forEach { pol ->
                            TextButton(onClick = { viewModel.setDefaultConflictPolicy(pol) }) {
                                Text(
                                    text = if (state.preferences.defaultConflictPolicy == pol) "[${pol.label.take(7)}]" else pol.label.take(7),
                                    color = if (state.preferences.defaultConflictPolicy == pol) p.primary else p.textSecondary,
                                )
                            }
                        }
                    }
                }
            }

            item(key = "storage_cache") {
                val breakdown = state.storageBreakdown
                val lastCleanupText = remember(state.preferences.lastCacheCleanupEpochMs) {
                    val ts = state.preferences.lastCacheCleanupEpochMs
                    if (ts <= 0L) {
                        "Nunca ejecutada"
                    } else {
                        SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(ts))
                    }
                }
                KiwaPanel {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Almacenamiento y caché",
                            style = MaterialTheme.typography.titleLarge,
                            color = p.textPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = viewModel::refreshStorageBreakdown,
                            modifier = Modifier.testTag("settings_refresh_cache_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = "Actualizar uso de caché",
                                tint = p.primary,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        if (breakdown == null) {
                            Text("Calculando tamaños reales…", style = MaterialTheme.typography.bodySmall, color = p.textMuted)
                        } else {
                            KiwaKeyValueRow(
                                "Caché temporal de la app",
                                "${FormatUtils.formatBytes(breakdown.appTempBytes)} (${breakdown.appTempFileCount} arch.)",
                                monoValue = true,
                            )
                            Spacer(modifier = Modifier.height(5.dp))
                            KiwaKeyValueRow(
                                "Temporales de «Abrir»",
                                "${FormatUtils.formatBytes(breakdown.openPreviewBytes)} (${breakdown.openPreviewFileCount} arch.)",
                                monoValue = true,
                            )
                            Spacer(modifier = Modifier.height(5.dp))
                            val vfsLabel = when {
                                !breakdown.vfsPresent -> "No presente (0 B)"
                                !breakdown.vfsMeasured -> "No legible"
                                else -> "${FormatUtils.formatBytes(breakdown.vfsCacheBytes)} (${breakdown.vfsCacheFileCount} arch.)"
                            }
                            KiwaKeyValueRow("Caché VFS (servidores LAN)", vfsLabel, monoValue = true)
                            if (breakdown.updatesBytes > 0L) {
                                Spacer(modifier = Modifier.height(5.dp))
                                KiwaKeyValueRow(
                                    "Actualizaciones APK",
                                    "${FormatUtils.formatBytes(breakdown.updatesBytes)} (${breakdown.updatesFileCount} arch.)",
                                    monoValue = true,
                                )
                            }
                            Spacer(modifier = Modifier.height(5.dp))
                            KiwaKeyValueRow(
                                "Archivos protegidos en uso",
                                "${breakdown.protectedCount}",
                                monoValue = true,
                            )
                            Spacer(modifier = Modifier.height(5.dp))
                            KiwaKeyValueRow("Última limpieza", lastCleanupText, monoValue = true)
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "• Las descargas permanentes del usuario (carpetas SAF) están fuera de la caché y nunca se borran automáticamente.\n" +
                            "• La caché VFS de los servidores HTTP/WebDAV/DLNA se regula por servidor según su perfil (256 MB o 512 MB), independiente de este límite global.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        "Límite global de temporales (app + «Abrir»)",
                        style = MaterialTheme.typography.titleMedium,
                        color = p.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    KiwaSegmentedControl(
                        options = cacheLimitOptions,
                        selected = state.preferences.tempCacheLimitMb,
                        onSelect = viewModel::setTempCacheLimitMb,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    SettingSwitch(
                        title = "Limpieza automática (cada 24 h)",
                        subtitle = "Elimina temporales inactivos mayores a 24 h o que superen el límite. Respeta descargas y visores activos.",
                        checked = state.preferences.autoCacheCleanupEnabled,
                        onCheckedChange = viewModel::setAutoCacheCleanupEnabled,
                        testTag = "settings_auto_cache_cleanup_switch",
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    KiwaTactileButton(
                        label = "Limpiar ahora",
                        onClick = { viewModel.cleanTemporaryCachesNow(wipeAllInactive = true) },
                        modifier = Modifier.fillMaxWidth(),
                        icon = Icons.Outlined.CleaningServices,
                        enabled = !state.isVaultBusy,
                        primary = false,
                        testTag = "settings_clean_cache_now_button",
                    )
                }
            }

            item(key = "security") {
                KiwaPanel {
                    Text("Seguridad y bóveda cifrada", style = MaterialTheme.typography.titleLarge, color = p.textPrimary)
                    Spacer(modifier = Modifier.height(8.dp))
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        val vaultDesc = when (val v = state.vaultState) {
                            is VaultState.Unlocked -> {
                                val enc = when (v.configEncryptionStatus) {
                                    ConfigEncryptionStatus.EMPTY -> "vacío"
                                    ConfigEncryptionStatus.ENCRYPTED_BY_RCLONE -> "cifrado por rclone"
                                    ConfigEncryptionStatus.PLAINTEXT_WARNING -> "TEXTO PLANO"
                                    ConfigEncryptionStatus.UNSUPPORTED_ENCRYPTED -> "CIFRADO NO COMPATIBLE"
                                }
                                "OK (${if (v.hardwareBacked) "hardware" else "software"}) · rclone.conf: $enc"
                            }
                            is VaultState.Corrupted -> "Dañada: ${v.message}"
                            is VaultState.Error -> "Error: ${v.message}"
                            VaultState.Uninitialized -> "Pendiente de inicialización"
                        }
                        KiwaKeyValueRow("Bóveda", vaultDesc)
                        Spacer(modifier = Modifier.height(6.dp))
                        KiwaKeyValueRow("Sanitización de logs", "Activa (tokens, pass, URIs, query)")
                        Spacer(modifier = Modifier.height(6.dp))
                        KiwaKeyValueRow("Auto-backup Android", "Desactivado (allowBackup=false)")
                    }
                    state.statusNotice?.let { notice ->
                        Spacer(modifier = Modifier.height(8.dp))
                        KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = notice,
                                style = MaterialTheme.typography.bodySmall,
                                color = p.accentAqua,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        KiwaTactileButton(
                            label = "Verificar",
                            onClick = viewModel::initializeOrVerifyVault,
                            modifier = Modifier.weight(1f),
                            icon = Icons.Outlined.Lock,
                            enabled = !state.isVaultBusy,
                            primary = true,
                            testTag = "settings_verify_vault_button",
                        )
                        KiwaTactileButton(
                            label = "Limpiar temp",
                            onClick = viewModel::wipeInactiveTempFiles,
                            modifier = Modifier.weight(1f),
                            icon = Icons.Outlined.CleaningServices,
                            enabled = !state.isVaultBusy,
                            primary = false,
                            testTag = "settings_wipe_temp_button",
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        "Configuración oficial de rclone (rclone.conf)",
                        style = MaterialTheme.typography.titleMedium,
                        color = p.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        "Compatible con rclone de escritorio (texto plano o cifrado nativo RCLONE_ENCRYPT_V0). Al importar se protege dentro de la bóveda.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    KiwaTactileButton(
                        label = "Importar configuración de rclone",
                        onClick = { rcloneImportLauncher.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth(),
                        icon = Icons.Outlined.FileDownload,
                        enabled = !state.isVaultBusy,
                        primary = true,
                        testTag = "settings_import_rclone_conf_button",
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    KiwaTactileButton(
                        label = "Exportar configuración de rclone",
                        onClick = { rcloneExportLauncher.launch("rclone.conf") },
                        modifier = Modifier.fillMaxWidth(),
                        icon = Icons.Outlined.FileUpload,
                        enabled = !state.isVaultBusy &&
                            (state.vaultState as? VaultState.Unlocked)?.configEncryptionStatus != ConfigEncryptionStatus.EMPTY,
                        primary = false,
                        testTag = "settings_export_rclone_conf_button",
                    )
                    if ((state.vaultState as? VaultState.Unlocked)?.hasPreviousBackup == true) {
                        Spacer(modifier = Modifier.height(6.dp))
                        TextButton(
                            onClick = { confirmRestorePrevious = true },
                            enabled = !state.isVaultBusy,
                            modifier = Modifier.testTag("settings_restore_prev_config_button"),
                        ) {
                            Text("Restaurar configuración anterior", color = p.accentAqua)
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        "Respaldo cifrado de KiwaSync",
                        style = MaterialTheme.typography.titleMedium,
                        color = p.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        "Formato propio (.enc, PBKDF2 310k + AES-256-GCM). No es legible por rclone de escritorio.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        KiwaTactileButton(
                            label = "Exportar .enc",
                            onClick = { vaultExportLauncher.launch("kiwasync-vault.enc") },
                            modifier = Modifier.weight(1f),
                            icon = Icons.Outlined.FileUpload,
                            enabled = !state.isVaultBusy,
                            primary = false,
                            testTag = "settings_export_vault_button",
                        )
                        KiwaTactileButton(
                            label = "Importar .enc",
                            onClick = { vaultImportLauncher.launch(arrayOf("*/*")) },
                            modifier = Modifier.weight(1f),
                            icon = Icons.Outlined.FileDownload,
                            enabled = !state.isVaultBusy,
                            primary = false,
                            testTag = "settings_import_vault_button",
                        )
                    }
                    if (state.vaultState is VaultState.Corrupted) {
                        Spacer(modifier = Modifier.height(8.dp))
                        KiwaTactileButton("Restablecer bóveda dañada", onClick = { confirmResetVault = true }, primary = false, modifier = Modifier.fillMaxWidth())
                    }
                }
            }

            item(key = "updates") {
                val activeRclone = (state.engineStatus as? EngineStatus.Ready)?.rcloneVersion ?: "No enlazado (objetivo ${BuildConfig.PINNED_RCLONE_VERSION})"
                KiwaPanel {
                    Text("Actualizaciones (GitHub Releases)", style = MaterialTheme.typography.titleLarge, color = p.textPrimary)
                    Spacer(modifier = Modifier.height(8.dp))
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        KiwaKeyValueRow("KiwaSync instalada", "v${BuildConfig.VERSION_NAME}", monoValue = true)
                        Spacer(modifier = Modifier.height(6.dp))
                        KiwaKeyValueRow("rclone activo", activeRclone, monoValue = true)
                        Spacer(modifier = Modifier.height(6.dp))
                        KiwaKeyValueRow("Repositorio", BuildConfig.GITHUB_REPO, monoValue = true)
                        Spacer(modifier = Modifier.height(6.dp))
                        when (val u = state.updateStatus) {
                            UpdateStatus.Idle -> KiwaStatusBadge("Sin comprobar", StatusTone.NEUTRAL)
                            UpdateStatus.Checking -> KiwaStatusBadge("Consultando GitHub…", StatusTone.INFO)
                            is UpdateStatus.UpToDate -> KiwaStatusBadge("Actualizada (${u.currentVersion})", StatusTone.SUCCESS)
                            is UpdateStatus.Available -> KiwaStatusBadge("Disponible: ${u.latestVersion}", StatusTone.WARNING)
                            is UpdateStatus.Downloading -> KiwaStatusBadge("Descargando ${u.progressPercent}%", StatusTone.INFO)
                            is UpdateStatus.ReadyToInstall -> KiwaStatusBadge("Lista para instalar ${u.version}", StatusTone.SUCCESS)
                            is UpdateStatus.Error -> Text(u.message, style = MaterialTheme.typography.bodySmall, color = p.statusDanger)
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    when (val u = state.updateStatus) {
                        is UpdateStatus.Available -> KiwaTactileButton(
                            label = "Descargar ${u.latestVersion}",
                            icon = Icons.Outlined.Download,
                            onClick = { viewModel.downloadAndInstallUpdate(u) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        is UpdateStatus.ReadyToInstall -> KiwaTactileButton(
                            label = "Instalar ${u.version} (instalador Android)",
                            icon = Icons.Outlined.Download,
                            onClick = { viewModel.installReadyUpdate(u) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        else -> KiwaTactileButton(
                            label = "Buscar actualizaciones",
                            icon = Icons.Outlined.Refresh,
                            onClick = viewModel::checkUpdates,
                            primary = false,
                            testTag = "check_updates_button",
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            item(key = "logs") {
                KiwaPanel {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Diagnósticos sanitizados", style = MaterialTheme.typography.titleLarge, color = p.textPrimary)
                        TextButton(onClick = viewModel::clearLogs) { Text("Limpiar") }
                    }
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        if (state.recentLogs.isEmpty()) {
                            Text("Sin eventos registrados.", style = MaterialTheme.typography.bodySmall, color = p.textMuted)
                        } else {
                            state.recentLogs.take(15).forEach { log ->
                                Text(
                                    text = "[${log.level}/${log.tag}] ${log.sanitizedMessage}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = when (log.level) {
                                        "ERROR" -> p.statusDanger
                                        "WARN" -> p.statusWarning
                                        else -> p.textSecondary
                                    },
                                )
                                Spacer(modifier = Modifier.height(3.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    state.rcloneImportPrompt?.let { prompt ->
        when (prompt) {
            is RcloneImportPrompt.NeedsPassword -> {
                PassphraseDialog(
                    title = "Descifrar rclone.conf",
                    subtitle = prompt.message,
                    label = "Contraseña de rclone.conf",
                    minLength = 1,
                    onConfirm = { pass ->
                        viewModel.confirmImportRcloneConfig(context, prompt.uri, pass.toCharArray())
                    },
                    onDismiss = viewModel::dismissRcloneImportPrompt,
                )
            }
            is RcloneImportPrompt.ConfirmPlaintext -> {
                val remotesPreview = prompt.remotes.joinToString("\n") { "• ${it.name} (${it.type})" }
                AlertDialog(
                    onDismissRequest = viewModel::dismissRcloneImportPrompt,
                    title = { Text("Importar rclone.conf (${prompt.remotes.size})") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "El archivo fue validado correctamente. Se detectaron estos remotos:",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(remotesPreview, style = MaterialTheme.typography.bodySmall, color = p.accentAqua)
                            Text(
                                if (prompt.hasExistingConfig) {
                                    "Se guardará cifrado dentro de la bóveda privada y se creará una copia recuperable de tu configuración anterior."
                                } else {
                                    "Se guardará cifrado dentro de la bóveda privada de KiwaSync."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = p.textSecondary,
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            viewModel.confirmImportRcloneConfig(context, prompt.uri, null)
                        }) { Text("Importar") }
                    },
                    dismissButton = {
                        TextButton(onClick = viewModel::dismissRcloneImportPrompt) { Text("Cancelar") }
                    },
                )
            }
        }
    }

    pendingRcloneExportUri?.let { uri ->
        ExportRcloneConfigDialog(
            onExportEncrypted = { pass ->
                viewModel.exportRcloneConfigToSaf(context, uri, pass.toCharArray(), allowPlaintext = false)
                pendingRcloneExportUri = null
            },
            onExportPlaintext = {
                viewModel.exportRcloneConfigToSaf(context, uri, null, allowPlaintext = true)
                pendingRcloneExportUri = null
            },
            onDismiss = { pendingRcloneExportUri = null },
        )
    }

    pendingVaultExportUri?.let { uri ->
        PassphraseDialog(
            title = "Exportar respaldo KiwaSync (.enc)",
            subtitle = "Formato propio cifrado con PBKDF2WithHmacSHA256 (310,000 iteraciones) + AES-256-GCM.",
            onConfirm = { pass ->
                viewModel.exportVaultBackup(context, uri, pass.toCharArray())
                pendingVaultExportUri = null
            },
            onDismiss = { pendingVaultExportUri = null },
        )
    }

    pendingVaultImportUri?.let { uri ->
        PassphraseDialog(
            title = "Importar respaldo KiwaSync (.enc)",
            subtitle = "Introduce la frase de paso usada al exportar este respaldo propio de KiwaSync.",
            onConfirm = { pass ->
                viewModel.importVaultBackup(context, uri, pass.toCharArray())
                pendingVaultImportUri = null
            },
            onDismiss = { pendingVaultImportUri = null },
        )
    }

    if (confirmRestorePrevious) {
        AlertDialog(
            onDismissRequest = { confirmRestorePrevious = false },
            title = { Text("Restaurar configuración anterior") },
            text = { Text("Se restaurará el archivo rclone.conf guardado antes de la última importación y se recargará el motor.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.restorePreviousRcloneConfig()
                    confirmRestorePrevious = false
                }) { Text("Restaurar") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRestorePrevious = false }) { Text("Cancelar") }
            },
        )
    }

    if (confirmResetVault) {
        AlertDialog(
            onDismissRequest = { confirmResetVault = false },
            title = { Text("Restablecer bóveda") },
            text = { Text("Esto eliminará la clave local y rclone.conf privado para poder empezar de cero o importar un respaldo cifrado.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.resetCorruptedVault()
                    confirmResetVault = false
                }) { Text("Restablecer", color = p.statusDanger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmResetVault = false }) { Text("Cancelar") }
            },
        )
    }
}

@Composable
private fun SettingSwitch(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String? = null,
) {
    val p = KiwaTheme.palette
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = p.textPrimary)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = p.textSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = if (testTag != null) Modifier.testTag(testTag) else Modifier,
            colors = SwitchDefaults.colors(
                checkedThumbColor = p.onPrimary,
                checkedTrackColor = p.primary,
                uncheckedThumbColor = p.textSecondary,
                uncheckedTrackColor = p.recessedBg,
                uncheckedBorderColor = p.borderBevel,
            ),
        )
    }
}

@Composable
private fun ExportRcloneConfigDialog(
    onExportEncrypted: (String) -> Unit,
    onExportPlaintext: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = KiwaTheme.palette
    var encryptWithPassword by remember { mutableStateOf(true) }
    var password by remember { mutableStateOf("") }
    var confirmPlaintextRisk by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Exportar configuración de rclone") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Genera un archivo rclone.conf oficial compatible con rclone de escritorio. No incluye claves internas de Android Keystore ni de KiwaSync.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Cifrar con contraseña (recomendado)", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = encryptWithPassword,
                        onCheckedChange = {
                            encryptWithPassword = it
                            confirmPlaintextRisk = false
                        },
                    )
                }
                if (encryptWithPassword) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Contraseña rclone (RCLONE_ENCRYPT_V0)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(
                        "ADVERTENCIA: exportar sin cifrar expone tokens OAuth, contraseñas y client secrets en texto plano.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.statusDanger,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Entiendo el riesgo", style = MaterialTheme.typography.bodySmall)
                        Switch(checked = confirmPlaintextRisk, onCheckedChange = { confirmPlaintextRisk = it })
                    }
                }
            }
        },
        confirmButton = {
            val enabled = if (encryptWithPassword) password.isNotBlank() else confirmPlaintextRisk
            TextButton(
                onClick = {
                    if (encryptWithPassword) {
                        onExportEncrypted(password)
                        password = ""
                    } else {
                        onExportPlaintext()
                    }
                },
                enabled = enabled,
            ) {
                Text(if (encryptWithPassword) "Exportar cifrado" else "Exportar sin cifrar")
            }
        },
        dismissButton = {
            TextButton(onClick = {
                password = ""
                onDismiss()
            }) { Text("Cancelar") }
        },
    )
}

@Composable
private fun PassphraseDialog(
    title: String,
    subtitle: String,
    label: String = "Frase de paso (mín. 8 caracteres)",
    minLength: Int = 8,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var pass by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = {
            pass = ""
            onDismiss()
        },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it },
                    label = { Text(label) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val value = pass
                    pass = ""
                    onConfirm(value)
                },
                enabled = pass.length >= minLength && pass.isNotBlank(),
            ) {
                Text("Confirmar")
            }
        },
        dismissButton = {
            TextButton(onClick = {
                pass = ""
                onDismiss()
            }) { Text("Cancelar") }
        },
    )
}
