package com.beambox.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * The Beambox palette, shared with the website: tomato, sun yellow and ink black,
 * with teal for "ready" and a sharp red for recording and errors.
 */
object Brand {
    val Tomato = Color(0xFFFF5436)
    val Sun = Color(0xFFFFD23F)
    val Ink = Color(0xFF15161A)
    val Teal = Color(0xFF1FAE9C)
    val Alarm = Color(0xFFE8251A)
    val Paper = Color(0xFFFFFFFF)
    val Sand = Color(0xFFF5F2EC)
}

private val Light = lightColorScheme(
    primary = Brand.Ink,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE2D6),
    onPrimaryContainer = Brand.Ink,
    secondary = Brand.Tomato,
    onSecondary = Brand.Ink,
    secondaryContainer = Color(0xFFFFE2D6),
    onSecondaryContainer = Brand.Ink,
    tertiary = Color(0xFF8A6100),
    onTertiary = Color.White,
    tertiaryContainer = Brand.Sun,
    onTertiaryContainer = Brand.Ink,
    background = Brand.Paper,
    onBackground = Brand.Ink,
    surface = Brand.Paper,
    onSurface = Brand.Ink,
    surfaceVariant = Brand.Sand,
    onSurfaceVariant = Color(0xFF5A5C66),
    surfaceTint = Brand.Tomato,
    surfaceContainerLowest = Brand.Paper,
    surfaceContainerLow = Color(0xFFFAF8F4),
    surfaceContainer = Brand.Sand,
    surfaceContainerHigh = Color(0xFFEFEBE3),
    surfaceContainerHighest = Color(0xFFE8E3D9),
    outline = Color(0xFF8B857A),
    outlineVariant = Color(0xFFE4E0D8),
    error = Color(0xFFC62828),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD4),
    onErrorContainer = Color(0xFF410002),
    inverseSurface = Brand.Ink,
    inverseOnSurface = Color(0xFFF3F1EC),
    inversePrimary = Brand.Tomato,
)

private val Dark = darkColorScheme(
    primary = Color(0xFFFF6A4D),
    onPrimary = Brand.Ink,
    primaryContainer = Color(0xFF5A1E12),
    onPrimaryContainer = Color(0xFFFFD9CF),
    secondary = Brand.Sun,
    onSecondary = Brand.Ink,
    secondaryContainer = Color(0xFF4A3B00),
    onSecondaryContainer = Color(0xFFFFE08A),
    tertiary = Brand.Sun,
    onTertiary = Brand.Ink,
    tertiaryContainer = Color(0xFF4A3B00),
    onTertiaryContainer = Color(0xFFFFE08A),
    background = Color(0xFF101115),
    onBackground = Color(0xFFF3F1EC),
    surface = Color(0xFF101115),
    onSurface = Color(0xFFF3F1EC),
    surfaceVariant = Color(0xFF23242B),
    onSurfaceVariant = Color(0xFFA8AAB3),
    surfaceTint = Color(0xFFFF6A4D),
    surfaceContainerLowest = Color(0xFF0B0C0F),
    surfaceContainerLow = Color(0xFF16171C),
    surfaceContainer = Color(0xFF1A1B21),
    surfaceContainerHigh = Color(0xFF23242B),
    surfaceContainerHighest = Color(0xFF2C2D35),
    outline = Color(0xFF6E7079),
    outlineVariant = Color(0xFF2A2C33),
    error = Color(0xFFFF8A80),
    onError = Brand.Ink,
    errorContainer = Color(0xFF7A1A12),
    onErrorContainer = Color(0xFFFFDAD4),
    inverseSurface = Color(0xFFF3F1EC),
    inverseOnSurface = Brand.Ink,
    inversePrimary = Brand.Ink,
)

@Composable
fun BeamboxTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}

/** Every screen's top bar is the tomato band from the website, in both themes. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun brandTopBarColors(): TopAppBarColors = TopAppBarDefaults.topAppBarColors(
    containerColor = Brand.Tomato,
    scrolledContainerColor = Brand.Tomato,
    titleContentColor = Brand.Ink,
    navigationIconContentColor = Brand.Ink,
    actionIconContentColor = Brand.Ink,
)
