package com.skydive.mobile.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/**
 * Strict CRED Obsidian × Skydive dark luxury design tokens on an 8-point grid.
 */
object AeroColors {
    // Pitch-Black Obsidian Surfaces
    val BgCanvas = Color(0xFF000000)
    val BgSurface1 = Color(0xFF0E0E10)
    val BgSurface2 = Color(0xFF161619)
    val BgInput = Color(0xFF0A0A0C)
    val BgCommandPlinth = Color(0xFF111113)

    // Borders
    val BorderSubtle = Color(0xFF222226)
    val BorderCrisp = Color(0xFF323238)
    val BorderCommand = Color(0xFF2C2C30)
    val BorderHighlight = Color(0x1AFFFFFF)

    // Ink
    val TextPrimary = Color(0xFFFAFAFA)
    val TextSecondary = Color(0xFFA1A1AA)
    val TextMuted = Color(0xFF71717A)
    val TextSubtle = Color(0xFF52525B)

    // Primary & NeoPOP Plinth Edges
    val PrimaryFill = Color(0xFFFAFAFA)
    val PrimaryOnFill = Color(0xFF000000)
    val PlinthEdgeRight = Color(0xFFA1A1AA)
    val PlinthEdgeBottom = Color(0xFF52525B)
    val DarkPlinthRight = Color(0xFF26262A)
    val DarkPlinthBottom = Color(0xFF18181B)

    // Semantic State Accents
    val AccentListening = Color(0xFF22D3EE)
    val AccentThinking = Color(0xFFA78BFA)
    val AccentActing = Color(0xFF06C270)
    val AccentConfirm = Color(0xFFF08D32)
    val AccentDanger = Color(0xFFEE4D37)
    val AccentNeoLime = Color(0xFFE5FE40)

    // NeoPOP Accent Plinth Edges
    val DangerPlinthRight = Color(0xFFB91C1C)
    val DangerPlinthBottom = Color(0xFF7F1D1D)
    val EmeraldPlinthRight = Color(0xFF047857)
    val EmeraldPlinthBottom = Color(0xFF064E3B)
    val AmberPlinthRight = Color(0xFFB45309)
    val AmberPlinthBottom = Color(0xFF78350F)

    // Crisp Light Surface Tokens (used when Test Lab Dark Theme is toggled OFF)
    val LightBgCanvas = Color(0xFFF8FAFC)
    val LightSurface1 = Color(0xFFFFFFFF)
    val LightSurface2 = Color(0xFFF1F5F9)
    val LightBorderSubtle = Color(0xFFE2E8F0)
    val LightTextPrimary = Color(0xFF0F172A)
    val LightTextSecondary = Color(0xFF475569)
    val LightTextMuted = Color(0xFF64748B)
}

object AeroSpace {
    val Space4 = 4.dp
    val Space8 = 8.dp
    val Space16 = 16.dp
    val Space24 = 24.dp
    val Space32 = 32.dp
    val TouchTarget = 48.dp
    val CtaHeight = 56.dp
}

object AeroRadius {
    val RadiusSm = 6.dp
    val RadiusMd = 10.dp
    val RadiusLg = 16.dp
    val RadiusXl = 24.dp
}

object AeroType {
    val brandTrack = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.24.em,
        color = AeroColors.TextPrimary,
    )

    val wordmark = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.18.em,
        color = AeroColors.TextPrimary,
    )

    val heroDisplay = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 32.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.03).em,
        color = AeroColors.TextPrimary,
    )

    val heroSub = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 32.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.03).em,
        color = AeroColors.TextSubtle,
    )

    val heroCaption = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.02).em,
        color = AeroColors.TextPrimary,
    )

    val kicker = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.12.em,
        color = AeroColors.TextMuted,
    )

    val sectionTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = (-0.01).em,
        color = AeroColors.TextPrimary,
    )

    val body = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = AeroColors.TextPrimary,
    )

    val bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = AeroColors.TextPrimary,
    )

    val caption = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        color = AeroColors.TextSecondary,
    )

    val button = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.08.em,
    )

    val mono = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.06.em,
        fontFeatureSettings = "tnum",
    )

    val monoValue = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 18.sp,
        lineHeight = 22.sp,
        fontFeatureSettings = "tnum",
        color = AeroColors.TextPrimary,
    )
}

private val AeroDarkColorScheme = darkColorScheme(
    primary = AeroColors.PrimaryFill,
    onPrimary = AeroColors.PrimaryOnFill,
    secondary = AeroColors.AccentActing,
    onSecondary = AeroColors.PrimaryOnFill,
    tertiary = AeroColors.AccentListening,
    onTertiary = AeroColors.PrimaryOnFill,
    background = AeroColors.BgCanvas,
    onBackground = AeroColors.TextPrimary,
    surface = AeroColors.BgSurface1,
    onSurface = AeroColors.TextPrimary,
    surfaceVariant = AeroColors.BgSurface2,
    onSurfaceVariant = AeroColors.TextSecondary,
    outline = AeroColors.BorderSubtle,
    outlineVariant = AeroColors.BorderCrisp,
    error = AeroColors.AccentDanger,
    onError = AeroColors.TextPrimary,
)

@Composable
fun AeroTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AeroDarkColorScheme,
        content = content,
    )
}
