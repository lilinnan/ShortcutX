package com.lilinnan.shortcutx.ui.liquid

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

object LiquidIcon {
    const val SHORTCUT = 0
    const val SCRIPT = 1
    const val LOG = 2
    const val SETTINGS = 3
    const val BACK = 4
    const val PLUS = 5
    const val MORE = 6
}

/**
 * Crisp Compose vector icons rendered natively so Kyant0's LiquidBottomTabs
 * magnifying lens + ColorFilter.tint(accentColor) layer refracts them cleanly.
 */
@Composable
fun LiquidVectorIcon(
    type: Int,
    tint: Color,
    filled: Boolean = false,
    size: Dp = 22.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = w * 0.088f
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val fillColor = tint.copy(alpha = 0.18f)

        when (type) {
            LiquidIcon.SHORTCUT -> {
                // Lightning bolt
                val path = Path().apply {
                    moveTo(w * 0.56f, h * 0.10f)
                    lineTo(w * 0.22f, h * 0.55f)
                    lineTo(w * 0.49f, h * 0.55f)
                    lineTo(w * 0.42f, h * 0.90f)
                    lineTo(w * 0.78f, h * 0.44f)
                    lineTo(w * 0.51f, h * 0.44f)
                    close()
                }
                if (filled) drawPath(path, color = fillColor)
                drawPath(path, color = tint, style = stroke)
            }

            LiquidIcon.SCRIPT -> {
                // Rounded document with code chevrons
                val left = w * 0.14f
                val top = h * 0.14f
                val rw = w * 0.72f
                val rh = h * 0.72f
                val r = w * 0.18f
                if (filled) {
                    drawRoundRect(
                        color = fillColor,
                        topLeft = Offset(left, top),
                        size = Size(rw, rh),
                        cornerRadius = CornerRadius(r, r)
                    )
                }
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(left, top),
                    size = Size(rw, rh),
                    cornerRadius = CornerRadius(r, r),
                    style = stroke
                )
                val codePath = Path().apply {
                    moveTo(w * 0.42f, h * 0.39f)
                    lineTo(w * 0.30f, h * 0.50f)
                    lineTo(w * 0.42f, h * 0.61f)
                    moveTo(w * 0.58f, h * 0.39f)
                    lineTo(w * 0.70f, h * 0.50f)
                    lineTo(w * 0.58f, h * 0.61f)
                }
                drawPath(codePath, color = tint, style = stroke)
            }

            LiquidIcon.LOG -> {
                // Terminal / log card with 3 lines
                val left = w * 0.14f
                val top = h * 0.16f
                val rw = w * 0.72f
                val rh = h * 0.68f
                val r = w * 0.16f
                if (filled) {
                    drawRoundRect(
                        color = fillColor,
                        topLeft = Offset(left, top),
                        size = Size(rw, rh),
                        cornerRadius = CornerRadius(r, r)
                    )
                }
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(left, top),
                    size = Size(rw, rh),
                    cornerRadius = CornerRadius(r, r),
                    style = stroke
                )
                drawLine(tint, Offset(w * 0.30f, h * 0.38f), Offset(w * 0.70f, h * 0.38f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.30f, h * 0.52f), Offset(w * 0.64f, h * 0.52f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.30f, h * 0.66f), Offset(w * 0.52f, h * 0.66f), sw, StrokeCap.Round)
            }

            LiquidIcon.SETTINGS -> {
                // Gear ring + 6 crisp teeth
                val cx = w * 0.5f
                val cy = h * 0.5f
                val innerR = w * 0.16f
                val outerR = w * 0.30f
                val toothR = w * 0.41f
                if (filled) drawCircle(fillColor, radius = outerR, center = Offset(cx, cy))
                drawCircle(tint, radius = innerR, center = Offset(cx, cy), style = stroke)
                drawCircle(tint, radius = outerR, center = Offset(cx, cy), style = stroke)
                for (i in 0 until 6) {
                    val rad = (i * 60.0) * PI / 180.0
                    val sx = cx + (outerR * cos(rad)).toFloat()
                    val sy = cy + (outerR * sin(rad)).toFloat()
                    val ex = cx + (toothR * cos(rad)).toFloat()
                    val ey = cy + (toothR * sin(rad)).toFloat()
                    drawLine(tint, Offset(sx, sy), Offset(ex, ey), sw * 1.15f, StrokeCap.Round)
                }
            }

            LiquidIcon.BACK -> {
                val p = Path().apply {
                    moveTo(w * 0.62f, h * 0.20f)
                    lineTo(w * 0.32f, h * 0.50f)
                    lineTo(w * 0.62f, h * 0.80f)
                }
                drawPath(p, color = tint, style = stroke)
            }

            LiquidIcon.PLUS -> {
                drawLine(tint, Offset(w * 0.5f, h * 0.22f), Offset(w * 0.5f, h * 0.78f), sw * 1.05f, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.22f, h * 0.5f), Offset(w * 0.78f, h * 0.5f), sw * 1.05f, StrokeCap.Round)
            }

            LiquidIcon.MORE -> {
                val r = w * 0.085f
                drawCircle(tint, r, Offset(w * 0.22f, h * 0.5f))
                drawCircle(tint, r, Offset(w * 0.50f, h * 0.5f))
                drawCircle(tint, r, Offset(w * 0.78f, h * 0.5f))
            }
        }
    }
}
