package com.example.core.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.unit.dp

private val KiwaShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

@Composable
fun KiwaSyncTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val useDark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val palette = if (useDark) KiwaDarkPalette else KiwaLightPalette
    val materialScheme = if (useDark) {
        darkColorScheme(
            primary = palette.primary,
            onPrimary = palette.onPrimary,
            secondary = palette.accentAqua,
            background = palette.canvasBottom,
            onBackground = palette.textPrimary,
            surface = palette.surfaceBase,
            onSurface = palette.textPrimary,
            surfaceVariant = palette.recessedBg,
            onSurfaceVariant = palette.textSecondary,
            outline = palette.borderBevel,
            error = palette.statusDanger,
        )
    } else {
        lightColorScheme(
            primary = palette.primary,
            onPrimary = palette.onPrimary,
            secondary = palette.accentAqua,
            background = palette.canvasBottom,
            onBackground = palette.textPrimary,
            surface = palette.surfaceBase,
            onSurface = palette.textPrimary,
            surfaceVariant = palette.recessedBg,
            onSurfaceVariant = palette.textSecondary,
            outline = palette.borderBevel,
            error = palette.statusDanger,
        )
    }

    CompositionLocalProvider(LocalKiwaPalette provides palette) {
        MaterialTheme(
            colorScheme = materialScheme,
            typography = KiwaTypography,
            shapes = KiwaShapes,
            content = content,
        )
    }
}

object KiwaTheme {
    val palette: KiwaPalette
        @Composable
        @ReadOnlyComposable
        get() = LocalKiwaPalette.current
}
