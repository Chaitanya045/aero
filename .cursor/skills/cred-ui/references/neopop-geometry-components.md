# CRED NeoPOP 3D Geometry & Component Blueprints (Jetpack Compose)

Exact polygon geometry reverse-engineered from `CRED-CLUB/neopop-android` (`NeoPopGeometry.kt`, `TiltGeometry.kt`, `PopDrawable.kt`, `PopFrameLayoutStyle.kt`) and `CRED-CLUB/neopop-web`.

## 1. Official HSL Auto-Shading (`NeoPopColors`)

```kotlin
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils

object NeoPopColors {
    /** Right (horizontal) bevel: -10% L on light/saturated surfaces; +20% L rim-lit on dark surfaces (L < 0.30). */
    fun horizontalBevel(surface: Color): Color = adjustLightness(surface, darkDelta = +0.20f, lightDelta = -0.10f)

    /** Bottom (vertical) bevel: -20% L on light/saturated surfaces; +10% L on dark surfaces (L < 0.30). */
    fun verticalBevel(surface: Color): Color = adjustLightness(surface, darkDelta = +0.10f, lightDelta = -0.20f)

    /** Shimmer reflection across the 3D bottom extrusion wall (official 0x1A = 10.2% alpha). */
    fun bottomShimmer(topShimmer: Color): Color = topShimmer.copy(alpha = 0x1A / 255f)

    private fun adjustLightness(color: Color, darkDelta: Float, lightDelta: Float): Color {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(color.toArgb(), hsl)
        hsl[2] = (hsl[2] + if (hsl[2] >= 0.30f) lightDelta else darkDelta).coerceIn(0f, 1f)
        return Color(ColorUtils.HSLToColor(hsl))
    }
}
```

## 2. Flat 3D Beveled Button & Card (`NeoPopButton` / `PopFrameLayout`)

- `depth = 3.dp`, `strokeWidth = 1.dp`, `cornerRadius = 0.dp`.
- Five explicit planes joined by 45-degree mitered diagonals: `mainPath` `(0..rw, 0..rh)`, `rightBevel` `(rw,0)->(rw+d,d)->(rw+d,rh+d)->(rw,rh)`, `bottomBevel` `(0,rh)->(rw,rh)->(rw+d,rh+d)->(d,rh+d)`, plus stationary recessed `topCavity` and `leftCavity` revealed as the face translates `(+p*d, +p*d)` on press.
- Always clip to `(0, 0, W, H)` so the right and bottom bevels collapse cleanly to `0.dp` at `pressFraction = 1f`.

```kotlin
fun DrawScope.drawNeoPopBeveledSurface(
    surfaceColor: Color,
    depthPx: Float,                         // default: 3.dp.toPx()
    pressFraction: Float = 0f,              // 0f resting -> 1f pressed (50ms)
    rightColor: Color = NeoPopColors.horizontalBevel(surfaceColor),
    bottomColor: Color = NeoPopColors.verticalBevel(surfaceColor),
    topCavityColor: Color = Color.Transparent,
    leftCavityColor: Color = Color.Transparent,
    showRight: Boolean = true,
    showBottom: Boolean = true,
    borderColor: Color? = null,
    borderWidthPx: Float = 1f,
    isStrokedPlunk: Boolean = false,
) {
    val w = size.width
    val h = size.height
    val d = depthPx
    val rw = if (showRight) w - d else w
    val rh = if (showBottom) h - d else h
    val dx = pressFraction * d
    val dy = pressFraction * d

    val mainPath = Path().apply {
        moveTo(0f, 0f); lineTo(rw, 0f); lineTo(rw, rh); lineTo(0f, rh); close()
    }
    val rightBevel = Path().apply {
        moveTo(rw, 0f); lineTo(rw + d, d); lineTo(rw + d, rh + d); lineTo(rw, rh); close()
    }
    val bottomBevel = Path().apply {
        moveTo(0f, rh); lineTo(rw, rh); lineTo(rw + d, rh + d); lineTo(d, rh + d); close()
    }
    val topCavity = Path().apply {
        moveTo(0f, 0f); lineTo(rw, 0f); lineTo(rw + d, d); lineTo(d, d); close()
    }
    val leftCavity = Path().apply {
        moveTo(0f, rh); lineTo(0f, 0f); lineTo(d, d); lineTo(d, rh + d); close()
    }

    clipRect(0f, 0f, if (showRight) w else rw, if (showBottom) h else rh) {
        if (pressFraction > 0f) {
            if (leftCavityColor != Color.Transparent) drawPath(leftCavity, leftCavityColor)
            if (topCavityColor != Color.Transparent) drawPath(topCavity, topCavityColor)
        }
        translate(left = dx, top = dy) {
            if (showRight) drawPath(rightBevel, rightColor)
            if (showBottom) drawPath(bottomBevel, bottomColor)
            drawPath(mainPath, surfaceColor)

            if (borderColor != null) {
                val half = borderWidthPx / 2f
                drawRect(
                    color = borderColor,
                    topLeft = Offset(half, half),
                    size = Size(rw - borderWidthPx, rh - borderWidthPx),
                    style = Stroke(width = borderWidthPx),
                )
                if (isStrokedPlunk && showRight && showBottom) {
                    val sqrt2 = sqrt(2f)
                    val slantW = borderWidthPx * (1f - pressFraction) + pressFraction * borderWidthPx / sqrt2
                    val off = slantW / (2f * sqrt2)
                    drawLine(borderColor, Offset(rw - off, off), Offset(rw + d - off, d + off), slantW)
                    drawLine(borderColor, Offset(d + off, rh + d - off), Offset(off, rh - off), slantW)
                }
            }
        }
        if (isStrokedPlunk && borderColor != null) {
            val half = borderWidthPx / 2f
            if (showRight) drawLine(borderColor, Offset(rw + d - half, d), Offset(rw + d - half, rh + d), borderWidthPx)
            if (showBottom) drawLine(borderColor, Offset(d, rh + d - half), Offset(rw + d, rh + d - half), borderWidthPx)
        }
    }
}
```

## 3. 3D Perspective Tilted Hero CTA (`NeoPopTiltedButton` / `TiltFrameLayout`)

- **Exact angles:** top face inward taper `18.8°` (`tan(18.8°) ≈ 0.3404`); bottom 3D extrusion inward taper `32.0°` (`tan(32°) ≈ 0.6249`).
- **Dimensions:** `depth = 8.dp`, floating `shadowHeight = 13.dp` (`total height = 63.dp`), grounded `shadowHeight = 0.dp` (`total height = 50.dp`), `shimmerWidth = 50.dp`.
- **Convergence physics:** As the button translates downward `+p * depth`, the sharp black perspective ground trapezoid translates **upward** `-p * (shadowHeight - depth)` so button and shadow meet cleanly. Never use radial blur!

```kotlin
fun DrawScope.drawNeoPopTiltedButton(
    surfaceColor: Color,
    depthPx: Float,                         // 8.dp.toPx()
    shadowHeightPx: Float = 0f,             // 13.dp.toPx() when floating
    pressOrFloatProgress: Float = 0f,       // 0f top -> 1f pressed down
    bottomSurfaceColor: Color = NeoPopColors.verticalBevel(surfaceColor),
    groundShadowColor: Color = Color(0xFF000000),
    strokeColor: Color? = null,
    strokeWidthPx: Float = 1f,
    topSpecularColor: Color? = Color.White.copy(alpha = 0.35f),
    shimmerProgress: Float? = null,         // 0f..1f
    shimmerColor: Color = Color(0xE6FFFFFF),
    shimmerWidthPx: Float = 0f,             // 50.dp.toPx()
) {
    val w = size.width
    val h = size.height
    val d = depthPx
    val isFloating = shadowHeightPx > 0f
    val faceH = h - if (isFloating) d + shadowHeightPx else d
    val centerMove = (faceH * tan(Math.toRadians(18.8))).toFloat()
    val bottomMove = (d * tan(Math.toRadians(32.0))).toFloat()

    val mLT = Offset(centerMove, 0f)
    val mRT = Offset(w - centerMove, 0f)
    val mRB = Offset(w, faceH)
    val mLB = Offset(0f, faceH)
    val bRB = Offset(w - bottomMove, faceH + d)
    val bLB = Offset(bottomMove, faceH + d)

    val mainPath = Path().apply {
        moveTo(mLT.x, mLT.y); lineTo(mRT.x, mRT.y); lineTo(mRB.x, mRB.y); lineTo(mLB.x, mLB.y); close()
    }
    val bottomPath = Path().apply {
        moveTo(mLB.x, mLB.y); lineTo(mRB.x, mRB.y); lineTo(bRB.x, bRB.y); lineTo(bLB.x, bLB.y); close()
    }

    if (isFloating) {
        val shadowTravel = (shadowHeightPx - d).coerceAtLeast(0f)
        val shadowPath = Path().apply {
            moveTo(bottomMove + centerMove, shadowHeightPx + d)
            lineTo(w - bottomMove - centerMove, shadowHeightPx + d)
            lineTo(w - bottomMove, h)
            lineTo(bottomMove, h)
            close()
        }
        translate(top = -pressOrFloatProgress * shadowTravel) {
            drawPath(shadowPath, groundShadowColor)
        }
    }

    translate(top = pressOrFloatProgress * d) {
        drawPath(bottomPath, bottomSurfaceColor)
        drawPath(mainPath, surfaceColor)

        if (topSpecularColor != null) {
            val specH = strokeWidthPx
            val inset = (specH * tan(Math.toRadians(18.8))).toFloat()
            val spec = Path().apply {
                moveTo(mLT.x, 0f); lineTo(mRT.x, 0f)
                lineTo(mRT.x - inset, specH); lineTo(mLT.x + inset, specH); close()
            }
            drawPath(spec, topSpecularColor)
        }

        if (shimmerProgress != null && shimmerWidthPx > 0f) {
            val unionClip = Path().apply {
                moveTo(mLT.x, mLT.y); lineTo(mRT.x, mRT.y); lineTo(mRB.x, mRB.y)
                lineTo(bRB.x, bRB.y); lineTo(bLB.x, bLB.y); lineTo(mLB.x, mLB.y); close()
            }
            val bigW = shimmerWidthPx * 0.55f
            val smallW = shimmerWidthPx * 0.24f
            val gapW = shimmerWidthPx * 0.12f
            val xShift = shimmerProgress * (w + shimmerWidthPx)
            val topShear = centerMove * (2f * shimmerProgress)
            val botShear = bottomMove * (2f * shimmerProgress)
            val botColor = NeoPopColors.bottomShimmer(shimmerColor)

            fun drawBand(rightBaseX: Float, bandW: Float) {
                val topBand = Path().apply {
                    moveTo(rightBaseX - bandW + centerMove - topShear, 0f)
                    lineTo(rightBaseX + centerMove - topShear, 0f)
                    lineTo(rightBaseX, faceH)
                    lineTo(rightBaseX - bandW, faceH); close()
                }
                val botBand = Path().apply {
                    moveTo(rightBaseX - bandW, faceH)
                    lineTo(rightBaseX, faceH)
                    lineTo(rightBaseX + bottomMove - botShear, faceH + d)
                    lineTo(rightBaseX - bandW + bottomMove - botShear, faceH + d); close()
                }
                drawPath(topBand, shimmerColor)
                drawPath(botBand, botColor)
            }
            clipPath(unionClip) {
                drawBand(xShift, bigW)
                drawBand(xShift - bigW - gapW, smallW)
            }
        }

        if (strokeColor != null) {
            val half = strokeWidthPx / 2f
            val style = Stroke(width = strokeWidthPx, cap = StrokeCap.Butt, join = StrokeJoin.Miter)
            val mainStroke = Path().apply {
                moveTo(mLT.x, half); lineTo(mLB.x + half, faceH - half)
                lineTo(mRB.x - half, faceH - half); lineTo(mRT.x, half); close()
            }
            val botStroke = Path().apply {
                moveTo(mLB.x + half, faceH); lineTo(bLB.x + half, faceH + d - half)
                lineTo(bRB.x - half, faceH + d - half); lineTo(mRB.x - half, faceH)
            }
            drawPath(mainStroke, strokeColor, style = style)
            drawPath(botStroke, strokeColor, style = style)
        }
    }
}
```

## 4. Other Signature Components

- **`NeoPopBottomSheet` Rim:** Sharp `0.dp` corners. Draw a floating `60.dp x 2.dp` sharp rectangle in `#8A8A8A` centered `14.dp` above a `4.dp` 45-degree chamfered trapezoid top rim (`(d, y) -> (W - d, y) -> (W, y + d) -> (0, y + d)`). Backdrop scrim: `#0D0D0D` at `90%` alpha.
- **`NeoPopToggle`:** Sharp `0.dp` `40.dp x 22.dp` rectangular track (`1.dp` border) + sliding `20.dp x 20.dp` square thumb (`18.dp` travel, `150ms`) with a centered **`8.dp x 8.dp` inner square pip**. ON: track `#B4EDD4`, thumb `#06C270`, pip `#FFFFFF`. OFF: track `#0A0A0A`, thumb `#FFFFFF`.
- **`NeoPopCheckbox`:** Sharp `0.dp` `20.dp x 20.dp` square, `1.dp` border, inverted fill when checked, sinks `(+3.dp, +3.dp)` on press revealing recessed top/left bevels.
- **`NeoPopTag`:** Sharp `0.dp` rectangle (`padding: 10.dp horizontal, 4.dp vertical`), `UPPERCASE` `8–10.sp` Bold (`+1.sp` tracking). Dark mode uses solid semantic fill (`#06C270`, `#F08D32`, `#EE4D37`, `#144CC7`) + `#FBFBFB` text.
- **`NeoPopInputField`:** Borderless editorial style (`8–10.sp` uppercase label @ `0.50` alpha above `20–22.sp` bold input @ `0.90` alpha, `#144CC7` caret) OR `0.dp` sharp `1.dp`-bordered search box (`#3D3D3D` idle -> `#FFFFFF` focused).
- **`NeoPopToast`:** Top-docked banner (`0.dp` full-width or `4.dp` inset with `8.dp` margin), solid semantic fill, slides from `translateY(-120%)` in `200ms`.
