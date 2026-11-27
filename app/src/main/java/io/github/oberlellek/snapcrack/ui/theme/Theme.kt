package io.github.oberlellek.snapcrack.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Accent = Color(0xFF8B6CFF)
val RecordRed = Color(0xFFFF3B47)

private val colors = darkColorScheme(
    primary = Accent,
    onPrimary = Color.White,
    secondary = Color(0xFFFFC94D),
    background = Color.Black,
    surface = Color(0xFF16161A),
    onSurface = Color.White,
    error = RecordRed,
)

@Composable
fun SnapcrackTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, content = content)
}
