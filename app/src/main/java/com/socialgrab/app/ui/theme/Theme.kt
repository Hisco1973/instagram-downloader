package com.socialgrab.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Color_White = androidx.compose.ui.graphics.Color(0xFFFFFFFF)

private val DarkScheme = darkColorScheme(
    primary = AccentCyan,
    secondary = AccentPurple,
    background = Background,
    surface = Surface,
    surfaceVariant = SurfaceVariant,
    error = Error,
    onPrimary = Color_White,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
    onSurfaceVariant = TextSecondary,
    outline = Outline
)

private val LightScheme = lightColorScheme(
    primary = AccentPurple,
    secondary = AccentCyan,
    background = Color(0xFFF7F7FA),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFEDEDF2),
    onBackground = Color(0xFF16161C),
    onSurface = Color(0xFF16161C),
    onSurfaceVariant = Color(0xFF5A5A66)
)

enum class ThemeMode { SISTEMA, CHIARO, SCURO }

@Composable
fun SocialGrabTheme(themeMode: ThemeMode = ThemeMode.SCURO, content: @Composable () -> Unit) {
    val dark = when (themeMode) {
        ThemeMode.SISTEMA -> isSystemInDarkTheme()
        ThemeMode.SCURO -> true
        ThemeMode.CHIARO -> false
    }
    MaterialTheme(
        colorScheme = if (dark) DarkScheme else LightScheme,
        content = content
    )
}
