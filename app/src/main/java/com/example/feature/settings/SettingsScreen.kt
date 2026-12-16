package com.example.feature.settings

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
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.MainUiState
import com.example.core.security.VaultState
import com.example.core.ui.components.KiwaKeyValueRow
import com.example.core.ui.components.KiwaPanel
import com.example.core.ui.components.KiwaRecessedWell
import com.example.core.ui.components.KiwaSegmentedControl
import com.example.core.ui.components.KiwaTactileButton
import com.example.core.ui.components.SegmentedOption
import com.example.core.ui.theme.KiwaTheme
import com.example.core.ui.theme.ThemeMode

@Composable
fun SettingsScreen(
    state: MainUiState,
    onSelectTheme: (ThemeMode) -> Unit,
    onToggleReduceMotion: (Boolean) -> Unit,
    onSelectConcurrency: (Int) -> Unit,
    onVerifyVault: () -> Unit,
    onWipeTemp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = KiwaTheme.palette

    val themeOptions = listOf(
        SegmentedOption(ThemeMode.SYSTEM, "Sistema", "theme_option_system"),
        SegmentedOption(ThemeMode.LIGHT, "Claro", "theme_option_light"),
        SegmentedOption(ThemeMode.DARK, "Oscuro", "theme_option_dark"),
    )

    val concurrencyOptions = (1..4).map { count ->
        SegmentedOption(count, "$count", "concurrency_option_$count")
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
                    Text(
                        text = "Apariencia visual",
                        style = MaterialTheme.typography.titleLarge,
                        color = p.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Temas propios claro y oscuro calibrados para lectura prolongada sin colores dinámicos del sistema.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    KiwaSegmentedControl(
                        options = themeOptions,
                        selected = state.preferences.themeMode,
                        onSelect = onSelectTheme,
                    )
                }
            }

            item(key = "performance") {
                KiwaPanel {
                    Text(
                        text = "Rendimiento y memoria",
                        style = MaterialTheme.typography.titleLarge,
                        color = p.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Reducir transiciones",
                                style = MaterialTheme.typography.titleMedium,
                                color = p.textPrimary,
                            )
                            Text(
                                text = "Desactiva transiciones animadas entre pantallas en dispositivos modestos.",
                                style = MaterialTheme.typography.bodySmall,
                                color = p.textSecondary,
                            )
                        }
                        Switch(
                            checked = state.preferences.reduceMotion,
                            onCheckedChange = onToggleReduceMotion,
                            modifier = Modifier.testTag("reduce_motion_switch"),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = p.onPrimary,
                                checkedTrackColor = p.primary,
                                uncheckedThumbColor = p.textSecondary,
                                uncheckedTrackColor = p.recessedBg,
                                uncheckedBorderColor = p.borderBevel,
                            ),
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Transferencias simultáneas por defecto",
                        style = MaterialTheme.typography.titleMedium,
                        color = p.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Recomendado 2 en teléfonos con 3–4 GB de RAM.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    KiwaSegmentedControl(
                        options = concurrencyOptions,
                        selected = state.preferences.maxConcurrentTransfers,
                        onSelect = onSelectConcurrency,
                    )
                }
            }

            item(key = "security") {
                KiwaPanel {
                    Text(
                        text = "Seguridad de credenciales",
                        style = MaterialTheme.typography.titleLarge,
                        color = p.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        val vaultDesc = when (val v = state.vaultState) {
                            is VaultState.Unlocked -> "Desbloqueada · ${v.cipherProvider}"
                            is VaultState.Error -> "Error: ${v.message}"
                            VaultState.Uninitialized -> "Pendiente de inicialización"
                        }
                        KiwaKeyValueRow("Bóveda", vaultDesc)
                        Spacer(modifier = Modifier.height(6.dp))
                        KiwaKeyValueRow("Sanitización de logs", "Activa (tokens, contraseñas y URIs)")
                        Spacer(modifier = Modifier.height(6.dp))
                        KiwaKeyValueRow("Respaldo en nube Android", "Desactivado (allowBackup=false)")
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        KiwaTactileButton(
                            label = "Verificar bóveda",
                            icon = Icons.Outlined.Lock,
                            onClick = onVerifyVault,
                            primary = true,
                            enabled = !state.isVaultBusy,
                            testTag = "settings_verify_vault_button",
                            modifier = Modifier.weight(1f),
                        )
                        KiwaTactileButton(
                            label = "Limpiar temp",
                            icon = Icons.Outlined.CleaningServices,
                            onClick = onWipeTemp,
                            primary = false,
                            enabled = !state.isVaultBusy,
                            testTag = "settings_wipe_temp_button",
                            modifier = Modifier.weight(0.9f),
                        )
                    }
                }
            }

            item(key = "about") {
                KiwaPanel {
                    Text(
                        text = "Acerca de KiwaSync",
                        style = MaterialTheme.typography.titleLarge,
                        color = p.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        KiwaKeyValueRow("Aplicación", "KiwaSync v${BuildConfig.VERSION_NAME}", monoValue = true)
                        Spacer(modifier = Modifier.height(6.dp))
                        KiwaKeyValueRow("ID de paquete", BuildConfig.APPLICATION_ID, monoValue = true)
                        Spacer(modifier = Modifier.height(6.dp))
                        KiwaKeyValueRow("Compatibilidad", "Android 11+ (minSdk 30)")
                        Spacer(modifier = Modifier.height(6.dp))
                        KiwaKeyValueRow("Motor", "rclone oficial (Licencia MIT)")
                        Spacer(modifier = Modifier.height(6.dp))
                        KiwaKeyValueRow("Compilación CI", "GitLab CI/CD + NDK")
                    }
                }
            }
        }
    }
}
