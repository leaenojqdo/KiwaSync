package com.example.feature.status

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.MainUiState
import com.example.R
import com.example.core.security.VaultState
import com.example.core.ui.components.KiwaKeyValueRow
import com.example.core.ui.components.KiwaPanel
import com.example.core.ui.components.KiwaRecessedWell
import com.example.core.ui.components.KiwaStatusBadge
import com.example.core.ui.components.KiwaTactileButton
import com.example.core.ui.components.StatusTone
import com.example.core.ui.theme.KiwaMonoFont
import com.example.core.ui.theme.KiwaTheme
import com.example.engine.EngineStatus

@Composable
fun StatusScreen(
    state: MainUiState,
    onInitializeVault: () -> Unit,
    onWipeTemp: () -> Unit,
    onProbeEngine: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = KiwaTheme.palette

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
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.kiwasync_icon_fg_1797328364934),
                            contentDescription = "Emblema de KiwaSync",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(52.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .border(
                                    1.dp,
                                    Brush.verticalGradient(listOf(p.borderSpecularTop, p.borderBevel)),
                                    RoundedCornerShape(12.dp),
                                ),
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "KiwaSync",
                                style = MaterialTheme.typography.headlineMedium,
                                color = p.textPrimary,
                            )
                            Text(
                                text = "Base nativa · Etapa 1",
                                style = MaterialTheme.typography.bodyMedium,
                                color = p.textSecondary,
                            )
                        }
                        KiwaStatusBadge(
                            label = if (state.vaultState is VaultState.Unlocked) "Bóveda lista" else "Sin inicializar",
                            tone = if (state.vaultState is VaultState.Unlocked) StatusTone.SUCCESS else StatusTone.WARNING,
                        )
                    }

                    state.statusNotice?.let { notice ->
                        Spacer(modifier = Modifier.height(12.dp))
                        KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = notice,
                                style = MaterialTheme.typography.bodySmall,
                                color = p.accentAqua,
                            )
                        }
                    }
                }
            }

            item(key = "engine") {
                val (badgeText, badgeTone) = when (state.engineStatus) {
                    is EngineStatus.Ready -> "rclone activo" to StatusTone.SUCCESS
                    is EngineStatus.NotBundled -> "AAR pendiente (Etapa 2)" to StatusTone.WARNING
                    EngineStatus.Initializing -> "Inicializando…" to StatusTone.INFO
                    EngineStatus.Uninitialized -> "Listo para iniciar" to StatusTone.INFO
                    is EngineStatus.Error -> "Error de motor" to StatusTone.DANGER
                }

                KiwaPanel {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Motor rclone oficial",
                            style = MaterialTheme.typography.titleLarge,
                            color = p.textPrimary,
                        )
                        KiwaStatusBadge(label = badgeText, tone = badgeTone)
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        when (val eng = state.engineStatus) {
                            is EngineStatus.NotBundled -> {
                                KiwaKeyValueRow("Integración", "librclone / gomobile (JNI)", monoValue = true)
                                Spacer(modifier = Modifier.height(6.dp))
                                KiwaKeyValueRow("Artefacto esperado", eng.expectedArtifact, monoValue = true)
                                Spacer(modifier = Modifier.height(6.dp))
                                KiwaKeyValueRow("Puente Java/Go", eng.expectedBridgeClass, monoValue = true)
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "La aplicación no simula operaciones en la nube: las funciones de remotos y transferencias se conectarán en la Etapa 2 al enlazar librclone.aar compilado con CGO_ENABLED=1.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = p.textSecondary,
                                )
                            }
                            is EngineStatus.Ready -> {
                                KiwaKeyValueRow("Versión RPC", eng.rcloneVersion, monoValue = true)
                            }
                            is EngineStatus.Error -> {
                                Text(
                                    text = eng.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = p.statusDanger,
                                )
                            }
                            else -> {
                                Text(
                                    text = "Puente JNI detectado y listo para inicializar.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = p.textSecondary,
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    KiwaTactileButton(
                        label = "Comprobar disponibilidad del motor",
                        icon = Icons.Outlined.Refresh,
                        onClick = onProbeEngine,
                        primary = false,
                        enabled = !state.isVaultBusy,
                        testTag = "probe_engine_button",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            item(key = "vault") {
                KiwaPanel {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Outlined.Shield,
                                contentDescription = null,
                                tint = p.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Bóveda de configuración",
                                style = MaterialTheme.typography.titleLarge,
                                color = p.textPrimary,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        when (val vault = state.vaultState) {
                            VaultState.Uninitialized -> {
                                Text(
                                    text = "Sin inicializar. Al inicializar se generará una clave maestra aleatoria sellada con AndroidKeyStore (AES-256-GCM) dentro de almacenamiento privado.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = p.textSecondary,
                                )
                            }
                            is VaultState.Unlocked -> {
                                KiwaKeyValueRow("Cifrado", vault.cipherProvider, monoValue = true)
                                Spacer(modifier = Modifier.height(6.dp))
                                KiwaKeyValueRow(
                                    "Archivo rclone.conf",
                                    if (vault.configExists) "Privado (${vault.configSizeBytes} B)" else "Pendiente",
                                    monoValue = true,
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                KiwaKeyValueRow("Archivos temporales", "${vault.tempFileCount}", monoValue = true)
                            }
                            is VaultState.Error -> {
                                Text(
                                    text = vault.message,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = p.statusDanger,
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        KiwaTactileButton(
                            label = if (state.vaultState is VaultState.Unlocked) "Verificar bóveda" else "Inicializar bóveda",
                            icon = Icons.Outlined.Lock,
                            onClick = onInitializeVault,
                            primary = true,
                            enabled = !state.isVaultBusy,
                            testTag = "initialize_vault_button",
                            modifier = Modifier.weight(1f),
                        )
                        KiwaTactileButton(
                            label = "Limpiar temp",
                            icon = Icons.Outlined.CleaningServices,
                            onClick = onWipeTemp,
                            primary = false,
                            enabled = !state.isVaultBusy,
                            testTag = "wipe_temp_button",
                            modifier = Modifier.weight(0.85f),
                        )
                    }
                }
            }

            state.diagnostics?.let { diag ->
                item(key = "hardware") {
                    KiwaPanel {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Outlined.Memory,
                                    contentDescription = null,
                                    tint = p.accentAqua,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Telemetría del dispositivo",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = p.textPrimary,
                                )
                            }
                            KiwaStatusBadge(
                                label = if (diag.arm64Ready) "ARM64" else diag.primaryAbi,
                                tone = if (diag.arm64Ready) StatusTone.INFO else StatusTone.NEUTRAL,
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                            KiwaKeyValueRow("Dispositivo", diag.deviceLabel)
                            Spacer(modifier = Modifier.height(6.dp))
                            KiwaKeyValueRow("Sistema", diag.androidVersionLabel, monoValue = true)
                            Spacer(modifier = Modifier.height(6.dp))
                            KiwaKeyValueRow("ABIs soportadas", diag.supportedAbis, monoValue = true)
                            Spacer(modifier = Modifier.height(6.dp))
                            KiwaKeyValueRow(
                                "RAM disponible",
                                "${diag.availableRamMb} MB / ${diag.totalRamMb} MB",
                                monoValue = true,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            KiwaKeyValueRow(
                                "Espacio privado libre",
                                "${diag.privateStorageFreeMb} MB",
                                monoValue = true,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            KiwaKeyValueRow(
                                "Concurrencia configurada",
                                "${state.preferences.maxConcurrentTransfers} transferencias",
                                monoValue = true,
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        KiwaTactileButton(
                            label = "Ajustes de tema y rendimiento",
                            icon = Icons.Outlined.Tune,
                            onClick = onOpenSettings,
                            primary = false,
                            testTag = "open_settings_shortcut_button",
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}
