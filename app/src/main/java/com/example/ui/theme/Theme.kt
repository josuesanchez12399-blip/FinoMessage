package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val FinoColorScheme =
  darkColorScheme(
    primary = SmokeWhite,
    onPrimary = PureBlack,
    secondary = SilverMuted,
    onSecondary = PureBlack,
    background = PureBlack,
    onBackground = SmokeWhite,
    surface = CharcoalDark,
    onSurface = SmokeWhite,
    surfaceVariant = GraphiteMid,
    onSurfaceVariant = SilverMuted,
  )

@Composable
fun FinoMessageTheme(content: @Composable () -> Unit) {
  MaterialTheme(colorScheme = FinoColorScheme, typography = Typography, content = content)
}
