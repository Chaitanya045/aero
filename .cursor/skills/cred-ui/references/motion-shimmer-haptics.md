# CRED Motion Language, Shimmer Shaders, Springs & Haptics

Verified constants from `CRED-CLUB/neopop-android`, `CRED-CLUB/neopop-web`, `CRED-CLUB/neopop-flutter`, `CRED-CLUB/neopop-ios`, and live `cred.club`.

## 1. Exact Timing, Easing & Spring Constants

| Motion | Curve / Spring | Duration / Constants | Notes |
|---|---|---|---|
| **Flat 3D Press Down** | `FastOutSlowInEasing` | `50 ms` | Translates face + content `(+3dp, +3dp)` |
| **Flat 3D Release** | `spring(0.68f, 950f)` | ~`100 ms` | Snappy mechanical rebound |
| **Tilted CTA Press** | `EaseInOutSine` | `50–100 ms` | Pure Y plunge; ground shadow rises to meet it |
| **Tilted Floating Hover** | `EaseInOutSine` reverse | `1800 ms` half-cycle | `6.dp` button travel, `-4.dp` counter-phase shadow (`scaleX 0.93..1.00`, `alpha 0.45..0.75`) |
| **Dual-Band Shimmer** | `LinearEasing` | `1500 ms` sweep + `2000 ms` dwell | Warm metallic `#7EFFF8E5` or `#E6FFFFFF`; max 1 active shimmer per screen |
| **Silky Card / Panel Reveal** | `CubicBezierEasing(0.33f, 0.81f, 0.66f, 0.95f)` (`CredEaseOut`) | `380–400 ms` | Extracted directly from `cred.club` |
| **Elastic Hero Pop** | `CubicBezierEasing(0.47f, 1.64f, 0.41f, 0.80f)` (`CredElasticPop`) | `600–800 ms` | Hero emblems, reward reveals |
| **Staggered List Cascade** | `CredEaseOut` | `50 ms` step (cap `300 ms`), `24.dp` Y travel, `scale 0.96 -> 1.0` | Never pop lists abruptly |
| **NeoPOP Bottom Sheet** | `spring(0.93f, 180f)` (or `0.88f, 360f` 120Hz) | Authoritative, zero jiggle | Matches `neopop-web` `{ tension: 180, friction: 25 }` |
| **Toggle / Checkbox** | `FastOutSlowInEasing` | `150 ms` | Sharp `18.dp` square thumb travel |
| **Dynamic Island Expand** | `SpringForce(damping = 0.72f, stiffness = 380f)` | Slight organic overshoot | Fade compact out `0..90ms`, expanded in `110..240ms` |
| **Dynamic Island Collapse** | `SpringForce(damping = 0.86f, stiffness = 520f)` | Crisp, zero wobble | Never swap views without spring width/height/radius morph |

## 2. Dual-Band 45-Degree Shimmer Modifier (Jetpack Compose)

```kotlin
fun Modifier.neoPopShimmer(
    enabled: Boolean = true,
    shimmerColor: Color = Color(0x7EFFF8E5), // CRED warm champagne metallic highlight
    shimmerWidth: Dp = 28.dp,
    angleDegrees: Float = 45f,
    sweepDurationMs: Int = 1500,
    repeatDelayMs: Int = 2000,
    clipPathBuilder: ((Size) -> Path)? = null,
): Modifier = composed {
    if (!enabled) return@composed this
    val totalCycleMs = sweepDurationMs + repeatDelayMs
    val transition = rememberInfiniteTransition(label = "NeoPopShimmer")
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
        val bigW = wPx * 0.90f
        val gapW = wPx * 0.25f
        val thinW = wPx * 0.30f
        val totalTravel = size.width + bigW + gapW + thinW + skewX
        val clip = clipPathBuilder?.invoke(size) ?: Path().apply { addRect(Rect(Offset.Zero, size)) }

        onDrawWithContent {
            drawContent()
            if (progress <= 0f || progress >= 1f) return@onDrawWithContent
            val leadX = progress * totalTravel - skewX
            clipPath(clip) {
                val big = Path().apply {
                    moveTo(leadX - bigW, 0f); lineTo(leadX, 0f)
                    lineTo(leadX - skewX, size.height); lineTo(leadX - bigW - skewX, size.height); close()
                }
                val thinRight = leadX - bigW - gapW
                val thin = Path().apply {
                    moveTo(thinRight - thinW, 0f); lineTo(thinRight, 0f)
                    lineTo(thinRight - skewX, size.height); lineTo(thinRight - thinW - skewX, size.height); close()
                }
                drawPath(big, shimmerColor)
                drawPath(thin, shimmerColor)
            }
        }
    }
}
```

## 3. Staggered Entrance Choreography

```kotlin
val CredEaseOut = CubicBezierEasing(0.33f, 0.81f, 0.66f, 0.95f)
val CredElasticPop = CubicBezierEasing(0.47f, 1.64f, 0.41f, 0.80f)

@Composable
fun CredStaggeredEntrance(
    index: Int,
    visible: Boolean = true,
    content: @Composable () -> Unit,
) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(visible) {
        if (visible) {
            delay((index.coerceAtMost(6) * 50L))
            progress.animateTo(1f, tween(durationMillis = 380, easing = CredEaseOut))
        }
    }
    Box(
        modifier = Modifier.graphicsLayer {
            val t = progress.value
            alpha = t
            translationY = (1f - t) * 24.dp.toPx()
            val s = 0.96f + 0.04f * t
            scaleX = s
            scaleY = s
        },
    ) { content() }
}
```

## 4. Dual-Edge Haptics Map (`CredHaptics`, Android API 28–36)

Always check `audioManager.ringerMode != RINGER_MODE_SILENT` and `view.isHapticFeedbackEnabled`. Omit deprecated `FLAG_IGNORE_GLOBAL_SETTING` on API 33+.

| Interaction | API 34–36 | API 30–33 | API 28–29 |
|---|---|---|---|
| **3D Button Press Down** | `KEYBOARD_PRESS` | `KEYBOARD_PRESS` | `KEYBOARD_PRESS` |
| **3D Button Release** | `KEYBOARD_RELEASE` | `KEYBOARD_RELEASE` | `createOneShot(8, 60)` |
| **Toggle ON / OFF** | `TOGGLE_ON` / `TOGGLE_OFF` | `PRIMITIVE_CLICK` / `PRIMITIVE_LOW_TICK` | `KEYBOARD_TAP` |
| **Slider / Dial Detent** | `SEGMENT_FREQUENT_TICK` / `SEGMENT_TICK` | `CLOCK_TICK` | `CLOCK_TICK` |
| **Confirm / Success** | `PRIMITIVE_QUICK_RISE(0.6f)` + `50ms` + `PRIMITIVE_CLICK(1.0f)` | `CONFIRM` | Waveform `(0,14,55,22)` |
| **Reject / Block** | `REJECT` | `REJECT` | Triple pulse `(0,20,35,20,35,25)` |
| **Dynamic Island Expand / Collapse** | `PRIMITIVE_QUICK_RISE(0.65f)` / `PRIMITIVE_QUICK_FALL(0.50f)` | `GESTURE_START` / `GESTURE_END` | `createOneShot(14,120)` / `(10,90)` |
