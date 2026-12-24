package com.skydive.mobile.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.SessionSnapshot
import com.skydive.mobile.ui.theme.AeroColors
import com.skydive.mobile.ui.theme.AeroRadius
import com.skydive.mobile.ui.theme.AeroSpace
import com.skydive.mobile.ui.theme.AeroType
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

enum class NeoPopVariant {
    PRIMARY,
    OBSIDIAN,
    DANGER,
    EMERALD,
    AMBER,
}

/**
 * Tactile CRED NeoPOP button with 3dp extruded right & bottom 3D plinth,
 * +2dp press translation, sharp 10dp radius, and subtle haptic feedback.
 */
@Composable
fun AeroNeoPopButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: NeoPopVariant = NeoPopVariant.PRIMARY,
    icon: ImageVector? = null,
    height: Dp = 52.dp,
    enabled: Boolean = true,
    contentDescriptionText: String? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val haptic = LocalHapticFeedback.current

    val pressShift by animateDpAsState(
        targetValue = if (isPressed && enabled) 2.dp else 0.dp,
        animationSpec = tween(durationMillis = 70),
        label = "neopop_shift",
    )

    val (fill, contentColor, borderColor, rightEdge, bottomEdge) = when (variant) {
        NeoPopVariant.PRIMARY -> NeoPopPalette(
            fill = AeroColors.PrimaryFill,
            content = AeroColors.PrimaryOnFill,
            border = Color.White,
            rightEdge = AeroColors.PlinthEdgeRight,
            bottomEdge = AeroColors.PlinthEdgeBottom,
        )

        NeoPopVariant.OBSIDIAN -> NeoPopPalette(
            fill = AeroColors.BgSurface2,
            content = AeroColors.TextPrimary,
            border = AeroColors.BorderSubtle,
            rightEdge = AeroColors.DarkPlinthRight,
            bottomEdge = AeroColors.DarkPlinthBottom,
        )

        NeoPopVariant.DANGER -> NeoPopPalette(
            fill = AeroColors.AccentDanger,
            content = AeroColors.TextPrimary,
            border = Color(0xFFFF7A66),
            rightEdge = AeroColors.DangerPlinthRight,
            bottomEdge = AeroColors.DangerPlinthBottom,
        )

        NeoPopVariant.EMERALD -> NeoPopPalette(
            fill = AeroColors.AccentActing,
            content = AeroColors.PrimaryOnFill,
            border = Color(0xFF34D399),
            rightEdge = AeroColors.EmeraldPlinthRight,
            bottomEdge = AeroColors.EmeraldPlinthBottom,
        )

        NeoPopVariant.AMBER -> NeoPopPalette(
            fill = AeroColors.AccentConfirm,
            content = AeroColors.PrimaryOnFill,
            border = Color(0xFFFBBF24),
            rightEdge = AeroColors.AmberPlinthRight,
            bottomEdge = AeroColors.AmberPlinthBottom,
        )
    }

    val effectiveFill = if (enabled) fill else AeroColors.BgSurface2
    val effectiveContent = if (enabled) contentColor else AeroColors.TextMuted
    val effectiveBorder = if (enabled) borderColor else AeroColors.BorderSubtle
    val plinthDepth = 3.dp
    val cornerRadius = AeroRadius.RadiusMd
    val shape = RoundedCornerShape(cornerRadius)

    Box(
        modifier = modifier
            .height(height + plinthDepth)
            .semantics(mergeDescendants = true) {
                if (contentDescriptionText != null) {
                    contentDescription = contentDescriptionText
                }
            }
            .drawBehind {
                val depthPx = plinthDepth.toPx()
                val shiftPx = pressShift.toPx()
                val r = cornerRadius.toPx()
                val faceW = size.width - depthPx
                val faceH = size.height - depthPx

                if (enabled) {
                    // Bottom extruded plinth slab
                    drawRoundRect(
                        color = bottomEdge,
                        topLeft = Offset(depthPx, depthPx),
                        size = Size(faceW, faceH),
                        cornerRadius = CornerRadius(r, r),
                    )
                    // Right extruded edge bevel (slightly offset upward to create 2-tone CRED edge)
                    drawRoundRect(
                        color = rightEdge,
                        topLeft = Offset(depthPx, shiftPx + depthPx * 0.45f),
                        size = Size(faceW, (faceH - depthPx * 0.45f).coerceAtLeast(0f)),
                        cornerRadius = CornerRadius(r, r),
                    )
                }
            }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
    ) {
        // Tactile foreground face
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(end = plinthDepth, bottom = plinthDepth)
                .offset(x = pressShift, y = pressShift)
                .clip(shape)
                .background(effectiveFill)
                .border(BorderStroke(1.dp, effectiveBorder), shape)
                .drawBehind {
                    if (variant == NeoPopVariant.OBSIDIAN && enabled) {
                        drawLine(
                            color = AeroColors.BorderHighlight,
                            start = Offset(cornerRadius.toPx(), 1f),
                            end = Offset(size.width - cornerRadius.toPx(), 1f),
                            strokeWidth = 1.dp.toPx(),
                        )
                    }
                }
                .padding(horizontal = AeroSpace.Space16),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = effectiveContent,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(AeroSpace.Space8))
            }
            Text(
                text = text,
                style = AeroType.button,
                color = effectiveContent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private data class NeoPopPalette(
    val fill: Color,
    val content: Color,
    val border: Color,
    val rightEdge: Color,
    val bottomEdge: Color,
)

/**
 * shadcn-style obsidian card: #141416 fill, 1dp #27272A border, 16dp radius, 16dp padding.
 */
@Composable
fun AeroCard(
    modifier: Modifier = Modifier,
    backgroundColor: Color = AeroColors.BgSurface1,
    borderColor: Color = AeroColors.BorderSubtle,
    contentPadding: PaddingValues = PaddingValues(AeroSpace.Space16),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(AeroRadius.RadiusLg)
    val clickModifier = if (onClick != null) {
        Modifier
            .clip(shape)
            .clickable(onClick = onClick)
    } else {
        Modifier
    }

    Surface(
        modifier = modifier.then(clickModifier),
        shape = shape,
        color = backgroundColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content,
        )
    }
}

/**
 * Precision geometric AERO Delta 'A' emblem with luminous cyan core dot.
 */
@Composable
fun AeroDeltaMark(
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    strokeColor: Color = AeroColors.TextPrimary,
    coreColor: Color = AeroColors.AccentListening,
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val strokeW = w * 0.115f

        val deltaPath = Path().apply {
            moveTo(w * 0.16f, h * 0.84f)
            lineTo(w * 0.50f, h * 0.14f)
            lineTo(w * 0.84f, h * 0.84f)
        }
        drawPath(
            path = deltaPath,
            color = strokeColor,
            style = Stroke(
                width = strokeW,
                cap = StrokeCap.Round,
                join = StrokeJoin.Miter,
            ),
        )

        // Subtle wing ticks framing the core node
        drawLine(
            color = strokeColor.copy(alpha = 0.85f),
            start = Offset(w * 0.31f, h * 0.66f),
            end = Offset(w * 0.40f, h * 0.66f),
            strokeWidth = strokeW * 0.85f,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = strokeColor.copy(alpha = 0.85f),
            start = Offset(w * 0.60f, h * 0.66f),
            end = Offset(w * 0.69f, h * 0.66f),
            strokeWidth = strokeW * 0.85f,
            cap = StrokeCap.Round,
        )

        // Luminous cyan core node
        drawCircle(
            color = coreColor.copy(alpha = 0.28f),
            radius = w * 0.15f,
            center = Offset(w * 0.50f, h * 0.66f),
        )
        drawCircle(
            color = coreColor,
            radius = w * 0.085f,
            center = Offset(w * 0.50f, h * 0.66f),
        )
    }
}

/**
 * 80dp animated Voice Orb with concentric subtle rings, state-colored halo,
 * Material vector icon, and live 12-bar reactive audio waveform driven by [micRms].
 */
@Composable
fun AeroReactiveOrb(
    state: AgentState,
    micRms: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val targetAccent = stateAccentColor(state)
    val accent by animateColorAsState(
        targetValue = targetAccent,
        animationSpec = tween(durationMillis = 280),
        label = "orb_accent",
    )

    val isVoiceRecording = (state as? AgentState.Listening)?.isMicActive == true
    val isActive = state !is AgentState.Idle && !(state is AgentState.Listening && !state.isMicActive)

    val infiniteTransition = rememberInfiniteTransition(label = "orb_pulse")
    val pulsePhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulse_phase",
    )

    val smoothRms by animateFloatAsState(
        targetValue = if (isVoiceRecording) micRms.coerceIn(0f, 1f) else 0f,
        animationSpec = tween(durationMillis = 90, easing = FastOutSlowInEasing),
        label = "smooth_rms",
    )

    val orbIcon: ImageVector = when (state) {
        is AgentState.Listening -> AeroIcons.Mic
        is AgentState.Thinking -> AeroIcons.AutoAwesome
        is AgentState.Acting -> AeroIcons.Bolt
        is AgentState.Guiding -> AeroIcons.TouchApp
        is AgentState.AwaitingConfirm -> AeroIcons.Shield
        is AgentState.SecurePaused, is AgentState.UserOverride -> AeroIcons.Stop
        is AgentState.Idle -> AeroIcons.Mic
    }

    val orbDescription = when {
        isVoiceRecording -> "Finish and send voice command"
        state is AgentState.Thinking || state is AgentState.Acting || state is AgentState.Guiding -> "Stop AERO operator"
        else -> "Speak to AERO"
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(112.dp)
                .semantics { contentDescription = orbDescription }
                .clickable(
                    role = Role.Button,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                },
            contentAlignment = Alignment.Center,
        ) {
            // Concentric halo rings
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val coreRadius = 40.dp.toPx()
                val breath = 0.5f + 0.5f * sin(pulsePhase * 2.0 * PI).toFloat()
                val rmsBoost = if (isVoiceRecording) smoothRms * 12.dp.toPx() else 0f

                // Outer diffuse glow ring
                val outerRadius = coreRadius + 12.dp.toPx() + (if (isActive) breath * 4.dp.toPx() else 0f) + rmsBoost
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            accent.copy(alpha = if (isActive) 0.22f + smoothRms * 0.16f else 0.08f),
                            accent.copy(alpha = 0f),
                        ),
                        center = center,
                        radius = outerRadius.coerceAtLeast(coreRadius + 4f),
                    ),
                    radius = outerRadius,
                    center = center,
                )

                // Crisp outer hairline ring
                drawCircle(
                    color = accent.copy(alpha = if (isActive) 0.28f + breath * 0.18f else 0.12f),
                    radius = coreRadius + 10.dp.toPx() + rmsBoost * 0.6f,
                    center = center,
                    style = Stroke(width = 1.dp.toPx()),
                )

                // Mid hairline ring
                drawCircle(
                    color = accent.copy(alpha = if (isActive) 0.48f else 0.22f),
                    radius = coreRadius + 5.dp.toPx() + rmsBoost * 0.3f,
                    center = center,
                    style = Stroke(width = 1.dp.toPx()),
                )
            }

            // 80dp Obsidian Core
            Box(
                modifier = Modifier
                    .size(80.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                AeroColors.BgSurface2,
                                AeroColors.BgCanvas,
                            ),
                        ),
                    )
                    .border(
                        width = if (isActive) 2.dp else 1.5.dp,
                        color = if (isActive) accent else AeroColors.BorderCrisp,
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = orbIcon,
                    contentDescription = null,
                    tint = if (isActive) accent else AeroColors.TextPrimary,
                    modifier = Modifier.size(30.dp),
                )
            }
        }

        Spacer(Modifier.height(AeroSpace.Space8))

        // 12-bar reactive audio waveform
        Canvas(
            modifier = Modifier
                .width(128.dp)
                .height(20.dp),
        ) {
            val barCount = 12
            val barWidth = 3.dp.toPx()
            val totalBarsWidth = barCount * barWidth
            val gap = (size.width - totalBarsWidth) / (barCount - 1)
            val centerIndex = (barCount - 1) / 2f
            val minBarH = 3.dp.toPx()
            val maxBarH = size.height

            for (i in 0 until barCount) {
                val distNorm = 1f - (abs(i - centerIndex) / centerIndex) * 0.65f
                val wave = 0.5f + 0.5f * sin((pulsePhase * 2.0 * PI) + i * 0.65).toFloat()
                val amplitude = when {
                    isVoiceRecording -> {
                        val energy = (0.18f + smoothRms * 0.92f).coerceIn(0.18f, 1f)
                        energy * distNorm * (0.45f + 0.55f * wave)
                    }

                    state is AgentState.Thinking || state is AgentState.Acting -> {
                        0.32f * distNorm * (0.35f + 0.65f * wave)
                    }

                    else -> 0.08f * distNorm
                }
                val h = (minBarH + (maxBarH - minBarH) * amplitude).coerceIn(minBarH, maxBarH)
                val x = i * (barWidth + gap)
                val y = (size.height - h) / 2f
                drawRoundRect(
                    color = if (isActive) accent.copy(alpha = 0.55f + 0.45f * amplitude) else AeroColors.BorderCrisp,
                    topLeft = Offset(x, y),
                    size = Size(barWidth, h),
                    cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
                )
            }
        }
    }
}

/**
 * shadcn-style 48dp segmented control track (#141416, 1dp #27272A, 12dp radius, 4dp padding)
 * with crisp white active pill (#FAFAFA fill + #0D0D0D bold text).
 */
@Composable
fun <T> AeroSegmentedControl(
    items: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    badgeFor: ((T) -> String?)? = null,
) {
    val trackShape = RoundedCornerShape(12.dp)
    val pillShape = RoundedCornerShape(AeroRadius.RadiusMd)
    val haptic = LocalHapticFeedback.current

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(AeroSpace.TouchTarget)
            .clip(trackShape)
            .background(AeroColors.BgSurface1)
            .border(BorderStroke(1.dp, AeroColors.BorderSubtle), trackShape)
            .padding(AeroSpace.Space4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space4),
    ) {
        items.forEach { (value, label) ->
            val isSelected = value == selected
            val pillColor by animateColorAsState(
                targetValue = if (isSelected) AeroColors.PrimaryFill else Color.Transparent,
                animationSpec = tween(160),
                label = "seg_fill",
            )
            val textColor by animateColorAsState(
                targetValue = if (isSelected) AeroColors.PrimaryOnFill else AeroColors.TextSecondary,
                animationSpec = tween(160),
                label = "seg_text",
            )
            val badge = badgeFor?.invoke(value)

            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(pillShape)
                    .background(pillColor)
                    .clickable(role = Role.Tab) {
                        if (!isSelected) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelect(value)
                        }
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = label,
                    style = AeroType.bodyMedium.copy(
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        fontSize = 13.sp,
                    ),
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!badge.isNullOrBlank()) {
                    Spacer(Modifier.width(AeroSpace.Space4))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(AeroRadius.RadiusSm))
                            .background(
                                if (isSelected) AeroColors.BgCanvas.copy(alpha = 0.14f)
                                else AeroColors.BgSurface2,
                            )
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = badge,
                            style = AeroType.mono.copy(fontSize = 10.sp),
                            color = textColor,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Crisp dot + ALL-CAPS mono state badge for the top bar.
 */
@Composable
fun AeroStatusPill(
    snapshot: SessionSnapshot,
    modifier: Modifier = Modifier,
) {
    val (label, dotColor) = when (val st = snapshot.state) {
        is AgentState.Listening -> {
            when {
                st.isMicActive -> "LISTENING" to AeroColors.AccentListening
                snapshot.steps.isNotEmpty() || st.caption.contains("done", ignoreCase = true) -> {
                    "DONE" to AeroColors.AccentActing
                }

                snapshot.accessibilityConnected -> "ARMED" to AeroColors.AccentActing
                else -> "SETUP" to AeroColors.AccentConfirm
            }
        }
        is AgentState.Thinking -> {
            val txt = if (st.maxSteps > 1) "STEP ${st.stepIndex}/${st.maxSteps}" else "THINKING"
            txt to AeroColors.AccentThinking
        }

        is AgentState.Acting -> {
            val txt = if (st.maxSteps > 1) "STEP ${st.stepIndex}/${st.maxSteps}" else "ACTING"
            txt to AeroColors.AccentActing
        }

        is AgentState.Guiding -> "GUIDING" to AeroColors.AccentListening
        is AgentState.AwaitingConfirm -> "CONFIRM" to AeroColors.AccentConfirm
        is AgentState.SecurePaused -> "PRIVATE" to AeroColors.AccentDanger
        is AgentState.UserOverride -> "PAUSED" to AeroColors.AccentDanger
        is AgentState.Idle -> {
            if (snapshot.accessibilityConnected) {
                "ARMED" to AeroColors.AccentActing
            } else {
                "SETUP" to AeroColors.AccentConfirm
            }
        }
    }

    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier = modifier
            .clip(shape)
            .background(AeroColors.BgSurface1)
            .border(BorderStroke(1.dp, dotColor.copy(alpha = 0.45f)), shape)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = AeroType.mono,
            color = AeroColors.TextPrimary,
            maxLines = 1,
        )
    }
}

fun stateAccentColor(state: AgentState): Color = when (state) {
    is AgentState.Idle -> AeroColors.TextPrimary
    is AgentState.Listening -> if (state.isMicActive) AeroColors.AccentListening else AeroColors.AccentActing
    is AgentState.Thinking -> AeroColors.AccentThinking
    is AgentState.Acting -> AeroColors.AccentActing
    is AgentState.Guiding -> AeroColors.AccentListening
    is AgentState.AwaitingConfirm -> AeroColors.AccentConfirm
    is AgentState.SecurePaused, is AgentState.UserOverride -> AeroColors.AccentDanger
}
