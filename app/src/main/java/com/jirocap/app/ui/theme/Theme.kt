package com.jirocap.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object JiroColors {
    val MidnightCanvas = Color(0xFF0A1020)
    val ElevatedNavy = Color(0xFF121A2F)
    val InsetNavy = Color(0xFF1A2540)
    val HairlineDark = Color(0xFF273558)
    val ElectricBlue = Color(0xFF38BDF8)
    val ElectricCobalt = Color(0xFF2563EB)
    val WarmGold = Color(0xFFF59E0B)
    val SuccessGreen = Color(0xFF22C55E)
    val DangerRed = Color(0xFFEF4444)
    val TextPrimaryDark = Color(0xFFF4F7FC)
    val TextSecondaryDark = Color(0xFF9FB0CE)

    val LightCanvas = Color(0xFFF4F7FC)
    val LightSurface = Color(0xFFFFFFFF)
    val LightInset = Color(0xFFE7EEF8)
    val HairlineLight = Color(0xFFCBD5E1)
    val DeepBlueLight = Color(0xFF1D4ED8)
    val DeepGoldLight = Color(0xFFB45309)
    val TextPrimaryLight = Color(0xFF0F172A)
    val TextSecondaryLight = Color(0xFF475569)
}

private val DarkColors = darkColorScheme(
    primary = JiroColors.ElectricBlue,
    onPrimary = Color(0xFF041322),
    primaryContainer = JiroColors.ElectricCobalt,
    onPrimaryContainer = Color(0xFFFFFFFF),
    secondary = JiroColors.WarmGold,
    onSecondary = Color(0xFF1A1000),
    background = JiroColors.MidnightCanvas,
    onBackground = JiroColors.TextPrimaryDark,
    surface = JiroColors.ElevatedNavy,
    onSurface = JiroColors.TextPrimaryDark,
    surfaceVariant = JiroColors.InsetNavy,
    onSurfaceVariant = JiroColors.TextSecondaryDark,
    outline = JiroColors.HairlineDark,
    error = JiroColors.DangerRed,
    onError = Color.White
)

private val LightColors = lightColorScheme(
    primary = JiroColors.DeepBlueLight,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDBEAFE),
    onPrimaryContainer = Color(0xFF1E3A8A),
    secondary = JiroColors.DeepGoldLight,
    onSecondary = Color.White,
    background = JiroColors.LightCanvas,
    onBackground = JiroColors.TextPrimaryLight,
    surface = JiroColors.LightSurface,
    onSurface = JiroColors.TextPrimaryLight,
    surfaceVariant = JiroColors.LightInset,
    onSurfaceVariant = JiroColors.TextSecondaryLight,
    outline = JiroColors.HairlineLight,
    error = Color(0xFFB91C1C),
    onError = Color.White
)

@Composable
fun JiroCapTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}
