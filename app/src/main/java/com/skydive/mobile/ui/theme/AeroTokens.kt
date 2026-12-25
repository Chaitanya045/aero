package com.skydive.mobile.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.skydive.mobile.R

/**
 * Bundled static TrueType typography stack for AERO's original avionics-editorial identity:
 * - DisplaySerif: Instrument Serif (tall, razor-refined editorial voice)
 * - GeometricSans: Plus Jakarta Sans (clean geometric UI hierarchy)
 * - TabularMono: JetBrains Mono (precision tabular telemetry & state indicators)
 */
object AeroFonts {
    val DisplaySerif: FontFamily = FontFamily(
        Font(R.font.instrument_serif_regular, FontWeight.Normal, FontStyle.Normal),
        Font(R.font.instrument_serif_italic, FontWeight.Normal, FontStyle.Italic),
    )

    val GeometricSans: FontFamily = FontFamily(
        Font(R.font.plus_jakarta_sans_regular, FontWeight.Normal),
        Font(R.font.plus_jakarta_sans_medium, FontWeight.Medium),
        Font(R.font.plus_jakarta_sans_semibold, FontWeight.SemiBold),
        Font(R.font.plus_jakarta_sans_bold, FontWeight.Bold),
        Font(R.font.plus_jakarta_sans_extrabold, FontWeight.ExtraBold),
    )

    val TabularMono: FontFamily = FontFamily(
        Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
        Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
        Font(R.font.jetbrains_mono_bold, FontWeight.Bold),
    )
}

/**
 * AERO Machined Obsidian-Graphite design tokens on a strict 8-point grid.
 * Stepped luminance surfaces, anti-halation ink opacity, specular hairlines,
 * and restrained cyan / emerald / violet state accents.
 */
object AeroColors {
    // Stepped Obsidian-Graphite Surface Ladder
    val BgVoid = Color(0xFF07080A)
    val BgCanvas = Color(0xFF0B0C0F)
    val BgSurface1 = Color(0xFF111318)
    val BgSurface2 = Color(0xFF171A21)
    val BgSurface3 = Color(0xFF1E222B)
    val BgInput = Color(0xFF090A0D)
    val BgCommandPlinth = Color(0xFF111318)
    val SheetScrim = Color(0xE007080A)

    // Architectural Specular Hairlines
    val BorderSubtle = Color(0x1AFFFFFF)
    val BorderCrisp = Color(0x33FFFFFF)
    val BorderCommand = Color(0x28FFFFFF)
    val BorderSpecular = Color(0x47FFFFFF)
    val BorderHighlight = Color(0x24FFFFFF)

    // Anti-Halation Monochrome Ink Ladder
    val TextPure = Color(0xFFF6F8FB)
    val TextPrimary = Color(0xEBF4F6F9)
    val TextSecondary = Color(0xB3D6DFEA)
    val TextMuted = Color(0x8094A3B8)
    val TextSubtle = Color(0x5294A3B8)

    // Machined Alabaster Primary CTA & Plinth Edges
    val PrimaryFill = Color(0xFFF3F5F8)
    val PrimaryOnFill = Color(0xFF0B0C0F)
    val PlinthEdgeRight = Color(0xFFD2D8E2)
    val PlinthEdgeBottom = Color(0xFFAAB4C4)
    val DarkPlinthRight = Color(0xFF2B303D)
    val DarkPlinthBottom = Color(0xFF1D212B)

    // Semantic State Accents (AERO Original Avionics Spectrum)
    val AccentListening = Color(0xFF22D3EE)
    val AccentThinking = Color(0xFFA78BFA)
    val AccentActing = Color(0xFF06C270)
    val AccentConfirm = Color(0xFFF08D32)
    val AccentDanger = Color(0xFFEE4D37)

    // Subtle Machined Metallic Sheen (cool brushed titanium highlight)
    val ShimmerMetallic = Color(0x26E2F4FF)
    val ShimmerLightFace = Color(0x70FFFFFF)

    // Toggle Surface Tokens
    val ToggleTrackOn = Color(0xFF0F3D2B)
    val ToggleTrackOff = Color(0xFF090A0D)

    // Crisp Light Surface Tokens (used when Test Lab Dark Theme is toggled OFF)
    val LightBgCanvas = Color(0xFFF4F6F9)
    val LightSurface1 = Color(0xFFFFFFFF)
    val LightSurface2 = Color(0xFFEAEFF5)
    val LightBorderSubtle = Color(0xFFD5DCE6)
    val LightTextPrimary = Color(0xFF0B0C0F)
    val LightTextSecondary = Color(0xFF475569)
    val LightTextMuted = Color(0xFF64748B)
}

object AeroSpace {
    val Space4 = 4.dp
    val Space8 = 8.dp
    val Space12 = 12.dp
    val Space16 = 16.dp
    val Space24 = 24.dp
    val Space32 = 32.dp
    val TouchTarget = 48.dp
    val CtaHeight = 56.dp
}

object AeroRadius {
    val Sharp = 0.dp
    val Toast = 4.dp
}

object AeroType {
    val brandTrack = TextStyle(
        fontFamily = AeroFonts.TabularMono,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.28.em,
        color = AeroColors.TextPure,
    )

    val heroDisplay = TextStyle(
        fontFamily = AeroFonts.DisplaySerif,
        fontWeight = FontWeight.Normal,
        fontSize = 46.sp,
        lineHeight = 48.sp,
        letterSpacing = (-0.01).em,
        color = AeroColors.TextPure,
    )

    val heroSub = TextStyle(
        fontFamily = AeroFonts.DisplaySerif,
        fontWeight = FontWeight.Normal,
        fontStyle = FontStyle.Italic,
        fontSize = 44.sp,
        lineHeight = 46.sp,
        letterSpacing = (-0.01).em,
        color = AeroColors.TextMuted,
    )

    val heroCaption = TextStyle(
        fontFamily = AeroFonts.DisplaySerif,
        fontWeight = FontWeight.Normal,
        fontSize = 30.sp,
        lineHeight = 34.sp,
        letterSpacing = 0.0.em,
        color = AeroColors.TextPure,
    )

    val sheetTitle = TextStyle(
        fontFamily = AeroFonts.DisplaySerif,
        fontWeight = FontWeight.Normal,
        fontSize = 28.sp,
        lineHeight = 32.sp,
        color = AeroColors.TextPure,
    )

    val kicker = TextStyle(
        fontFamily = AeroFonts.GeometricSans,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 10.sp,
        lineHeight = 13.sp,
        letterSpacing = 0.20.em,
        color = AeroColors.TextMuted,
    )

    val sectionTitle = TextStyle(
        fontFamily = AeroFonts.GeometricSans,
        fontWeight = FontWeight.Bold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.01.em,
        color = AeroColors.TextPrimary,
    )

    val body = TextStyle(
        fontFamily = AeroFonts.GeometricSans,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.01.em,
        color = AeroColors.TextPrimary,
    )

    val bodyMedium = TextStyle(
        fontFamily = AeroFonts.GeometricSans,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.01.em,
        color = AeroColors.TextPrimary,
    )

    val caption = TextStyle(
        fontFamily = AeroFonts.GeometricSans,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        letterSpacing = 0.01.em,
        color = AeroColors.TextSecondary,
    )

    val button = TextStyle(
        fontFamily = AeroFonts.GeometricSans,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 12.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.12.em,
    )

    val mono = TextStyle(
        fontFamily = AeroFonts.TabularMono,
        fontWeight = FontWeight.Medium,
        fontSize = 10.5.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.08.em,
        fontFeatureSettings = "tnum",
    )

    val monoValue = TextStyle(
        fontFamily = AeroFonts.TabularMono,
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
    onError = AeroColors.TextPure,
)

@Composable
fun AeroTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AeroDarkColorScheme,
        content = content,
    )
}
