package com.jirocap.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object JiroColors {
    val MidnightCanvas = Color(0xFF0A1020)
    val ElevatedNavy = Color(0xFF121A2F)
    val InsetNavy = Color(0xFF1A2540)
    val HairlineDark = Color(0xFF647B9E)
    val ElectricBlue = Color(0xFF38BDF8)
    val ElectricCobalt = Color(0xFF2563EB)
    val WarmGold = Color(0xFFF59E0B)
    val SuccessGreen = Color(0xFF22C55E)
    val DangerRed = Color(0xFFF87171)
    val TextPrimaryDark = Color(0xFFF4F7FC)
    val TextSecondaryDark = Color(0xFF9FB0CE)

    val LightCanvas = Color(0xFFF4F7FC)
    val LightSurface = Color(0xFFFFFFFF)
    val LightInset = Color(0xFFE7EEF8)
    val HairlineLight = Color(0xFF64748B)
    val DeepBlueLight = Color(0xFF1D4ED8)
    val DeepGoldLight = Color(0xFFB45309)
    val TextPrimaryLight = Color(0xFF0F172A)
    val TextSecondaryLight = Color(0xFF475569)

    // WCAG AA theme-aware semantic status colors (Dark & Light verified >= 4.5:1)
    fun successText(darkTheme: Boolean): Color = if (darkTheme) Color(0xFF34D399) else Color(0xFF047857)
    fun successContainer(darkTheme: Boolean): Color = if (darkTheme) Color(0x2B10B981) else Color(0xFFD1FAE5)
    fun warningText(darkTheme: Boolean): Color = if (darkTheme) Color(0xFFFBBF24) else Color(0xFF92400E)
    fun warningContainer(darkTheme: Boolean): Color = if (darkTheme) Color(0x2BF59E0B) else Color(0xFFFEF3C7)
    fun errorContainer(darkTheme: Boolean): Color = if (darkTheme) Color(0x2BF87171) else Color(0xFFFEE2E2)
}

val LocalJiroDarkTheme = staticCompositionLocalOf { true }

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
    onError = Color(0xFF1F0909)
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
    val context = LocalContext.current
    val jiroTypography = remember(context) {
        val bodyFamily = runCatching {
            FontFamily(
                Font("fonts/MyanmarSansPro-Regular.ttf", context.assets, weight = FontWeight.Normal),
                Font("fonts/Padauk-Bold.ttf", context.assets, weight = FontWeight.Bold)
            )
        }.getOrDefault(FontFamily.SansSerif)

        val displayFamily = runCatching {
            FontFamily(
                Font("fonts/Padauk-Bold.ttf", context.assets, weight = FontWeight.Bold),
                Font("fonts/MyanmarSansPro-Regular.ttf", context.assets, weight = FontWeight.Medium)
            )
        }.getOrDefault(FontFamily.SansSerif)

        Typography(
            titleLarge = TextStyle(fontFamily = displayFamily, fontWeight = FontWeight.Bold, fontSize = 22.sp, lineHeight = 28.sp),
            titleMedium = TextStyle(fontFamily = displayFamily, fontWeight = FontWeight.Bold, fontSize = 17.sp, lineHeight = 24.sp),
            titleSmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp),
            bodyLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 24.sp),
            bodyMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
            bodySmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 17.sp),
            labelLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
            labelMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
            labelSmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 15.sp)
        )
    }

    CompositionLocalProvider(LocalJiroDarkTheme provides darkTheme) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            typography = jiroTypography,
            content = content
        )
    }
}
