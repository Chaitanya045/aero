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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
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
import androidx.compose.ui.text.input.ImeAction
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
                    drawRoundRect(
                        color = bottomEdge,
                        topLeft = Offset(depthPx, depthPx),
                        size = Size(faceW, faceH),
                        cornerRadius = CornerRadius(r, r),
                    )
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
 * Obsidian card: #0E0E10 fill, 1dp #222226 border, 16dp radius, 16dp padding.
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
 * Single centered flagship Hero Voice Orb:
 * - 120dp breathing outer halo with concentric hairline rings and radial state glow.
 * - 68dp tactile white CRED NeoPOP circular core with 3dp #52525B offset plinth & press shift.
 * - Dark #000000 vector Mic idle -> live animated 5-bar waveform when recording ->
 *   Crimson #EE4D37 core with crisp white Stop square while Thinking / Acting / Guiding.
 */
@Composable
fun AeroHeroOrb(
    state: AgentState,
    micRms: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val isVoiceRecording = (state as? AgentState.Listening)?.isMicActive == true
    val isRunning = state is AgentState.Thinking ||
        state is AgentState.Acting ||
        state is AgentState.Guiding
    val isActive = isVoiceRecording || isRunning || state is AgentState.AwaitingConfirm

    val targetAccent = when (state) {
        is AgentState.Idle -> AeroColors.AccentListening
        is AgentState.Listening -> if (state.isMicActive) AeroColors.AccentListening else AeroColors.AccentActing
        is AgentState.Thinking -> AeroColors.AccentThinking
        is AgentState.Acting -> AeroColors.AccentActing
        is AgentState.Guiding -> AeroColors.AccentListening
        is AgentState.AwaitingConfirm -> AeroColors.AccentConfirm
        is AgentState.SecurePaused, is AgentState.UserOverride -> AeroColors.AccentDanger
    }

    val accent by animateColorAsState(
        targetValue = targetAccent,
        animationSpec = tween(durationMillis = 280),
        label = "hero_orb_accent",
    )

    val coreFill by animateColorAsState(
        targetValue = when {
            isRunning -> AeroColors.AccentDanger
            state is AgentState.AwaitingConfirm -> AeroColors.AccentConfirm
            else -> AeroColors.PrimaryFill
        },
        animationSpec = tween(durationMillis = 220),
        label = "hero_orb_fill",
    )

    val plinthColor by animateColorAsState(
        targetValue = when {
            isRunning -> AeroColors.DangerPlinthBottom
            state is AgentState.AwaitingConfirm -> AeroColors.AmberPlinthBottom
            else -> AeroColors.PlinthEdgeBottom
        },
        animationSpec = tween(durationMillis = 220),
        label = "hero_orb_plinth",
    )

    val iconTint by animateColorAsState(
        targetValue = if (isRunning) AeroColors.TextPrimary else AeroColors.PrimaryOnFill,
        animationSpec = tween(durationMillis = 220),
        label = "hero_orb_tint",
    )

    val pressShift by animateDpAsState(
        targetValue = if (isPressed) 2.dp else 0.dp,
        animationSpec = tween(durationMillis = 70),
        label = "hero_orb_press",
    )

    val infiniteTransition = rememberInfiniteTransition(label = "hero_orb_breath")
    val pulsePhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "hero_pulse_phase",
    )

    val smoothRms by animateFloatAsState(
        targetValue = if (isVoiceRecording) micRms.coerceIn(0f, 1f) else 0f,
        animationSpec = tween(durationMillis = 85, easing = FastOutSlowInEasing),
        label = "hero_smooth_rms",
    )

    val orbDescription = when {
        isVoiceRecording -> "Finish and send voice command"
        isRunning -> "Stop AERO operator"
        else -> "Speak to AERO"
    }

    val plinthDepth = 3.dp

    Box(
        modifier = modifier
            .size(120.dp)
            .semantics { contentDescription = orbDescription }
            .clickable(
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        // Concentric breathing hairline rings + soft radial halo
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val coreRadius = 34.dp.toPx()
            val breath = 0.5f + 0.5f * sin(pulsePhase * 2.0 * PI).toFloat()
            val rmsBoost = if (isVoiceRecording) smoothRms * 12.dp.toPx() else 0f

            val glowRadius = (coreRadius + 24.dp.toPx() + breath * 4.dp.toPx() + rmsBoost)
                .coerceAtMost(size.minDimension / 2f)
            val glowAlpha = when {
                isVoiceRecording -> 0.28f + smoothRms * 0.18f
                isRunning -> 0.24f + breath * 0.08f
                isActive -> 0.18f + breath * 0.06f
                else -> 0.07f + breath * 0.04f
            }

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        accent.copy(alpha = glowAlpha),
                        accent.copy(alpha = 0f),
                    ),
                    center = center,
                    radius = glowRadius.coerceAtLeast(coreRadius + 4f),
                ),
                radius = glowRadius,
                center = center,
            )

            // Outer concentric hairline ring
            val outerRingR = (coreRadius + 20.dp.toPx() + breath * 2.dp.toPx() + rmsBoost * 0.45f)
                .coerceAtMost(size.minDimension / 2f - 1.dp.toPx())
            drawCircle(
                color = accent.copy(alpha = if (isActive) 0.22f + breath * 0.12f else 0.10f),
                radius = outerRingR,
                center = center,
                style = Stroke(width = 1.dp.toPx()),
            )

            // Inner concentric hairline ring
            val innerRingR = (coreRadius + 10.dp.toPx() + breath * 1.2.dp.toPx() + rmsBoost * 0.25f)
                .coerceAtMost(size.minDimension / 2f - 1.dp.toPx())
            drawCircle(
                color = accent.copy(alpha = if (isActive) 0.42f + breath * 0.16f else 0.18f),
                radius = innerRingR,
                center = center,
                style = Stroke(width = 1.dp.toPx()),
            )
        }

        // Tactile 68dp NeoPOP Circular Core with 3dp offset plinth
        Box(
            modifier = Modifier.size(68.dp + plinthDepth),
            contentAlignment = Alignment.TopStart,
        ) {
            // Circular NeoPOP Plinth slab
            Box(
                modifier = Modifier
                    .size(68.dp)
                    .offset(x = plinthDepth, y = plinthDepth)
                    .clip(CircleShape)
                    .background(plinthColor),
            )

            // Foreground tactile circular face
            Box(
                modifier = Modifier
                    .size(68.dp)
                    .offset(x = pressShift, y = pressShift)
                    .clip(CircleShape)
                    .background(coreFill)
                    .border(
                        width = 1.dp,
                        color = if (isRunning) Color(0xFFFF7A66) else Color.White,
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    isVoiceRecording -> {
                        // Live animated 5-bar audio waveform inside the white orb core
                        Canvas(
                            modifier = Modifier
                                .width(28.dp)
                                .height(24.dp),
                        ) {
                            val barCount = 5
                            val barWidth = 3.2.dp.toPx()
                            val gap = (size.width - barCount * barWidth) / (barCount - 1)
                            val centerIdx = (barCount - 1) / 2f
                            val minH = 5.dp.toPx()
                            val maxH = size.height

                            for (i in 0 until barCount) {
                                val distNorm = 1f - (abs(i - centerIdx) / centerIdx) * 0.45f
                                val wave = 0.5f + 0.5f * sin((pulsePhase * 4.0 * PI) + i * 1.15).toFloat()
                                val energy = (0.28f + smoothRms * 0.85f).coerceIn(0.28f, 1f)
                                val amp = (energy * distNorm * (0.42f + 0.58f * wave)).coerceIn(0.15f, 1f)
                                val h = minH + (maxH - minH) * amp
                                val x = i * (barWidth + gap)
                                val y = (size.height - h) / 2f
                                drawRoundRect(
                                    color = AeroColors.PrimaryOnFill,
                                    topLeft = Offset(x, y),
                                    size = Size(barWidth, h),
                                    cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
                                )
                            }
                        }
                    }

                    isRunning -> {
                        Icon(
                            imageVector = AeroIcons.Stop,
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(22.dp),
                        )
                    }

                    state is AgentState.AwaitingConfirm -> {
                        Icon(
                            imageVector = AeroIcons.Shield,
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(26.dp),
                        )
                    }

                    else -> {
                        Icon(
                            imageVector = AeroIcons.Mic,
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(26.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Tactile CRED NeoPOP Command Plinth Bar:
 * #111113 surface, 1dp #2C2C30 border, crisp 3dp #26262A right+bottom offset plinth,
 * 10dp radius, 52dp face height, clean BasicTextField + 34dp white rounded-square Send button.
 */
@Composable
fun AeroNeoPopCommandBar(
    value: String,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "Type a command...",
) {
    var inputFocused by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    val plinthDepth = 3.dp
    val cornerRadius = AeroRadius.RadiusMd
    val shape = RoundedCornerShape(cornerRadius)
    val sendActive = value.isNotBlank()

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp + plinthDepth)
            .drawBehind {
                val depthPx = plinthDepth.toPx()
                val r = cornerRadius.toPx()
                val faceW = size.width - depthPx
                val faceH = size.height - depthPx
                drawRoundRect(
                    color = AeroColors.DarkPlinthRight,
                    topLeft = Offset(depthPx, depthPx),
                    size = Size(faceW, faceH),
                    cornerRadius = CornerRadius(r, r),
                )
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(end = plinthDepth, bottom = plinthDepth)
                .clip(shape)
                .background(AeroColors.BgCommandPlinth)
                .border(
                    width = 1.dp,
                    color = if (inputFocused) AeroColors.BorderCrisp else AeroColors.BorderCommand,
                    shape = shape,
                )
                .padding(start = AeroSpace.Space16, end = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = AeroType.body,
                        color = AeroColors.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = AeroType.body.copy(color = AeroColors.TextPrimary),
                    cursorBrush = SolidColor(AeroColors.AccentListening),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { onSubmit() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { inputFocused = it.isFocused },
                )
            }

            Spacer(Modifier.width(AeroSpace.Space8))

            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (sendActive) AeroColors.PrimaryFill else AeroColors.BgSurface2)
                    .border(
                        width = 1.dp,
                        color = if (sendActive) Color.White else AeroColors.BorderSubtle,
                        shape = RoundedCornerShape(8.dp),
                    )
                    .semantics { contentDescription = "Run" }
                    .clickable(role = Role.Button) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSubmit()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Send,
                    contentDescription = null,
                    tint = if (sendActive) AeroColors.PrimaryOnFill else AeroColors.TextMuted,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/**
 * Obsidian 48dp segmented control track (#0E0E10, 1dp #222226, 12dp radius, 4dp padding)
 * with crisp white active pill (#FAFAFA fill + #000000 bold text).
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
            .background(AeroColors.BgSurface2)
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
                                else AeroColors.BgSurface1,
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
 * Crisp dot + ALL-CAPS mono state badge.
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
