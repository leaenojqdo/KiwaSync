package com.example.feature.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.example.core.ui.components.KiwaPanel
import com.example.core.ui.components.KiwaRecessedWell
import com.example.core.ui.components.KiwaStatusBadge
import com.example.core.ui.components.KiwaTactileButton
import com.example.core.ui.components.StatusTone
import com.example.core.ui.theme.KiwaTheme

@Composable
fun EnginePendingScreen(
    title: String,
    stageLabel: String,
    summary: String,
    plannedCapabilities: List<String>,
    icon: ImageVector,
    onReturnToStatus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = KiwaTheme.palette

    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 640.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            KiwaPanel {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = p.primary,
                    modifier = Modifier.size(32.dp),
                )
                Spacer(modifier = Modifier.height(10.dp))
                KiwaStatusBadge(label = stageLabel, tone = StatusTone.INFO)
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineMedium,
                    color = p.textPrimary,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = p.textSecondary,
                )
                Spacer(modifier = Modifier.height(12.dp))
                KiwaRecessedWell(modifier = Modifier.fillMaxWidth()) {
                    plannedCapabilities.forEachIndexed { idx, line ->
                        if (idx > 0) Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "• $line",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.textPrimary,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
                KiwaTactileButton(
                    label = "Volver a Estado del motor",
                    onClick = onReturnToStatus,
                    primary = false,
                    testTag = "return_to_status_button",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
