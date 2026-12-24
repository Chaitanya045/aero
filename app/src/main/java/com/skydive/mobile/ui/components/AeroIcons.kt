package com.skydive.mobile.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight Lucide/shadcn-style 24dp vector icon set for AERO.
 * Replaces the ~48 MB `material-icons-extended` dependency with crisp, minimal vector paths.
 */
object AeroIcons {

    private val Ink = SolidColor(Color.Black)

    val Mic: ImageVector by lazy {
        icon("AeroMic") {
            // Microphone capsule
            path(
                stroke = Ink,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 2f)
                arcTo(3f, 3f, 0f, isMoreThanHalf = false, isPositiveArc = false, 9f, 5f)
                verticalLineTo(12f)
                arcTo(3f, 3f, 0f, isMoreThanHalf = false, isPositiveArc = false, 15f, 12f)
                verticalLineTo(5f)
                arcTo(3f, 3f, 0f, isMoreThanHalf = false, isPositiveArc = false, 12f, 2f)
                close()
            }
            // Cradle arc & stand
            path(
                stroke = Ink,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(19f, 10f)
                verticalLineTo(12f)
                arcTo(7f, 7f, 0f, isMoreThanHalf = false, isPositiveArc = true, 5f, 12f)
                verticalLineTo(10f)
                moveTo(12f, 19f)
                verticalLineTo(22f)
                moveTo(8.5f, 22f)
                horizontalLineTo(15.5f)
            }
        }
    }

    val Stop: ImageVector by lazy {
        icon("AeroStop") {
            // Rounded square stop glyph
            path(fill = Ink, pathFillType = PathFillType.NonZero) {
                moveTo(8f, 5.5f)
                horizontalLineTo(16f)
                arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 18.5f, 8f)
                verticalLineTo(16f)
                arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 16f, 18.5f)
                horizontalLineTo(8f)
                arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 5.5f, 16f)
                verticalLineTo(8f)
                arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 8f, 5.5f)
                close()
            }
        }
    }

    val Tune: ImageVector by lazy {
        icon("AeroTune") {
            // 3 horizontal slider tracks with staggered circular knobs
            path(
                stroke = Ink,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                // Top track + knob at x=16
                moveTo(3f, 6f)
                horizontalLineTo(14f)
                moveTo(18f, 6f)
                horizontalLineTo(21f)
                moveTo(18f, 6f)
                arcTo(2f, 2f, 0f, isMoreThanHalf = true, isPositiveArc = true, 14f, 6f)
                arcTo(2f, 2f, 0f, isMoreThanHalf = true, isPositiveArc = true, 18f, 6f)

                // Middle track + knob at x=8
                moveTo(3f, 12f)
                horizontalLineTo(6f)
                moveTo(10f, 12f)
                horizontalLineTo(21f)
                moveTo(10f, 12f)
                arcTo(2f, 2f, 0f, isMoreThanHalf = true, isPositiveArc = true, 6f, 12f)
                arcTo(2f, 2f, 0f, isMoreThanHalf = true, isPositiveArc = true, 10f, 12f)

                // Bottom track + knob at x=15
                moveTo(3f, 18f)
                horizontalLineTo(13f)
                moveTo(17f, 18f)
                horizontalLineTo(21f)
                moveTo(17f, 18f)
                arcTo(2f, 2f, 0f, isMoreThanHalf = true, isPositiveArc = true, 13f, 18f)
                arcTo(2f, 2f, 0f, isMoreThanHalf = true, isPositiveArc = true, 17f, 18f)
            }
        }
    }

    val History: ImageVector by lazy {
        icon("AeroHistory") {
            // Reverse clock arc, arrowhead & hands
            path(
                stroke = Ink,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(3f, 12f)
                arcTo(9f, 9f, 0f, isMoreThanHalf = true, isPositiveArc = false, 5.64f, 5.64f)
                lineTo(3.5f, 7.8f)
                moveTo(3.5f, 4f)
                verticalLineTo(7.8f)
                horizontalLineTo(7.3f)
                moveTo(12f, 7.5f)
                verticalLineTo(12f)
                lineTo(15.2f, 13.8f)
            }
        }
    }

    val Science: ImageVector by lazy {
        icon("AeroScience") {
            // Conical lab flask + liquid level
            path(
                stroke = Ink,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(9f, 3f)
                horizontalLineTo(15f)
                moveTo(10f, 3f)
                verticalLineTo(8.5f)
                lineTo(4.6f, 17.8f)
                arcTo(2f, 2f, 0f, isMoreThanHalf = false, isPositiveArc = false, 6.3f, 20.8f)
                horizontalLineTo(17.7f)
                arcTo(2f, 2f, 0f, isMoreThanHalf = false, isPositiveArc = false, 19.4f, 17.8f)
                lineTo(14f, 8.5f)
                verticalLineTo(3f)
                moveTo(7.3f, 14.8f)
                horizontalLineTo(16.7f)
            }
        }
    }

    val AutoAwesome: ImageVector by lazy {
        icon("AeroAutoAwesome") {
            // Primary 4-point AI sparkle
            path(fill = Ink, pathFillType = PathFillType.NonZero) {
                moveTo(10.5f, 4f)
                quadTo(11.3f, 11.7f, 18.5f, 12.5f)
                quadTo(11.3f, 13.3f, 10.5f, 21f)
                quadTo(9.7f, 13.3f, 2.5f, 12.5f)
                quadTo(9.7f, 11.7f, 10.5f, 4f)
                close()
            }
            // Secondary upper-right micro sparkle
            path(fill = Ink, pathFillType = PathFillType.NonZero) {
                moveTo(18.5f, 2.5f)
                quadTo(18.9f, 5.1f, 21.5f, 5.5f)
                quadTo(18.9f, 5.9f, 18.5f, 8.5f)
                quadTo(18.1f, 5.9f, 15.5f, 5.5f)
                quadTo(18.1f, 5.1f, 18.5f, 2.5f)
                close()
            }
        }
    }

    val Bolt: ImageVector by lazy {
        icon("AeroBolt") {
            path(fill = Ink, pathFillType = PathFillType.NonZero) {
                moveTo(13.2f, 2.5f)
                lineTo(5.2f, 13.2f)
                horizontalLineTo(11.4f)
                lineTo(10.2f, 21.5f)
                lineTo(18.8f, 10.6f)
                horizontalLineTo(12.6f)
                close()
            }
        }
    }

    val Shield: ImageVector by lazy {
        icon("AeroShield") {
            path(
                stroke = Ink,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 2.5f)
                lineTo(19.5f, 5.8f)
                verticalLineTo(11.5f)
                curveTo(19.5f, 16.5f, 16.3f, 20.1f, 12f, 21.5f)
                curveTo(7.7f, 20.1f, 4.5f, 16.5f, 4.5f, 11.5f)
                verticalLineTo(5.8f)
                close()
            }
        }
    }

    val TouchApp: ImageVector by lazy {
        icon("AeroTouchApp") {
            // Precision target ring + 4 ticks
            path(
                stroke = Ink,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(19.5f, 12f)
                arcTo(7.5f, 7.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 4.5f, 12f)
                arcTo(7.5f, 7.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 19.5f, 12f)
                moveTo(12f, 2.2f)
                verticalLineTo(4.2f)
                moveTo(12f, 19.8f)
                verticalLineTo(21.8f)
                moveTo(2.2f, 12f)
                horizontalLineTo(4.2f)
                moveTo(19.8f, 12f)
                horizontalLineTo(21.8f)
            }
            // Center tap dot
            path(fill = Ink, pathFillType = PathFillType.NonZero) {
                moveTo(14.8f, 12f)
                arcTo(2.8f, 2.8f, 0f, isMoreThanHalf = true, isPositiveArc = true, 9.2f, 12f)
                arcTo(2.8f, 2.8f, 0f, isMoreThanHalf = true, isPositiveArc = true, 14.8f, 12f)
                close()
            }
        }
    }

    val Map: ImageVector by lazy {
        icon("AeroMap") {
            // Folded 3-panel map
            path(
                stroke = Ink,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(3f, 6.5f)
                lineTo(9f, 4f)
                lineTo(15f, 6.5f)
                lineTo(21f, 4f)
                verticalLineTo(17.5f)
                lineTo(15f, 20f)
                lineTo(9f, 17.5f)
                lineTo(3f, 20f)
                close()
                moveTo(9f, 4f)
                verticalLineTo(17.5f)
                moveTo(15f, 6.5f)
                verticalLineTo(20f)
            }
        }
    }

    val Payments: ImageVector by lazy {
        icon("AeroPayments") {
            // Card / currency transfer glyph
            path(
                stroke = Ink,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(5f, 5f)
                horizontalLineTo(19f)
                arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 21.5f, 7.5f)
                verticalLineTo(16.5f)
                arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 19f, 19f)
                horizontalLineTo(5f)
                arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 2.5f, 16.5f)
                verticalLineTo(7.5f)
                arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 5f, 5f)
                close()
                moveTo(2.5f, 10f)
                horizontalLineTo(21.5f)
                moveTo(6.5f, 14.5f)
                horizontalLineTo(10.5f)
                moveTo(15.5f, 14.5f)
                horizontalLineTo(17.5f)
            }
        }
    }

    val AccountBalance: ImageVector by lazy {
        icon("AeroAccountBalance") {
            // Vault / bank pediment & pillars
            path(
                stroke = Ink,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 3f)
                lineTo(20.5f, 7.5f)
                verticalLineTo(9.5f)
                horizontalLineTo(3.5f)
                verticalLineTo(7.5f)
                close()
                moveTo(6.5f, 10f)
                verticalLineTo(20f)
                moveTo(12f, 10f)
                verticalLineTo(20f)
                moveTo(17.5f, 10f)
                verticalLineTo(20f)
                moveTo(3f, 20.5f)
                horizontalLineTo(21f)
            }
        }
    }

    private inline fun icon(
        name: String,
        block: ImageVector.Builder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply(block).build()
}
