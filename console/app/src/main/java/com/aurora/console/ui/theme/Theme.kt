package com.aurora.console.ui.theme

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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 设计 token(docs/05 §4)。
 * 只有一个强调色(靛蓝),其余靠明度差;状态色单独包成 StatusColors,
 * 因为 Material 的 colorScheme 没有"成功/警告"语义槽。
 */

private val Brand = Color(0xFF4C5DF5)

private val LightColors = lightColorScheme(
    primary = Brand,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE4E7FF),
    onPrimaryContainer = Color(0xFF101A5E),
    secondary = Color(0xFF5A5F7A),
    onSecondary = Color.White,
    background = Color(0xFFFBFBFE),
    onBackground = Color(0xFF15161C),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF15161C),
    surfaceVariant = Color(0xFFEDEEF5),
    onSurfaceVariant = Color(0xFF44485A),
    outline = Color(0xFFDADCE7),
    outlineVariant = Color(0xFFE8EAF2),
    error = Color(0xFFC0392B),
    onError = Color.White,
    errorContainer = Color(0xFFFBE9E7),
    onErrorContainer = Color(0xFF7A1C12),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFA9B2FF),
    onPrimary = Color(0xFF0F1757),
    primaryContainer = Color(0xFF2A2F6B),
    onPrimaryContainer = Color(0xFFDDE1FF),
    secondary = Color(0xFFB6BAD4),
    onSecondary = Color(0xFF23273A),
    background = Color(0xFF101116),
    onBackground = Color(0xFFE6E7EE),
    surface = Color(0xFF1B1D24),
    onSurface = Color(0xFFE6E7EE),
    surfaceVariant = Color(0xFF23262F),
    onSurfaceVariant = Color(0xFFB4B8C8),
    outline = Color(0xFF323644),
    outlineVariant = Color(0xFF262932),
    error = Color(0xFFFF8A7A),
    onError = Color(0xFF3A0905),
    errorContainer = Color(0xFF4A1710),
    onErrorContainer = Color(0xFFFFD9D2),
)

@Immutable
data class StatusColors(
    val ok: Color,
    val warn: Color,
    val danger: Color,
    val neutral: Color,
)

private val LightStatus = StatusColors(
    ok = Color(0xFF1B8A5A),
    warn = Color(0xFFB26A00),
    danger = Color(0xFFC0392B),
    neutral = Color(0xFF7A7F92),
)

private val DarkStatus = StatusColors(
    ok = Color(0xFF4CC38A),
    warn = Color(0xFFE0A33E),
    danger = Color(0xFFFF8A7A),
    neutral = Color(0xFF8E93A6),
)

val LocalStatusColors = staticCompositionLocalOf { LightStatus }

/** 数字与 host 用等宽,避免 revision / 端口跳动;正文不用(中文等宽不可读)。 */
val MonoTextStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 12.sp,
    lineHeight = 16.sp,
)

private val AuroraTypography = Typography(
    titleLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold, lineHeight = 28.sp),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold, lineHeight = 22.sp),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, lineHeight = 16.sp),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, lineHeight = 14.sp),
)

private val AuroraShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
)

@Composable
fun AuroraTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalStatusColors provides if (darkTheme) DarkStatus else LightStatus) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            typography = AuroraTypography,
            shapes = AuroraShapes,
            content = content,
        )
    }
}
