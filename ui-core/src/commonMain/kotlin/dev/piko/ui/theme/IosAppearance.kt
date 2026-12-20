package dev.piko.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import dev.piko.data.auth.PikoPreferencesSnapshot

val LocalChooseIosMode = staticCompositionLocalOf<(ThemeMode) -> Unit> { {} }

/** 只读旧设置。纯黑是深色下的表面选项，不能把显式浅色用户切到深色。 */
fun initialIosMode(saved: String?, old: PikoPreferencesSnapshot, systemDark: Boolean, knownInstall: Boolean): ThemeMode {
    val explicit = listOf(ThemeMode.LIGHT, ThemeMode.DARK)
    explicit.find { it.name == saved }?.let { return it }
    if (old.einkMode || old.themeSeed.equals("EINK", true)) return ThemeMode.LIGHT
    explicit.find { it.name.equals(old.themeMode, true) }?.let { return it }
    val followsSystem = knownInstall || old.themeMode != null || old.themeSeed != null || old.pureBlack
    return if (followsSystem && systemDark) ThemeMode.DARK else ThemeMode.LIGHT
}

internal fun iosColorScheme(dark: Boolean, contrast: Boolean): ColorScheme {
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val background = if (dark) Color(0xFF101014) else Color(0xFFF2F3F8)
    val card = if (dark) Color(0xFF212126) else Color.White
    val ink = if (dark) Color.White else Color(0xFF16171C)
    val muted = when {
        contrast -> ink
        dark -> Color(0xFFBBBBCA)
        else -> Color(0xFF606575)
    }
    val divider = if (contrast) muted else if (dark) Color(0xFF404047) else Color(0xFFE3E5EC)
    val fill = if (dark) Color(0xFF35353D) else Color(0xFFE8EAF0)
    val blue = if (dark) Color(0xFF52A8FF) else Color(0xFF0068D8)
    val onBlue = if (dark) Color.Black else Color.White
    return base.copy(
        primary = blue, onPrimary = onBlue, primaryContainer = fill, onPrimaryContainer = ink,
        secondary = muted, onSecondary = card, secondaryContainer = ink, onSecondaryContainer = card,
        tertiary = blue, onTertiary = onBlue, tertiaryContainer = fill, onTertiaryContainer = ink,
        background = background, onBackground = ink, surface = background, onSurface = ink,
        surfaceContainerLowest = card, surfaceContainerLow = card, surfaceContainer = card,
        surfaceContainerHigh = card, surfaceContainerHighest = fill, surfaceTint = Color.Transparent,
        surfaceVariant = fill, onSurfaceVariant = muted, outline = muted, outlineVariant = divider,
        inverseSurface = ink, inverseOnSurface = card, inversePrimary = if (dark) Color(0xFF0068D8) else Color(0xFF52A8FF),
    )
}
