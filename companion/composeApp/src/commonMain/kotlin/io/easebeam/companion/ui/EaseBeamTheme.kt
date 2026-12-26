package io.easebeam.companion.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.easebeam.companion.contract.ThemeMode

/**
 * 与 tv/src/main/res/values/colors.xml 一一对应的 EaseBeam M3 设计色板：
 * 深岩灰底 #10161A、表面 #161E23 / #1B252B、分隔 #263038、主色 #38B6F0 / #1B3A50。
 */
@Immutable
data class EaseBeamPalette(
    val bg: Color,
    val surface: Color,
    val surface2: Color,
    val divider: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accent: Color,
    val accentDim: Color,
    val accentReadable: Color,
    val success: Color,
    val error: Color,
    val launcherBg: Color,
    val isDark: Boolean,
)

val DarkEaseBeamPalette = EaseBeamPalette(
    bg = Color(0xFF10161A),
    surface = Color(0xFF161E23),
    surface2 = Color(0xFF1B252B),
    divider = Color(0xFF263038),
    textPrimary = Color(0xFFE8ECF0),
    textSecondary = Color(0xFFA8B5BD), // 较 TV 远距略提亮，保证手机日光下 ≥ 4.5:1
    textTertiary = Color(0xFF8896A0),
    accent = Color(0xFF38B6F0),
    accentDim = Color(0xFF1B3A50),
    accentReadable = Color(0xFF6DD0FF),
    success = Color(0xFF34C77B),
    error = Color(0xFFE0655A),
    launcherBg = Color(0xFF000C39),
    isDark = true,
)

val LightEaseBeamPalette = EaseBeamPalette(
    bg = Color(0xFFF2F6FA),
    surface = Color(0xFFFFFFFF),
    surface2 = Color(0xFFE8EFF6),
    divider = Color(0xFFD0DCE7),
    textPrimary = Color(0xFF101A24),
    textSecondary = Color(0xFF4B5C6B),
    textTertiary = Color(0xFF647584),
    accent = Color(0xFF0D8BC7),
    accentDim = Color(0xFFD9EEF9),
    accentReadable = Color(0xFF06699A),
    success = Color(0xFF178A52),
    error = Color(0xFFC23E33),
    launcherBg = Color(0xFF000C39),
    isDark = false,
)

val LocalEaseBeamPalette = staticCompositionLocalOf { DarkEaseBeamPalette }

private val EaseBeamTypography = Typography(
    headlineSmall = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold, lineHeight = 28.sp),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Medium, lineHeight = 26.sp),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium, lineHeight = 22.sp),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Normal, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Normal, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Normal, lineHeight = 16.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, lineHeight = 20.sp),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, lineHeight = 16.sp),
)

private val EaseBeamShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
)

@Composable
fun EaseBeamTheme(
    themeMode: ThemeMode,
    content: @Composable () -> Unit,
) {
    val useDark = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val palette = if (useDark) DarkEaseBeamPalette else LightEaseBeamPalette
    val colorScheme = if (useDark) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = Color(0xFF031826),
            primaryContainer = palette.accentDim,
            onPrimaryContainer = palette.textPrimary,
            background = palette.bg,
            onBackground = palette.textPrimary,
            surface = palette.surface,
            onSurface = palette.textPrimary,
            surfaceVariant = palette.surface2,
            onSurfaceVariant = palette.textSecondary,
            outline = palette.divider,
            error = palette.error,
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = Color.White,
            primaryContainer = palette.accentDim,
            onPrimaryContainer = palette.textPrimary,
            background = palette.bg,
            onBackground = palette.textPrimary,
            surface = palette.surface,
            onSurface = palette.textPrimary,
            surfaceVariant = palette.surface2,
            onSurfaceVariant = palette.textSecondary,
            outline = palette.divider,
            error = palette.error,
        )
    }

    CompositionLocalProvider(LocalEaseBeamPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = EaseBeamTypography,
            shapes = EaseBeamShapes,
            content = content,
        )
    }
}
