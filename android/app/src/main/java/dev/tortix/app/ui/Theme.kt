package dev.tortix.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Slate = Color(0xFF0F172A)
private val Green = Color(0xFF16A34A)

private val LightColors = lightColorScheme(
    primary = Slate,
    onPrimary = Color.White,
    secondary = Green,
    surface = Color(0xFFF8FAFC),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFCBD5E1),
    onPrimary = Slate,
    secondary = Green,
)

@Composable
fun TortixTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content,
    )
}
