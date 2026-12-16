package com.example.core.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

enum class ThemeMode(val storageValue: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun fromStorage(value: String?): ThemeMode =
            entries.firstOrNull { it.storageValue == value } ?: SYSTEM
    }
}

@Immutable
data class KiwaPalette(
    val isDark: Boolean,
    val canvasTop: Color,
    val canvasBottom: Color,
    val surfaceBase: Color,
    val surfaceRaisedTop: Color,
    val surfaceRaisedBottom: Color,
    val surfaceGlassOverlay: Color,
    val recessedBg: Color,
    val recessedBorderTop: Color,
    val recessedBorderBottom: Color,
    val borderSpecularTop: Color,
    val borderBevel: Color,
    val primary: Color,
    val primaryTop: Color,
    val primaryBottom: Color,
    val onPrimary: Color,
    val accentAqua: Color,
    val accentAquaSoft: Color,
    val statusSuccess: Color,
    val statusSuccessSoft: Color,
    val statusWarning: Color,
    val statusWarningSoft: Color,
    val statusDanger: Color,
    val statusDangerSoft: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val navBarTop: Color,
    val navBarBottom: Color,
)

val KiwaDarkPalette = KiwaPalette(
    isDark = true,
    canvasTop = Color(0xFF141A23),
    canvasBottom = Color(0xFF0E131A),
    surfaceBase = Color(0xFF1A222E),
    surfaceRaisedTop = Color(0xFF273344),
    surfaceRaisedBottom = Color(0xFF1B2430),
    surfaceGlassOverlay = Color(0x14FFFFFF),
    recessedBg = Color(0xFF0E131A),
    recessedBorderTop = Color(0xFF070A0E),
    recessedBorderBottom = Color(0xFF2B3748),
    borderSpecularTop = Color(0xFF3A4A60),
    borderBevel = Color(0xFF0B1016),
    primary = Color(0xFF3E9EFF),
    primaryTop = Color(0xFF5AB0FF),
    primaryBottom = Color(0xFF1E78DC),
    onPrimary = Color(0xFFF6FAFF),
    accentAqua = Color(0xFF33D6C4),
    accentAquaSoft = Color(0xFF16353A),
    statusSuccess = Color(0xFF38C97E),
    statusSuccessSoft = Color(0xFF143528),
    statusWarning = Color(0xFFF3A72A),
    statusWarningSoft = Color(0xFF3A2A12),
    statusDanger = Color(0xFFF06060),
    statusDangerSoft = Color(0xFF3B1A1D),
    textPrimary = Color(0xFFEDF3F8),
    textSecondary = Color(0xFFA0B1C5),
    textMuted = Color(0xFF6F8197),
    navBarTop = Color(0xFF1E2734),
    navBarBottom = Color(0xFF131922),
)

val KiwaLightPalette = KiwaPalette(
    isDark = false,
    canvasTop = Color(0xFFE7EDF4),
    canvasBottom = Color(0xFFDCE4EE),
    surfaceBase = Color(0xFFEEF3F8),
    surfaceRaisedTop = Color(0xFFFAFBFD),
    surfaceRaisedBottom = Color(0xFFE6ECF4),
    surfaceGlassOverlay = Color(0x55FFFFFF),
    recessedBg = Color(0xFFD6E0EB),
    recessedBorderTop = Color(0xFFB5C3D4),
    recessedBorderBottom = Color(0xFFF8FBFF),
    borderSpecularTop = Color(0xFFFFFFFF),
    borderBevel = Color(0xFFB9C6D6),
    primary = Color(0xFF0E6FD4),
    primaryTop = Color(0xFF2886E8),
    primaryBottom = Color(0xFF0855AA),
    onPrimary = Color(0xFFFFFFFF),
    accentAqua = Color(0xFF0A8E83),
    accentAquaSoft = Color(0xFFD3EFEC),
    statusSuccess = Color(0xFF168A51),
    statusSuccessSoft = Color(0xFFD7F0E2),
    statusWarning = Color(0xFFBC7109),
    statusWarningSoft = Color(0xFFF8E8CF),
    statusDanger = Color(0xFFC83737),
    statusDangerSoft = Color(0xFFF8DADA),
    textPrimary = Color(0xFF16212C),
    textSecondary = Color(0xFF475769),
    textMuted = Color(0xFF6D7E91),
    navBarTop = Color(0xFFF6F9FC),
    navBarBottom = Color(0xFFE2E9F2),
)

val LocalKiwaPalette = staticCompositionLocalOf { KiwaLightPalette }
