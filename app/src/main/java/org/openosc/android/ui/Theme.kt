package org.openosc.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object Palette {
    val background = Color(0xFF0B0F14)
    val surface = Color(0xFF131A22)
    val surfaceHigh = Color(0xFF1B2430)
    val grid = Color(0xFF243241)
    val gridStrong = Color(0xFF3A4A5C)
    val text = Color(0xFFE6EDF3)
    val textDim = Color(0xFF8B98A5)
    val accent = Color(0xFF64B5F6)
    val ch1 = Color(0xFFFFD54F)
    val ch2 = Color(0xFF4DD0E1)
    val math = Color(0xFFF06292)
    val ref = Color(0xFF9E9E9E)
    val trigger = Color(0xFFFF8A65)
    val ok = Color(0xFF81C784)
    val warn = Color(0xFFFFB74D)
    val bad = Color(0xFFE57373)
    val cursor = Color(0xFFB39DDB)

    fun channel(ch: Int): Color = when (ch) {
        1 -> ch1
        2 -> ch2
        3 -> math
        else -> ref
    }
}

private val colors = darkColorScheme(
    primary = Palette.accent,
    onPrimary = Color(0xFF00213A),
    secondary = Palette.ch2,
    background = Palette.background,
    surface = Palette.surface,
    surfaceVariant = Palette.surfaceHigh,
    onBackground = Palette.text,
    onSurface = Palette.text,
    onSurfaceVariant = Palette.textDim,
    outline = Palette.gridStrong,
    error = Palette.bad,
)

@Composable
fun OpenOscTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, content = content)
}
