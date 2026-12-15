package dev.trechos.settings.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * AMOLED (padrão): preto puro, superfícies nos cinzas "mist" e o azul #3D5AFE como primária,
 * as mesmas cores do app do Canyon no celular. Mesmos temas do teclado (KeyboardTheme).
 */
private val AmoledColorScheme = darkColorScheme(
    primary = Color(0xFF3D5AFE),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF30406B),
    onPrimaryContainer = Color.White,
    secondary = Color(0xFF8C9EFF),
    onSecondary = Color.Black,
    tertiary = Color(0xFF8C9EFF),
    background = Color.Black,
    onBackground = Color.White,
    surface = Color.Black,
    onSurface = Color.White,
    surfaceVariant = Color(0xFF22292B),
    onSurfaceVariant = Color(0xFF9A9A9E),
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0E1212),
    surfaceContainer = Color(0xFF161B1D),
    surfaceContainerHigh = Color(0xFF22292B),
    surfaceContainerHighest = Color(0xFF394447),
    outline = Color(0xFF67787C),
    outlineVariant = Color(0xFF22292B),
    error = Color(0xFFEF8A80),
)

private val GrafiteColorScheme = darkColorScheme(
    primary = Color(0xFF0A84FF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF26324A),
    onPrimaryContainer = Color.White,
    secondary = Color(0xFF7FB6FF),
    tertiary = Color(0xFF7FB6FF),
    background = Color(0xFF1C1C1E),
    onBackground = Color(0xFFF2F2F4),
    surface = Color(0xFF1C1C1E),
    onSurface = Color(0xFFF2F2F4),
    surfaceVariant = Color(0xFF3A3A3C),
    onSurfaceVariant = Color(0xFFB8B8BE),
    surfaceContainerLowest = Color(0xFF161617),
    surfaceContainerLow = Color(0xFF232325),
    surfaceContainer = Color(0xFF2A2A2C),
    surfaceContainerHigh = Color(0xFF3A3A3C),
    surfaceContainerHighest = Color(0xFF4A4A4D),
    outlineVariant = Color(0xFF3A3A3C),
)

private val ClaroColorScheme = lightColorScheme(
    primary = Color(0xFF3D5AFE),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE1FF),
    onPrimaryContainer = Color(0xFF0E1A5C),
    secondary = Color(0xFF304FFE),
    tertiary = Color(0xFF304FFE),
    background = Color(0xFFF2F2F4),
    onBackground = Color(0xFF17171A),
    surface = Color(0xFFF2F2F4),
    onSurface = Color(0xFF17171A),
    onSurfaceVariant = Color(0xFF5C5C62),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF7F7F9),
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFE9E9EE),
    surfaceContainerHighest = Color(0xFFDDDDE3),
    outlineVariant = Color(0xFFD4D4DA),
)

fun colorSchemeFor(themeId: String?): ColorScheme = when (themeId) {
    "grafite" -> GrafiteColorScheme
    "claro" -> ClaroColorScheme
    else -> AmoledColorScheme
}

@Composable
fun TrechosTheme(themeId: String? = "amoled", content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = colorSchemeFor(themeId),
        typography = Typography,
        content = content
    )
}
