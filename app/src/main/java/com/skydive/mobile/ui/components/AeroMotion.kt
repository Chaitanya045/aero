package com.skydive.mobile.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.skydive.mobile.ui.theme.AeroColors
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.tan

/** Silky high-precision deceleration curve for AERO panels, headlines, and entrances. */
val AeroEaseOut = CubicBezierEasing(0.33f, 0.81f, 0.66f, 0.95f)

/** Snappy mechanical spring rebound for beveled tactile press releases. */
val AeroButtonReleaseSpring = spring<Float>(dampingRatio = 0.68f, stiffness = 950f)

/** Authoritative spring for mechanical switch thumbs and sliding segment indicators. */
val AeroMechanicalSpring = spring<Dp>(dampingRatio = 0.78f, stiffness = 560f)

/**
 * Subtle staggered vertical glide + fade entrance for primary viewport choreography.
 */
@Composable
fun AeroStaggeredEntrance(
    index: Int,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
    content: @Composable () -> Unit,
) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(visible) {
        if (visible) {
            delay(index.coerceAtMost(5) * 55L)
            progress.animateTo(1f, tween(durationMillis = 380, easing = AeroEaseOut))
        }
    }
    Box(
        modifier = modifier.graphicsLayer {
            val t = progress.value
            alpha = t
            translationY = (1f - t) * 18.dp.toPx()
            val s = 0.975f + 0.025f * t
            scaleX = s
            scaleY = s
        },
    ) {
        content()
    }
}

/**
 * Subtle twin-stripe 45-degree metallic light sweep across a machined face.
 * Designed to stay whisper-quiet and refined (one active surface per viewport).
 */
fun Modifier.neoPopShimmer(
    enabled: Boolean = true,
    shimmerColor: Color = AeroColors.ShimmerMetallic,
    shimmerWidth: Dp = 30.dp,
    angleDegrees: Float = 45f,
    sweepDurationMs: Int = 1600,
    repeatDelayMs: Int = 2600,
    clipPathBuilder: ((Size) -> Path)? = null,
): Modifier = composed {
    if (!enabled) return@composed this
    val totalCycleMs = sweepDurationMs + repeatDelayMs
    val transition = rememberInfiniteTransition(label = "AeroMetallicShimmer")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = totalCycleMs
                0f at 0 using LinearEasing
                1f at sweepDurationMs using LinearEasing
                1f at totalCycleMs
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmerProgress",
    )

    drawWithCache {
        val wPx = shimmerWidth.toPx()
        val skewX = size.height * tan(Math.toRadians(angleDegrees.toDouble())).toFloat()
        val bigW = wPx * 0.85f
        val gapW = wPx * 0.26f
        val thinW = wPx * 0.28f
        val totalTravel = size.width + bigW + gapW + thinW + skewX
        val clip = clipPathBuilder?.invoke(size) ?: Path().apply { addRect(Rect(Offset.Zero, size)) }

        onDrawWithContent {
            drawContent()
            if (progress <= 0f || progress >= 1f) return@onDrawWithContent
            val leadX = progress * totalTravel - skewX
            clipPath(clip) {
                val big = Path().apply {
                    moveTo(leadX - bigW, 0f)
                    lineTo(leadX, 0f)
                    lineTo(leadX - skewX, size.height)
                    lineTo(leadX - bigW - skewX, size.height)
                    close()
                }
                val thinRight = leadX - bigW - gapW
                val thin = Path().apply {
                    moveTo(thinRight - thinW, 0f)
                    lineTo(thinRight, 0f)
                    lineTo(thinRight - skewX, size.height)
                    lineTo(thinRight - thinW - skewX, size.height)
                    close()
                }
                drawPath(big, shimmerColor)
                drawPath(thin, shimmerColor.copy(alpha = shimmerColor.alpha * 0.65f))
            }
        }
    }
}

/**
 * Editorial metallic 1dp hairline divider that fades softly at both screen edges.
 */
@Composable
fun AeroMetallicDivider(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(
                Brush.horizontalGradient(
                    colors = listOf(
                        Color.Transparent,
                        AeroColors.BorderCrisp,
                        AeroColors.BorderCrisp,
                        Color.Transparent,
                    ),
                ),
            ),
    )
}

/**
 * Original AERO Avionics Viewport Field:
 * - Deep stepped obsidian-graphite base (#0B0C0F)
 * - Slow 6-second breathing atmospheric horizon bloom behind the Acoustic Core
 * - Whisper-faint meridian datum line and 4-corner precision viewfinder ticks
 */
@Composable
fun AeroViewfinderBackdrop(
    accentColor: Color,
    intensity: Float,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "AeroHorizonBreath")
    val breathPhase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 6000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "horizonPhase",
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val breath = 0.5f + 0.5f * sin((breathPhase - 0.5f) * PI).toFloat()

        // 1. Subtle deep horizon radial bloom centered slightly below viewport midpoint
        val bloomRadius = maxOf(w, h) * (0.56f + breath * 0.04f)
        val bloomCenter = Offset(w * 0.5f, h * 0.58f)
        val coreAlpha = (intensity * (0.85f + 0.25f * breath)).coerceIn(0.03f, 0.26f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    accentColor.copy(alpha = coreAlpha),
                    accentColor.copy(alpha = coreAlpha * 0.28f),
                    Color.Transparent,
                ),
                center = bloomCenter,
                radius = bloomRadius,
            ),
            radius = bloomRadius,
            center = bloomCenter,
        )

        // 2. Whisper-faint atmospheric floor sheen near bottom command bay
        val floorCenter = Offset(w * 0.5f, h * 0.96f)
        val floorRadius = w * 0.72f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    accentColor.copy(alpha = coreAlpha * 0.45f),
                    Color.Transparent,
                ),
                center = floorCenter,
                radius = floorRadius,
            ),
            radius = floorRadius,
            center = floorCenter,
        )

        // 3. Delicate horizontal avionics datum hairline across center optical plane
        val meridianY = h * 0.56f
        drawLine(
            brush = Brush.horizontalGradient(
                colors = listOf(
                    Color.Transparent,
                    Color.White.copy(alpha = 0.045f),
                    Color.White.copy(alpha = 0.075f),
                    Color.White.copy(alpha = 0.045f),
                    Color.Transparent,
                ),
            ),
            start = Offset(24.dp.toPx(), meridianY),
            end = Offset(w - 24.dp.toPx(), meridianY),
            strokeWidth = 1.dp.toPx(),
        )

        // 4. Precision optical viewfinder corner ticks (10dp L-brackets, whisper-subtle)
        val padX = 18.dp.toPx()
        val padTop = 122.dp.toPx()
        val padBottom = 166.dp.toPx()
        val tick = 9.dp.toPx()
        val tickColor = Color.White.copy(alpha = 0.11f)
        val sw = 1.dp.toPx()

        if (h > padTop + padBottom + 120.dp.toPx()) {
            // Top-left
            drawLine(tickColor, Offset(padX, padTop), Offset(padX + tick, padTop), sw)
            drawLine(tickColor, Offset(padX, padTop), Offset(padX, padTop + tick), sw)
            // Top-right
            drawLine(tickColor, Offset(w - padX - tick, padTop), Offset(w - padX, padTop), sw)
            drawLine(tickColor, Offset(w - padX, padTop), Offset(w - padX, padTop + tick), sw)
            // Bottom-left
            val by = h - padBottom
            drawLine(tickColor, Offset(padX, by), Offset(padX + tick, by), sw)
            drawLine(tickColor, Offset(padX, by - tick), Offset(padX, by), sw)
            // Bottom-right
            drawLine(tickColor, Offset(w - padX - tick, by), Offset(w - padX, by), sw)
            drawLine(tickColor, Offset(w - padX, by - tick), Offset(w - padX, by), sw)
        }
    }
}
