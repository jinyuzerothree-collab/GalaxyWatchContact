package dev.watchcontact.phone.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** 对齐 Galaxy WatchBetter Companion（三星健康 One UI 7/8）纯净浅灰画布 + 纯白浮卡配色体系 */
object ContactOneUiTokens {
    val CanvasLight = Color(0xFFF2F3F5)
    val CardLight = Color(0xFFFFFFFF)
    val PillLight = Color(0xFFE9ECEF)
    val BorderLight = Color(0xFFE5E7EB)
    val InkPrimaryLight = Color(0xFF111317)
    val InkSecondaryLight = Color(0xFF6B7280)

    val CanvasDark = Color(0xFF000000)
    val CardDark = Color(0xFF17191D)
    val PillDark = Color(0xFF25282E)
    val BorderDark = Color(0xFF2B2F36)
    val InkPrimaryDark = Color(0xFFF5F7FA)
    val InkSecondaryDark = Color(0xFF9AA3AE)

    val Green = Color(0xFF4CC718)
    val Emerald = Color(0xFF12B870)
    val SkyBlue = Color(0xFF3AA8FF)
    val Purple = Color(0xFF9A44FF)
    val Orange = Color(0xFFFF6D2D)
    val Amber = Color(0xFFF5B71A)
    val Coral = Color(0xFFE84C6C)
}

private val LightColors = lightColorScheme(
    primary = Color(0xFF12B870),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDFF7EC),
    onPrimaryContainer = Color(0xFF043820),
    secondary = Color(0xFF3AA8FF),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE3F2FF),
    onSecondaryContainer = Color(0xFF073154),
    tertiary = Color(0xFF9A44FF),
    background = ContactOneUiTokens.CanvasLight,
    surface = ContactOneUiTokens.CardLight,
    surfaceVariant = ContactOneUiTokens.PillLight,
    outline = ContactOneUiTokens.BorderLight,
    onBackground = ContactOneUiTokens.InkPrimaryLight,
    onSurface = ContactOneUiTokens.InkPrimaryLight,
    onSurfaceVariant = ContactOneUiTokens.InkSecondaryLight
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF2CE08B),
    onPrimary = Color(0xFF032917),
    primaryContainer = Color(0xFF0E3B25),
    onPrimaryContainer = Color(0xFFCFF8E2),
    secondary = Color(0xFF5CBAFF),
    onSecondary = Color(0xFF032A48),
    secondaryContainer = Color(0xFF10314D),
    onSecondaryContainer = Color(0xFFD8EEFF),
    tertiary = Color(0xFFC68BFF),
    background = ContactOneUiTokens.CanvasDark,
    surface = ContactOneUiTokens.CardDark,
    surfaceVariant = ContactOneUiTokens.PillDark,
    outline = ContactOneUiTokens.BorderDark,
    onBackground = ContactOneUiTokens.InkPrimaryDark,
    onSurface = ContactOneUiTokens.InkPrimaryDark,
    onSurfaceVariant = ContactOneUiTokens.InkSecondaryDark
)

@Composable
fun PhoneContactTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}
