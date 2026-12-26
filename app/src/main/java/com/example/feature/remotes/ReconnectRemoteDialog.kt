package com.example.feature.remotes

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.core.ui.components.KiwaRecessedWell
import com.example.core.ui.components.KiwaStatusBadge
import com.example.core.ui.components.KiwaTactileButton
import com.example.core.ui.components.StatusTone
import com.example.core.ui.theme.KiwaTheme

@Composable
fun ReconnectRemoteDialog(
    state: ReconnectUiState,
    onAnswerChange: (String) -> Unit,
    onSubmitAnswer: () -> Unit,
    onOpenOAuth: (String) -> Unit,
    onAutoOAuthOpened: () -> Unit,
    onEditCredentials: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = KiwaTheme.palette

    // Automatically open Custom Tabs once when rclone exposes the real OAuth URL during *oauth-do.
    LaunchedEffect(state.phase, state.oauthUrl, state.oauthAutoOpened) {
        val url = state.oauthUrl
        if (state.phase == ReconnectPhase.WAITING_OAUTH_BROWSER &&
            !url.isNullOrBlank() &&
            !state.oauthAutoOpened
        ) {
            onAutoOAuthOpened()
            onOpenOAuth(url)
        }
    }

    val badgeTone = when (state.phase) {
        ReconnectPhase.COMPLETED -> StatusTone.SUCCESS
        ReconnectPhase.ERROR -> StatusTone.DANGER
        ReconnectPhase.CANCELLED, ReconnectPhase.NOT_APPLICABLE -> StatusTone.WARNING
        ReconnectPhase.WAITING_OAUTH_BROWSER, ReconnectPhase.AUTHENTICATING, ReconnectPhase.VERIFYING -> StatusTone.INFO
        else -> StatusTone.NEUTRAL
    }

    AlertDialog(
        onDismissRequest = {
            if (state.isActive) onCancel() else onDismiss()
        },
        title = {
            Column {
                Text(
                    text = "Reconectar '${state.remoteName}'",
                    style = MaterialTheme.typography.titleLarge,
                    color = p.textPrimary,
                )
                if (state.remoteType.isNotBlank()) {
                    Text(
                        text = "Backend: ${state.remoteType} · rclone config/update",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.textSecondary,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    KiwaStatusBadge(
                        label = state.phase.label,
                        tone = badgeTone,
                    )
                    if (state.phase == ReconnectPhase.STARTING ||
                        state.phase == ReconnectPhase.AUTHENTICATING ||
                        state.phase == ReconnectPhase.VERIFYING
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = p.primary,
                        )
                    }
                }

                KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = state.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = when (state.phase) {
                            ReconnectPhase.COMPLETED -> p.statusSuccess
                            ReconnectPhase.ERROR -> p.statusDanger
                            else -> p.textPrimary
                        },
                        modifier = Modifier.testTag("reconnect_status_message"),
                    )

                    if (state.phase == ReconnectPhase.AUTHENTICATING ||
                        state.phase == ReconnectPhase.WAITING_OAUTH_BROWSER
                    ) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Consultas RC a rclone: ${state.oauthPollAttempts} · servidor OAuth: ${state.oauthServerStatus ?: "sin respuesta"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = p.textSecondary,
                            modifier = Modifier.testTag("reconnect_oauth_diagnostics"),
                        )
                    }

                    state.verificationSummary?.let { summary ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.labelSmall,
                            color = p.textSecondary,
                        )
                    }
                }

                state.oauthUrl?.let { url ->
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "URL completa de autorización (selecciónala y cópiala si no se abre el navegador):",
                            style = MaterialTheme.typography.labelSmall,
                            color = p.textSecondary,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        SelectionContainer {
                            Text(
                                text = url,
                                style = MaterialTheme.typography.bodySmall,
                                color = p.accentAqua,
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        KiwaTactileButton(
                            label = if (state.phase == ReconnectPhase.WAITING_OAUTH_BROWSER) {
                                "Abrir de nuevo en Custom Tabs"
                            } else {
                                "Abrir autorización OAuth"
                            },
                            icon = Icons.Outlined.OpenInBrowser,
                            onClick = { onOpenOAuth(url) },
                            primary = true,
                            testTag = "reconnect_open_oauth_button",
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                if (state.phase == ReconnectPhase.AWAITING_ANSWER && state.pendingOption != null) {
                    Text(
                        text = "Paso interactivo de rclone (${state.pendingOption.name})",
                        style = MaterialTheme.typography.titleSmall,
                        color = p.primary,
                    )
                    RcloneDynamicOptionField(
                        option = state.pendingOption,
                        value = state.pendingAnswer,
                        onValueChange = onAnswerChange,
                        providerName = state.remoteType,
                    )
                }

                if (state.phase == ReconnectPhase.NOT_APPLICABLE) {
                    state.nonOAuthHint?.let { hint ->
                        Text(
                            text = hint,
                            style = MaterialTheme.typography.bodySmall,
                            color = p.textSecondary,
                        )
                    }
                    KiwaTactileButton(
                        label = "Editar credenciales",
                        icon = Icons.Outlined.Edit,
                        onClick = onEditCredentials,
                        primary = true,
                        testTag = "reconnect_edit_credentials_button",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                state.error?.let { err ->
                    KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = p.statusDanger,
                            modifier = Modifier.testTag("reconnect_error_message"),
                        )
                    }
                }

                if (state.configPreserved) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Outlined.Security,
                            contentDescription = null,
                            tint = p.textMuted,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "No se elimina ni recrea el remoto. Las opciones no relacionadas se conservan si cancelas o falla.",
                            style = MaterialTheme.typography.labelSmall,
                            color = p.textMuted,
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (state.phase) {
                ReconnectPhase.AWAITING_ANSWER -> {
                    TextButton(
                        onClick = onSubmitAnswer,
                        modifier = Modifier.testTag("reconnect_continue_button"),
                    ) {
                        Text("Continuar")
                    }
                }
                ReconnectPhase.COMPLETED,
                ReconnectPhase.ERROR,
                ReconnectPhase.CANCELLED,
                ReconnectPhase.NOT_APPLICABLE,
                -> {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("reconnect_close_button"),
                    ) {
                        Text("Cerrar")
                    }
                }
                else -> {}
            }
        },
        dismissButton = {
            if (state.isCancellable) {
                TextButton(
                    onClick = onCancel,
                    modifier = Modifier.testTag("reconnect_cancel_button"),
                ) {
                    Text("Cancelar", color = p.statusDanger)
                }
            }
        },
    )
}
