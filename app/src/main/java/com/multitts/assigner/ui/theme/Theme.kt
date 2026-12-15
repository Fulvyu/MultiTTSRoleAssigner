package com.multitts.assigner.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.multitts.assigner.data.model.ThemeMode
import com.multitts.assigner.data.model.VoiceTier

@Immutable
data class BentoPalette(
    val isDark: Boolean,
    val canvas: Color,
    val card: Color,
    val nestedTile: Color,
    val border: Color,
    val accent: Color,
    val accentSoft: Color,
    val heroGlow: Color,
    val sky: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val inactive: Color,
    val statusGreen: Color,
    val statusGreenBg: Color,
    val amber: Color,
    val amberSoft: Color,
    val danger: Color,
    val dangerSoft: Color
)

val LightBentoPalette = BentoPalette(
    isDark = false,
    canvas = Color(0xFFF2F5F9),
    card = Color(0xFFFFFFFF),
    nestedTile = Color(0xFFF4F6FA),
    border = Color(0xFFE6ECF2),
    accent = Color(0xFF0A84FF),
    accentSoft = Color(0xFFE6F2FF),
    heroGlow = Color(0xFFD6E9FF),
    sky = Color(0xFF60A5FA),
    textPrimary = Color(0xFF111827),
    textSecondary = Color(0xFF6B7280),
    textMuted = Color(0xFF9CA3AF),
    inactive = Color(0xFFCBD5E1),
    statusGreen = Color(0xFF16A34A),
    statusGreenBg = Color(0xFFDCFCE7),
    amber = Color(0xFFF59E0B),
    amberSoft = Color(0xFFFEF3C7),
    danger = Color(0xFFDC2626),
    dangerSoft = Color(0xFFFEE2E2)
)

val DarkBentoPalette = BentoPalette(
    isDark = true,
    canvas = Color(0xFF0E131B),
    card = Color(0xFF18202C),
    nestedTile = Color(0xFF212B3B),
    border = Color(0xFF2A3648),
    accent = Color(0xFF3B9BFF),
    accentSoft = Color(0xFF162D47),
    heroGlow = Color(0xFF1A3A5C),
    sky = Color(0xFF60A5FA),
    textPrimary = Color(0xFFF1F5F9),
    textSecondary = Color(0xFF94A3B8),
    textMuted = Color(0xFF64748B),
    inactive = Color(0xFF334155),
    statusGreen = Color(0xFF34D399),
    statusGreenBg = Color(0xFF0F2E24),
    amber = Color(0xFFFBBF24),
    amberSoft = Color(0xFF3E2D12),
    danger = Color(0xFFF87171),
    dangerSoft = Color(0xFF3F1D24)
)

val LocalBentoPalette = staticCompositionLocalOf { LightBentoPalette }

private val BentoLightColors = lightColorScheme(
    primary = Color(0xFF0A84FF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE6F2FF),
    onPrimaryContainer = Color(0xFF004C99),
    secondary = Color(0xFF3B82F6),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFEBF4FF),
    onSecondaryContainer = Color(0xFF1E3A8A),
    background = Color(0xFFF2F5F9),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFF4F6FA),
    onSurface = Color(0xFF111827),
    onSurfaceVariant = Color(0xFF6B7280),
    outline = Color(0xFFE6ECF2)
)

private val BentoDarkColors = darkColorScheme(
    primary = Color(0xFF3B9BFF),
    onPrimary = Color(0xFF041E3A),
    primaryContainer = Color(0xFF162D47),
    onPrimaryContainer = Color(0xFFBFDBFE),
    secondary = Color(0xFF60A5FA),
    onSecondary = Color(0xFF082040),
    secondaryContainer = Color(0xFF1E293B),
    onSecondaryContainer = Color(0xFFDBEAFE),
    background = Color(0xFF0E131B),
    surface = Color(0xFF18202C),
    surfaceVariant = Color(0xFF212B3B),
    onSurface = Color(0xFFF1F5F9),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF2A3648)
)

fun tierContainerColor(tier: VoiceTier, isDark: Boolean = false): Color = if (!isDark) {
    when (tier) {
        VoiceTier.S -> Color(0xFFFEF3C7)
        VoiceTier.A -> Color(0xFFD1FAE5)
        VoiceTier.B -> Color(0xFFE6F2FF)
        VoiceTier.C -> Color(0xFFEDF2F7)
        VoiceTier.D -> Color(0xFFF1F5F9)
    }
} else {
    when (tier) {
        VoiceTier.S -> Color(0xFF422E0D)
        VoiceTier.A -> Color(0xFF0D382B)
        VoiceTier.B -> Color(0xFF162D47)
        VoiceTier.C -> Color(0xFF273244)
        VoiceTier.D -> Color(0xFF1F2735)
    }
}

fun tierTextColor(tier: VoiceTier, isDark: Boolean = false): Color = if (!isDark) {
    when (tier) {
        VoiceTier.S -> Color(0xFFB45309)
        VoiceTier.A -> Color(0xFF047857)
        VoiceTier.B -> Color(0xFF0A84FF)
        VoiceTier.C -> Color(0xFF475569)
        VoiceTier.D -> Color(0xFF64748B)
    }
} else {
    when (tier) {
        VoiceTier.S -> Color(0xFFFBBF24)
        VoiceTier.A -> Color(0xFF34D399)
        VoiceTier.B -> Color(0xFF60A5FA)
        VoiceTier.C -> Color(0xFFCBD5E1)
        VoiceTier.D -> Color(0xFF94A3B8)
    }
}

@Composable
fun MultiTtsAssignerTheme(
    themeMode: ThemeMode = ThemeMode.LIGHT,
    content: @Composable () -> Unit
) {
    val isDark = when (themeMode) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val palette = if (isDark) DarkBentoPalette else LightBentoPalette
    val colorScheme = if (isDark) BentoDarkColors else BentoLightColors

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                window.statusBarColor = palette.canvas.toArgb()
                window.navigationBarColor = palette.card.toArgb()
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !isDark
                controller.isAppearanceLightNavigationBars = !isDark
            }
        }
    }

    CompositionLocalProvider(LocalBentoPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content
        )
    }
}
