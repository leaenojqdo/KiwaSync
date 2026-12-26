package com.example.core.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.core.ui.theme.KiwaMonoFont
import com.example.core.ui.theme.KiwaTheme

/**
 * Tactile brushed-surface panel with subtle top specular rim and modest elevation.
 * Uses simple linear gradient and 1dp strokes instead of expensive blurs.
 */
@Composable
fun KiwaPanel(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 12.dp,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val p = KiwaTheme.palette
    val shape = RoundedCornerShape(cornerRadius)
    val surfaceBrush = remember(p.surfaceRaisedTop, p.surfaceRaisedBottom) {
        Brush.verticalGradient(listOf(p.surfaceRaisedTop, p.surfaceRaisedBottom))
    }
    val borderBrush = remember(p.borderSpecularTop, p.borderBevel) {
        Brush.verticalGradient(listOf(p.borderSpecularTop, p.borderBevel))
    }

    Surface(
        modifier = modifier,
        shape = shape,
        color = Color.Transparent,
        shadowElevation = if (p.isDark) 4.dp else 2.dp,
        border = BorderStroke(1.dp, borderBrush),
    ) {
        Column(
            modifier = Modifier
                .background(surfaceBrush)
                .padding(contentPadding),
            content = content,
        )
    }
}

/**
 * Recessed hardware-like trough for paths, technical telemetry, and status readouts.
 */
@Composable
fun KiwaRecessedWell(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 9.dp,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val p = KiwaTheme.palette
    val shape = RoundedCornerShape(cornerRadius)
    val borderBrush = remember(p.recessedBorderTop, p.recessedBorderBottom) {
        Brush.verticalGradient(listOf(p.recessedBorderTop, p.recessedBorderBottom))
    }

    Column(
        modifier = modifier
            .clip(shape)
            .background(p.recessedBg)
            .border(width = 1.dp, brush = borderBrush, shape = shape)
            .padding(contentPadding),
        content = content,
    )
}

/**
 * Tactile button with subtle Aero top sheen, crisp bevel border, and >= 48.dp target.
 */
@Composable
fun KiwaTactileButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    primary: Boolean = true,
    testTag: String? = null,
) {
    val p = KiwaTheme.palette
    val shape = RoundedCornerShape(10.dp)
    val bgBrush = remember(primary, enabled, p) {
        when {
            !enabled -> Brush.verticalGradient(listOf(p.recessedBg, p.recessedBg))
            primary -> Brush.verticalGradient(listOf(p.primaryTop, p.primaryBottom))
            else -> Brush.verticalGradient(listOf(p.surfaceRaisedTop, p.surfaceRaisedBottom))
        }
    }
    val borderBrush = remember(primary, enabled, p) {
        when {
            !enabled -> Brush.verticalGradient(listOf(p.borderBevel, p.borderBevel))
            primary -> Brush.verticalGradient(listOf(p.primaryTop.copy(alpha = 0.9f), p.primaryBottom))
            else -> Brush.verticalGradient(listOf(p.borderSpecularTop, p.borderBevel))
        }
    }
    val contentColor = when {
        !enabled -> p.textMuted
        primary -> p.onPrimary
        else -> p.textPrimary
    }

    Row(
        modifier = modifier
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(bgBrush)
            .border(1.dp, borderBrush, shape)
            .drawBehind {
                if (enabled) {
                    // Crisp 1px inner top highlight for subtle Frutiger Aero depth
                    drawLine(
                        color = Color.White.copy(alpha = if (primary) 0.28f else if (p.isDark) 0.08f else 0.7f),
                        start = Offset(4f, 2f),
                        end = Offset(size.width - 4f, 2f),
                        strokeWidth = 1.5f,
                    )
                }
            }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = if (primary) Color.White else p.primary),
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

data class SegmentedOption<T>(
    val value: T,
    val label: String,
    val testTag: String,
)

@Composable
fun <T> KiwaSegmentedControl(
    options: List<SegmentedOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = KiwaTheme.palette
    val containerShape = RoundedCornerShape(10.dp)
    val outerBorder = remember(p.recessedBorderTop, p.recessedBorderBottom) {
        Brush.verticalGradient(listOf(p.recessedBorderTop, p.recessedBorderBottom))
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(containerShape)
            .background(p.recessedBg)
            .border(1.dp, outerBorder, containerShape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { option ->
            val isSelected = option.value == selected
            val itemShape = RoundedCornerShape(7.dp)
            val itemBrush = remember(isSelected, p) {
                if (isSelected) {
                    Brush.verticalGradient(listOf(p.surfaceRaisedTop, p.surfaceRaisedBottom))
                } else {
                    Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent))
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 42.dp)
                    .testTag(option.testTag)
                    .clip(itemShape)
                    .background(itemBrush)
                    .then(
                        if (isSelected) {
                            Modifier.border(
                                width = 1.dp,
                                brush = Brush.verticalGradient(listOf(p.borderSpecularTop, p.borderBevel)),
                                shape = itemShape,
                            )
                        } else {
                            Modifier
                        },
                    )
                    .clickable(
                        role = Role.RadioButton,
                        onClick = { onSelect(option.value) },
                    )
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = option.label,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (isSelected) p.primary else p.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

enum class StatusTone { NEUTRAL, INFO, SUCCESS, WARNING, DANGER }

@Composable
fun KiwaStatusBadge(
    label: String,
    tone: StatusTone,
    modifier: Modifier = Modifier,
) {
    val p = KiwaTheme.palette
    val (bg, fg) = when (tone) {
        StatusTone.NEUTRAL -> p.recessedBg to p.textSecondary
        StatusTone.INFO -> p.accentAquaSoft to p.accentAqua
        StatusTone.SUCCESS -> p.statusSuccessSoft to p.statusSuccess
        StatusTone.WARNING -> p.statusWarningSoft to p.statusWarning
        StatusTone.DANGER -> p.statusDangerSoft to p.statusDanger
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(7.dp))
            .background(bg)
            .border(1.dp, fg.copy(alpha = 0.35f), RoundedCornerShape(7.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(fg),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
fun KiwaKeyValueRow(
    key: String,
    value: String,
    modifier: Modifier = Modifier,
    monoValue: Boolean = false,
) {
    val p = KiwaTheme.palette
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = key,
            style = MaterialTheme.typography.bodyMedium,
            color = p.textSecondary,
            modifier = Modifier.weight(0.45f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            style = if (monoValue) {
                MaterialTheme.typography.labelSmall.copy(fontFamily = KiwaMonoFont)
            } else {
                MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
            },
            color = p.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.55f),
        )
    }
}

data class KiwaNavDestination(
    val route: String,
    val label: String,
    val icon: ImageVector,
    val selectedIcon: ImageVector,
    val testTag: String,
)

@Composable
fun KiwaBottomNavBar(
    destinations: List<KiwaNavDestination>,
    currentRoute: String?,
    onNavigate: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = KiwaTheme.palette
    val barBrush = remember(p.navBarTop, p.navBarBottom) {
        Brush.verticalGradient(listOf(p.navBarTop, p.navBarBottom))
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(barBrush)
            .drawBehind {
                drawLine(
                    color = p.borderSpecularTop,
                    start = Offset(0f, 0f),
                    end = Offset(size.width, 0f),
                    strokeWidth = 1.5f,
                )
            }
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            destinations.forEach { dest ->
                val selected = currentRoute == dest.route
                val itemShape = RoundedCornerShape(10.dp)
                val pillBrush = remember(selected, p) {
                    if (selected) {
                        Brush.verticalGradient(listOf(p.surfaceRaisedTop, p.surfaceRaisedBottom))
                    } else {
                        Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent))
                    }
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp)
                        .testTag(dest.testTag)
                        .clip(itemShape)
                        .background(pillBrush)
                        .then(
                            if (selected) {
                                Modifier.border(
                                    1.dp,
                                    Brush.verticalGradient(listOf(p.borderSpecularTop, p.borderBevel)),
                                    itemShape,
                                )
                            } else {
                                Modifier
                            },
                        )
                        .clickable(
                            role = Role.Tab,
                            onClick = { onNavigate(dest.route) },
                        )
                        .padding(vertical = 6.dp, horizontal = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = if (selected) dest.selectedIcon else dest.icon,
                        contentDescription = dest.label,
                        tint = if (selected) p.primary else p.textMuted,
                        modifier = Modifier.size(21.dp),
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = dest.label,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (selected) p.primary else p.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
