package com.skydive.mobile.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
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
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.SessionSnapshot
import com.skydive.mobile.ui.theme.AeroColors
import com.skydive.mobile.ui.theme.AeroSpace
import com.skydive.mobile.ui.theme.AeroType
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * HSL auto-shading math with the 0.30 lightness flip:
 * - Light / saturated faces (L >= 0.30): right = L - 0.10, bottom = L - 0.20
 * - Dark obsidian faces (L < 0.30): right = L + 0.20, bottom = L + 0.10 (rim-lit bevels)
 */
object NeoPopColors {
    fun horizontalBevel(surface: Color): Color =
        adjustLightness(surface, darkDelta = +0.20f, lightDelta = -0.10f)

    fun verticalBevel(surface: Color): Color =
        adjustLightness(surface, darkDelta = +0.10f, lightDelta = -0.20f)

    fun bottomShimmer(topShimmer: Color): Color =
        topShimmer.copy(alpha = 0x1A / 255f)

    private fun adjustLightness(color: Color, darkDelta: Float, lightDelta: Float): Color {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(color.toArgb(), hsl)
        hsl[2] = (hsl[2] + if (hsl[2] >= 0.30f) lightDelta else darkDelta).coerceIn(0f, 1f)
        return Color(ColorUtils.HSLToColor(hsl))
    }
}

/**
 * Draws an authentic 5-plane 45-degree mitered 3D beveled polygon surface:
 * main face + right bevel + bottom bevel + recessed top/left cavities revealed on press.
 */
fun DrawScope.drawNeoPopBeveledSurface(
    surfaceColor: Color,
    depthPx: Float,
    pressFraction: Float = 0f,
    rightColor: Color = NeoPopColors.horizontalBevel(surfaceColor),
    bottomColor: Color = NeoPopColors.verticalBevel(surfaceColor),
    topCavityColor: Color = Color(0xFF060709),
    leftCavityColor: Color = Color(0xFF0A0C10),
    showRight: Boolean = true,
    showBottom: Boolean = true,
    borderColor: Color? = null,
    borderWidthPx: Float = 1f,
    specularTopColor: Color? = null,
    isStrokedPlunk: Boolean = false,
) {
    val w = size.width
    val h = size.height
    val d = depthPx.coerceAtLeast(0f)
    if (w <= d || h <= d) return

    val rw = if (showRight) w - d else w
    val rh = if (showBottom) h - d else h
    val dx = pressFraction * d
    val dy = pressFraction * d

    val mainPath = Path().apply {
        moveTo(0f, 0f)
        lineTo(rw, 0f)
        lineTo(rw, rh)
        lineTo(0f, rh)
        close()
    }
    val rightBevel = Path().apply {
        moveTo(rw, 0f)
        lineTo(rw + d, d)
        lineTo(rw + d, rh + d)
        lineTo(rw, rh)
        close()
    }
    val bottomBevel = Path().apply {
        moveTo(0f, rh)
        lineTo(rw, rh)
        lineTo(rw + d, rh + d)
        lineTo(d, rh + d)
        close()
    }
    val topCavity = Path().apply {
        moveTo(0f, 0f)
        lineTo(rw, 0f)
        lineTo(rw + d, d)
        lineTo(d, d)
        close()
    }
    val leftCavity = Path().apply {
        moveTo(0f, rh)
        lineTo(0f, 0f)
        lineTo(d, d)
        lineTo(d, rh + d)
        close()
    }

    clipRect(0f, 0f, if (showRight) w else rw, if (showBottom) h else rh) {
        if (pressFraction > 0.01f) {
            if (leftCavityColor != Color.Transparent) drawPath(leftCavity, leftCavityColor)
            if (topCavityColor != Color.Transparent) drawPath(topCavity, topCavityColor)
        }

        translate(left = dx, top = dy) {
            if (showRight && d > 0f) drawPath(rightBevel, rightColor)
            if (showBottom && d > 0f) drawPath(bottomBevel, bottomColor)
            drawPath(mainPath, surfaceColor)

            if (specularTopColor != null) {
                drawLine(
                    color = specularTopColor,
                    start = Offset(0f, borderWidthPx),
                    end = Offset(rw, borderWidthPx),
                    strokeWidth = borderWidthPx,
                )
            }

            if (borderColor != null) {
                val half = borderWidthPx / 2f
                drawRect(
                    color = borderColor,
                    topLeft = Offset(half, half),
                    size = Size(rw - borderWidthPx, rh - borderWidthPx),
                    style = Stroke(width = borderWidthPx),
                )
                if (isStrokedPlunk && showRight && showBottom && d > 0f) {
                    val sqrt2 = sqrt(2f)
                    val slantW = borderWidthPx * (1f - pressFraction) + pressFraction * borderWidthPx / sqrt2
                    val off = slantW / (2f * sqrt2)
                    drawLine(borderColor, Offset(rw - off, off), Offset(rw + d - off, d + off), slantW)
                    drawLine(borderColor, Offset(d + off, rh + d - off), Offset(off, rh - off), slantW)
                }
            }
        }

        if (isStrokedPlunk && borderColor != null && d > 0f) {
            val half = borderWidthPx / 2f
            if (showRight) {
                drawLine(borderColor, Offset(rw + d - half, d), Offset(rw + d - half, rh + d), borderWidthPx)
            }
            if (showBottom) {
                drawLine(borderColor, Offset(d, rh + d - half), Offset(rw + d, rh + d - half), borderWidthPx)
            }
        }
    }
}

enum class NeoPopVariant {
    PRIMARY,
    OBSIDIAN,
    DANGER,
    EMERALD,
    AMBER,
}

/**
 * Razor-sharp 0dp tactile beveled button with true 45-degree mitered 3D polygons,
 * 50ms plunge + spring rebound (0.68 / 950), dual-edge haptics, and optional subtle sheen.
 */
@Composable
fun AeroNeoPopButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: NeoPopVariant = NeoPopVariant.PRIMARY,
    icon: ImageVector? = null,
    height: Dp = 50.dp,
    enabled: Boolean = true,
    shimmerEnabled: Boolean = false,
    contentDescriptionText: String? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val view = LocalView.current

    val pressFraction = remember { Animatable(0f) }
    var wasPressed by remember { mutableStateOf(false) }

    LaunchedEffect(isPressed, enabled) {
        if (isPressed && enabled) {
            wasPressed = true
            AeroHaptics.buttonDown(view)
            pressFraction.animateTo(1f, tween(durationMillis = 50, easing = FastOutSlowInEasing))
        } else {
            if (wasPressed) {
                wasPressed = false
                if (enabled) AeroHaptics.buttonUp(view)
            }
            pressFraction.animateTo(0f, AeroButtonReleaseSpring)
        }
    }

    val (fill, contentColor, borderColor, specularColor) = when (variant) {
        NeoPopVariant.PRIMARY -> ButtonStyleTokens(
            fill = AeroColors.PrimaryFill,
            content = AeroColors.PrimaryOnFill,
            border = Color.White,
            specular = Color.White,
        )

        NeoPopVariant.OBSIDIAN -> ButtonStyleTokens(
            fill = AeroColors.BgSurface2,
            content = AeroColors.TextPrimary,
            border = AeroColors.BorderCrisp,
            specular = AeroColors.BorderSpecular,
        )

        NeoPopVariant.DANGER -> ButtonStyleTokens(
            fill = AeroColors.AccentDanger,
            content = AeroColors.TextPure,
            border = Color(0xFFFF8573),
            specular = Color.White.copy(alpha = 0.25f),
        )

        NeoPopVariant.EMERALD -> ButtonStyleTokens(
            fill = AeroColors.AccentActing,
            content = AeroColors.PrimaryOnFill,
            border = Color(0xFF4ADE80),
            specular = Color.White.copy(alpha = 0.30f),
        )

        NeoPopVariant.AMBER -> ButtonStyleTokens(
            fill = AeroColors.AccentConfirm,
            content = AeroColors.PrimaryOnFill,
            border = Color(0xFFFBBF24),
            specular = Color.White.copy(alpha = 0.30f),
        )
    }

    val effectiveFill = if (enabled) fill else AeroColors.BgSurface2
    val effectiveContent = if (enabled) contentColor else AeroColors.TextMuted
    val effectiveBorder = if (enabled) borderColor else AeroColors.BorderSubtle
    val depth = 3.dp
    val rightBevel = remember(effectiveFill) { NeoPopColors.horizontalBevel(effectiveFill) }
    val bottomBevel = remember(effectiveFill) { NeoPopColors.verticalBevel(effectiveFill) }

    Box(
        modifier = modifier
            .height(height + depth)
            .semantics(mergeDescendants = true) {
                if (contentDescriptionText != null) {
                    contentDescription = contentDescriptionText
                }
            }
            .drawBehind {
                drawNeoPopBeveledSurface(
                    surfaceColor = effectiveFill,
                    depthPx = if (enabled) depth.toPx() else 0f,
                    pressFraction = pressFraction.value,
                    rightColor = rightBevel,
                    bottomColor = bottomBevel,
                    borderColor = effectiveBorder,
                    borderWidthPx = 1.dp.toPx(),
                    specularTopColor = if (enabled) specularColor else null,
                )
            }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
            ) {
                onClick()
            },
    ) {
        val currentPress = pressFraction.value
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(end = depth, bottom = depth)
                .graphicsLayer {
                    val shiftPx = currentPress * depth.toPx()
                    translationX = shiftPx
                    translationY = shiftPx
                }
                .then(
                    if (shimmerEnabled && enabled) {
                        Modifier.neoPopShimmer(
                            shimmerColor = if (variant == NeoPopVariant.PRIMARY) {
                                AeroColors.ShimmerLightFace
                            } else {
                                AeroColors.ShimmerMetallic
                            },
                            shimmerWidth = 32.dp,
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = AeroSpace.Space12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = effectiveContent,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = text,
                style = AeroType.button.copy(fontSize = 11.5.sp, letterSpacing = 0.08.sp),
                color = effectiveContent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private data class ButtonStyleTokens(
    val fill: Color,
    val content: Color,
    val border: Color,
    val specular: Color,
)

/**
 * Razor-sharp 0dp stepped obsidian architectural card with 1dp border and top specular edge.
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
    val clickModifier = if (onClick != null) {
        Modifier.clickable(onClick = onClick)
    } else {
        Modifier
    }

    Surface(
        modifier = modifier
            .then(clickModifier)
            .drawBehind {
                drawLine(
                    color = AeroColors.BorderHighlight,
                    start = Offset(0f, 1.dp.toPx()),
                    end = Offset(size.width, 1.dp.toPx()),
                    strokeWidth = 1.dp.toPx(),
                )
            },
        shape = RectangleShape,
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
 * Razor-sharp 0dp machined mechanical toggle switch (44dp x 24dp):
 * Spring-gliding 18dp square thumb with centered 6dp glowing status pip and dual-edge haptics.
 */
@Composable
fun AeroToggle(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    accentColor: Color = AeroColors.AccentActing,
    contentDescriptionText: String? = null,
) {
    val view = LocalView.current
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 20.dp else 0.dp,
        animationSpec = AeroMechanicalSpring,
        label = "aero_toggle_thumb",
    )
    val trackColor by animateColorAsState(
        targetValue = if (checked) AeroColors.ToggleTrackOn else AeroColors.ToggleTrackOff,
        animationSpec = tween(180, easing = AeroEaseOut),
        label = "aero_toggle_track",
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) accentColor.copy(alpha = 0.72f) else AeroColors.BorderCrisp,
        animationSpec = tween(180),
        label = "aero_toggle_border",
    )
    val thumbColor by animateColorAsState(
        targetValue = if (checked) accentColor else AeroColors.PrimaryFill,
        animationSpec = tween(180),
        label = "aero_toggle_thumb_color",
    )

    val interactiveModifier = if (onCheckedChange != null) {
        Modifier.toggleable(
            value = checked,
            role = Role.Switch,
            onValueChange = { next ->
                AeroHaptics.toggle(view, next)
                onCheckedChange(next)
            },
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .size(width = 44.dp, height = 24.dp)
            .semantics {
                if (contentDescriptionText != null) {
                    contentDescription = contentDescriptionText
                }
            }
            .then(interactiveModifier)
            .background(trackColor, RectangleShape)
            .border(1.dp, borderColor, RectangleShape)
            .padding(2.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(18.dp)
                .background(thumbColor, RectangleShape),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .background(
                        if (checked) AeroColors.PrimaryOnFill else AeroColors.BgSurface3,
                        RectangleShape,
                    ),
            )
        }
    }
}

/**
 * Floating machined drag notch + 45-degree chamfered trapezoid obsidian top rim for modal sheets.
 */
@Composable
fun AeroSheetTopChrome(
    sheetColor: Color = AeroColors.BgSurface1,
    rimColor: Color = AeroColors.BgSurface3,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics { contentDescription = "Sheet drag handle" },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Floating 56dp x 2dp razor-sharp machined handle bar
        Box(
            modifier = Modifier
                .padding(top = 14.dp, bottom = 12.dp)
                .size(width = 56.dp, height = 2.dp)
                .background(AeroColors.BorderSpecular, RectangleShape),
        )

        // 4dp 45-degree chamfered trapezoid top rim bevel
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp),
        ) {
            val d = size.height
            val w = size.width
            val rim = Path().apply {
                moveTo(d, 0f)
                lineTo(w - d, 0f)
                lineTo(w, d)
                lineTo(0f, d)
                close()
            }
            drawPath(rim, rimColor)
            drawLine(
                color = AeroColors.BorderCrisp,
                start = Offset(d, 0.5f),
                end = Offset(w - d, 0.5f),
                strokeWidth = 1.dp.toPx(),
            )
            // Subtle bottom transition seam into sheet face
            drawLine(
                color = sheetColor,
                start = Offset(0f, d),
                end = Offset(w, d),
                strokeWidth = 1f,
            )
        }
    }
}

/**
 * Precision geometric AERO Delta 'A' emblem with luminous cyan core dot.
 */
@Composable
fun AeroDeltaMark(
    modifier: Modifier = Modifier,
    size: Dp = 22.dp,
    strokeColor: Color = AeroColors.TextPure,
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
                cap = StrokeCap.Square,
                join = StrokeJoin.Miter,
            ),
        )

        drawLine(
            color = strokeColor.copy(alpha = 0.85f),
            start = Offset(w * 0.31f, h * 0.66f),
            end = Offset(w * 0.40f, h * 0.66f),
            strokeWidth = strokeW * 0.85f,
            cap = StrokeCap.Square,
        )
        drawLine(
            color = strokeColor.copy(alpha = 0.85f),
            start = Offset(w * 0.60f, h * 0.66f),
            end = Offset(w * 0.69f, h * 0.66f),
            strokeWidth = strokeW * 0.85f,
            cap = StrokeCap.Square,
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
 * Original AERO Flagship Centerpiece: Living Kinetic Acoustic Radar Core (152dp optical field).
 * - Continuously sweeping hairline orbital specular arc + 4 compass cardinal ticks
 * - Breathing concentric telemetry rings that respond organically to live microphone RMS
 * - Tactile 76dp machined circular core with 3dp solid plinth, 50ms plunge + spring rebound,
 *   dual-edge haptics, subtle metallic top-left catchlight, and live 7-bar reactive equalizer.
 */
@Composable
fun AeroHeroOrb(
    state: AgentState,
    micRms: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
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
        animationSpec = tween(durationMillis = 320, easing = AeroEaseOut),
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
        targetValue = NeoPopColors.verticalBevel(coreFill),
        animationSpec = tween(durationMillis = 220),
        label = "hero_orb_plinth",
    )

    val iconTint by animateColorAsState(
        targetValue = if (isRunning) AeroColors.TextPure else AeroColors.PrimaryOnFill,
        animationSpec = tween(durationMillis = 220),
        label = "hero_orb_tint",
    )

    val pressFraction = remember { Animatable(0f) }
    var wasPressed by remember { mutableStateOf(false) }
    LaunchedEffect(isPressed) {
        if (isPressed) {
            wasPressed = true
            AeroHaptics.buttonDown(view)
            pressFraction.animateTo(1f, tween(durationMillis = 50, easing = FastOutSlowInEasing))
        } else {
            if (wasPressed) {
                wasPressed = false
                AeroHaptics.buttonUp(view)
            }
            pressFraction.animateTo(0f, AeroButtonReleaseSpring)
        }
    }

    val infiniteTransition = rememberInfiniteTransition(label = "hero_radar_motion")
    val pulsePhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "hero_pulse_phase",
    )
    val orbitAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isActive) 3200 else 10500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "hero_orbit_angle",
    )

    val smoothRms by animateFloatAsState(
        targetValue = if (isVoiceRecording) micRms.coerceIn(0f, 1f) else 0f,
        animationSpec = tween(durationMillis = 80, easing = FastOutSlowInEasing),
        label = "hero_smooth_rms",
    )

    val orbDescription = when {
        isVoiceRecording -> "Finish and send voice command"
        isRunning -> "Stop AERO operator"
        else -> "Speak to AERO"
    }

    val plinthDepth = 3.dp
    val coreSize = 74.dp

    Box(
        modifier = modifier
            .size(152.dp)
            .semantics { contentDescription = orbDescription }
            .clickable(
                role = Role.Button,
                interactionSource = interactionSource,
                indication = null,
            ) {
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        // Optical Radar Field: radial aura, concentric rings, cardinal ticks, rotating specular arc
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val coreRadius = (coreSize / 2f).toPx()
            val breath = 0.5f + 0.5f * sin(pulsePhase * 2.0 * PI).toFloat()
            val rmsBoost = if (isVoiceRecording) smoothRms * 12.dp.toPx() else 0f

            // 1. Soft atmospheric radial aura
            val glowRadius = (coreRadius + 34.dp.toPx() + breath * 4.dp.toPx() + rmsBoost)
                .coerceAtMost(size.minDimension / 2f)
            val glowAlpha = when {
                isVoiceRecording -> 0.26f + smoothRms * 0.18f
                isRunning -> 0.22f + breath * 0.08f
                isActive -> 0.16f + breath * 0.06f
                else -> 0.075f + breath * 0.035f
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

            // 2. Outer precision datum ring
            val outerR = (coreRadius + 28.dp.toPx() + breath * 1.5.dp.toPx() + rmsBoost * 0.35f)
                .coerceAtMost(size.minDimension / 2f - 4.dp.toPx())
            drawCircle(
                color = Color.White.copy(alpha = if (isActive) 0.14f else 0.08f),
                radius = outerR,
                center = center,
                style = Stroke(width = 1.dp.toPx()),
            )

            // 3. Four subtle N/E/S/W compass cardinal ticks along outer ring
            val tickLen = 4.dp.toPx()
            val tickColor = Color.White.copy(alpha = if (isActive) 0.32f else 0.18f)
            for (deg in listOf(0.0, 90.0, 180.0, 270.0)) {
                val rad = Math.toRadians(deg)
                val cosA = cos(rad).toFloat()
                val sinA = sin(rad).toFloat()
                drawLine(
                    color = tickColor,
                    start = Offset(center.x + (outerR - tickLen) * cosA, center.y + (outerR - tickLen) * sinA),
                    end = Offset(center.x + (outerR + 2.dp.toPx()) * cosA, center.y + (outerR + 2.dp.toPx()) * sinA),
                    strokeWidth = 1.dp.toPx(),
                )
            }

            // 4. Slow continuously rotating luminous orbital arc along outer datum ring
            rotate(degrees = orbitAngle, pivot = center) {
                val arcRect = Size(outerR * 2f, outerR * 2f)
                val arcTopLeft = Offset(center.x - outerR, center.y - outerR)
                drawArc(
                    brush = Brush.sweepGradient(
                        0.0f to Color.Transparent,
                        0.72f to Color.Transparent,
                        0.92f to accent.copy(alpha = if (isActive) 0.55f else 0.28f),
                        1.0f to accent.copy(alpha = if (isActive) 0.95f else 0.58f),
                        center = center,
                    ),
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcRect,
                    style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round),
                )
                // Tiny glowing orbital beacon bead at leading edge (0 degrees)
                drawCircle(
                    color = accent.copy(alpha = if (isActive) 0.95f else 0.65f),
                    radius = if (isActive) 2.2.dp.toPx() else 1.7.dp.toPx(),
                    center = Offset(center.x + outerR, center.y),
                )
            }

            // 5. Inner reactive sonar ring
            val innerR = (coreRadius + 13.dp.toPx() + breath * 1.4.dp.toPx() + rmsBoost * 0.25f)
                .coerceAtMost(outerR - 6.dp.toPx())
            drawCircle(
                color = accent.copy(alpha = if (isActive) 0.44f + breath * 0.14f else 0.16f + breath * 0.06f),
                radius = innerR,
                center = center,
                style = Stroke(width = 1.dp.toPx()),
            )
        }

        // Tactile 74dp Machined Circular Core with 3dp solid 3D plinth & spring plunge
        Box(
            modifier = Modifier.size(coreSize + plinthDepth),
            contentAlignment = Alignment.TopStart,
        ) {
            // Solid 3D bottom-right plinth
            Box(
                modifier = Modifier
                    .size(coreSize)
                    .offset(x = plinthDepth, y = plinthDepth)
                    .clip(CircleShape)
                    .background(plinthColor),
            )

            // Foreground tactile circular face
            val shiftFrac = pressFraction.value
            Box(
                modifier = Modifier
                    .size(coreSize)
                    .graphicsLayer {
                        val s = shiftFrac * plinthDepth.toPx()
                        translationX = s
                        translationY = s
                    }
                    .clip(CircleShape)
                    .background(coreFill)
                    .border(
                        width = 1.dp,
                        color = if (isRunning) Color(0xFFFF8573) else Color.White,
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    isVoiceRecording -> {
                        // Live reactive 7-bar precision acoustic equalizer
                        Canvas(
                            modifier = Modifier
                                .width(34.dp)
                                .height(26.dp),
                        ) {
                            val barCount = 7
                            val barWidth = 2.6.dp.toPx()
                            val gap = (size.width - barCount * barWidth) / (barCount - 1)
                            val centerIdx = (barCount - 1) / 2f
                            val minH = 4.dp.toPx()
                            val maxH = size.height

                            for (i in 0 until barCount) {
                                val distNorm = 1f - (abs(i - centerIdx) / centerIdx) * 0.52f
                                val wave = 0.5f + 0.5f * sin((pulsePhase * 6.0 * PI) + i * 0.95).toFloat()
                                val energy = (0.28f + smoothRms * 0.85f).coerceIn(0.28f, 1f)
                                val amp = (energy * distNorm * (0.38f + 0.62f * wave)).coerceIn(0.14f, 1f)
                                val h = minH + (maxH - minH) * amp
                                val x = i * (barWidth + gap)
                                val y = (size.height - h) / 2f
                                drawRoundRect(
                                    color = AeroColors.PrimaryOnFill,
                                    topLeft = Offset(x, y),
                                    size = Size(barWidth, h),
                                    cornerRadius = CornerRadius(1.dp.toPx(), 1.dp.toPx()),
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
 * Razor-sharp 0dp Machined Obsidian Command Plinth:
 * True 5-plane 45-degree mitered 3dp rim-lit bevel, animated cyan focus border,
 * whisper-subtle metallic sweep across the bay, and a sharp 0dp beveled Send trigger.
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
    val view = LocalView.current
    val sendInteraction = remember { MutableInteractionSource() }
    val sendPressed by sendInteraction.collectIsPressedAsState()
    val sendPressAnim = remember { Animatable(0f) }
    var sendWasPressed by remember { mutableStateOf(false) }

    LaunchedEffect(sendPressed) {
        if (sendPressed) {
            sendWasPressed = true
            AeroHaptics.buttonDown(view)
            sendPressAnim.animateTo(1f, tween(50, easing = FastOutSlowInEasing))
        } else {
            if (sendWasPressed) {
                sendWasPressed = false
                AeroHaptics.buttonUp(view)
            }
            sendPressAnim.animateTo(0f, AeroButtonReleaseSpring)
        }
    }

    val borderColor by animateColorAsState(
        targetValue = if (inputFocused) AeroColors.AccentListening.copy(alpha = 0.72f) else AeroColors.BorderCommand,
        animationSpec = tween(220, easing = AeroEaseOut),
        label = "cmd_border",
    )
    val sendActive = value.isNotBlank()
    val sendFill by animateColorAsState(
        targetValue = if (sendActive) AeroColors.PrimaryFill else AeroColors.BgSurface2,
        animationSpec = tween(180),
        label = "cmd_send_fill",
    )

    val depth = 3.dp
    val dockRightBevel = remember { NeoPopColors.horizontalBevel(AeroColors.BgCommandPlinth) }
    val dockBottomBevel = remember { NeoPopColors.verticalBevel(AeroColors.BgCommandPlinth) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp + depth)
            .drawBehind {
                drawNeoPopBeveledSurface(
                    surfaceColor = AeroColors.BgCommandPlinth,
                    depthPx = depth.toPx(),
                    pressFraction = 0f,
                    rightColor = dockRightBevel,
                    bottomColor = dockBottomBevel,
                    borderColor = borderColor,
                    borderWidthPx = 1.dp.toPx(),
                    specularTopColor = if (inputFocused) {
                        AeroColors.AccentListening.copy(alpha = 0.45f)
                    } else {
                        AeroColors.BorderHighlight
                    },
                )
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(end = depth, bottom = depth)
                .neoPopShimmer(
                    enabled = !inputFocused && value.isEmpty(),
                    shimmerColor = AeroColors.ShimmerMetallic,
                    shimmerWidth = 34.dp,
                    sweepDurationMs = 1700,
                    repeatDelayMs = 3400,
                )
                .padding(start = AeroSpace.Space16, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = AeroType.body.copy(color = AeroColors.TextPure),
                cursorBrush = SolidColor(AeroColors.AccentListening),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSubmit() }),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .semantics { contentDescription = placeholder }
                    .onFocusChanged { inputFocused = it.isFocused },
                decorationBox = { innerTextField ->
                    Box(
                        modifier = Modifier.fillMaxSize(),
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
                        innerTextField()
                    }
                },
            )

            Spacer(Modifier.width(AeroSpace.Space8))

            // Sharp 0dp mini-beveled Send button
            val sendDepth = 2.dp
            val sendRight = NeoPopColors.horizontalBevel(sendFill)
            val sendBottom = NeoPopColors.verticalBevel(sendFill)
            Box(
                modifier = Modifier
                    .size(36.dp + sendDepth)
                    .semantics { contentDescription = "Run" }
                    .drawBehind {
                        drawNeoPopBeveledSurface(
                            surfaceColor = sendFill,
                            depthPx = sendDepth.toPx(),
                            pressFraction = sendPressAnim.value,
                            rightColor = sendRight,
                            bottomColor = sendBottom,
                            borderColor = if (sendActive) Color.White else AeroColors.BorderCrisp,
                            borderWidthPx = 1.dp.toPx(),
                        )
                    }
                    .clickable(
                        role = Role.Button,
                        interactionSource = sendInteraction,
                        indication = null,
                    ) {
                        onSubmit()
                    },
                contentAlignment = Alignment.Center,
            ) {
                val sp = sendPressAnim.value
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(end = sendDepth, bottom = sendDepth)
                        .graphicsLayer {
                            val s = sp * sendDepth.toPx()
                            translationX = s
                            translationY = s
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = null,
                        tint = if (sendActive) AeroColors.PrimaryOnFill else AeroColors.TextSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

/**
 * Razor-sharp 0dp segmented control with a spring-gliding monochrome indicator slab.
 */
@Composable
fun <T> AeroSegmentedControl(
    items: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    badgeFor: ((T) -> String?)? = null,
) {
    val view = LocalView.current
    val selectedIndex = items.indexOfFirst { it.first == selected }.coerceAtLeast(0)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(AeroSpace.TouchTarget)
            .background(AeroColors.BgInput, RectangleShape)
            .border(BorderStroke(1.dp, AeroColors.BorderSubtle), RectangleShape)
            .padding(4.dp),
    ) {
        val count = items.size.coerceAtLeast(1)
        val segmentWidth = maxWidth / count
        val indicatorOffset by animateDpAsState(
            targetValue = segmentWidth * selectedIndex,
            animationSpec = AeroMechanicalSpring,
            label = "aero_seg_slide",
        )

        // Smoothly sliding solid alabaster slab
        Box(
            modifier = Modifier
                .offset(x = indicatorOffset)
                .width(segmentWidth)
                .fillMaxHeight()
                .background(AeroColors.PrimaryFill, RectangleShape),
        )

        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEach { (value, label) ->
                val isSelected = value == selected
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
                        .padding(horizontal = 4.dp)
                        .clickable(
                            role = Role.Tab,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            if (!isSelected) {
                                AeroHaptics.tick(view)
                                onSelect(value)
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = label.uppercase(),
                        style = AeroType.button.copy(
                            fontSize = 10.sp,
                            letterSpacing = 0.05.sp,
                            fontWeight = if (isSelected) FontWeight.ExtraBold else FontWeight.SemiBold,
                        ),
                        color = textColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!badge.isNullOrBlank()) {
                        Spacer(Modifier.width(AeroSpace.Space4))
                        Box(
                            modifier = Modifier
                                .background(
                                    if (isSelected) AeroColors.BgCanvas.copy(alpha = 0.16f)
                                    else AeroColors.BgSurface2,
                                    RectangleShape,
                                )
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        ) {
                            Text(
                                text = badge,
                                style = AeroType.mono.copy(fontSize = 9.5.sp),
                                color = textColor,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Sharp 0dp architectural telemetry tag with living status LED dot.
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

    Row(
        modifier = modifier
            .background(AeroColors.BgSurface1, RectangleShape)
            .border(BorderStroke(1.dp, dotColor.copy(alpha = 0.45f)), RectangleShape)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(dotColor, RectangleShape),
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
    is AgentState.Idle -> AeroColors.TextPure
    is AgentState.Listening -> if (state.isMicActive) AeroColors.AccentListening else AeroColors.AccentActing
    is AgentState.Thinking -> AeroColors.AccentThinking
    is AgentState.Acting -> AeroColors.AccentActing
    is AgentState.Guiding -> AeroColors.AccentListening
    is AgentState.AwaitingConfirm -> AeroColors.AccentConfirm
    is AgentState.SecurePaused, is AgentState.UserOverride -> AeroColors.AccentDanger
}
