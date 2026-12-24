package com.smithofbits.voxsmith.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/** The small set of line glyphs Voxsmith draws itself; no icon font or icon library is bundled. */
enum class Glyph {
    Back,
    Chevron,
    ChevronDown,
    Close,
    Check,
    Refresh,
    Mic,
    MicOff,
    Stop,
    Speaker,
    ArrowUp,
    Lock,
    Warning,
    Shield,
    Question,
    External,
    Sliders,
    Plus,
    Minus,
    Folder,
    Eye,
    EyeOff,
    Info,
}

@Composable
fun VoxIcon(
    glyph: Glyph,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    tint: Color = LocalContentColor.current,
) {
    val semantics = if (contentDescription != null) {
        Modifier.semantics { this.contentDescription = contentDescription }
    } else {
        Modifier
    }
    Canvas(modifier.then(Modifier.size(size)).then(semantics)) {
        drawGlyph(glyph, tint)
    }
}

/**
 * The Voxsmith mark: five rounded strokes forming a V-shaped waveform, with the
 * centre stroke longest. On light paper it sits on an ink tile; on dark ink the tile
 * flips to ember with ink strokes so the silhouette stays recognisable in both themes.
 */
@Composable
fun VoxMark(
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    tile: Boolean = true,
) {
    val colors = LocalVoxColors.current
    Canvas(modifier.size(size)) {
        val side = this.size.minDimension
        if (tile) {
            drawRoundRect(
                color = colors.markTile,
                cornerRadius = CornerRadius(side * 0.28f, side * 0.28f),
            )
        }
        val fractions = floatArrayOf(0.34f, 0.62f, 1f, 0.62f, 0.34f)
        val barWidth = side * 0.08f
        val gap = side * (if (tile) 0.10f else 0.085f)
        val totalWidth = barWidth * fractions.size + gap * (fractions.size - 1)
        val startX = (this.size.width - totalWidth) / 2f + barWidth / 2f
        val centerY = this.size.height / 2f
        val maxLength = side * (if (tile) 0.44f else 0.66f)
        val step = barWidth + gap
        for (index in fractions.indices) {
            val cx = startX + index * step
            val half = maxLength * fractions[index] / 2f
            drawLine(
                color = colors.markBar,
                start = Offset(cx, centerY - half),
                end = Offset(cx, centerY + half),
                strokeWidth = barWidth,
                cap = StrokeCap.Round,
            )
        }
    }
}

private fun DrawScope.drawGlyph(glyph: Glyph, color: Color) {
    val u = size.minDimension / 24f

    fun pt(x: Float, y: Float) = Offset(x * u, y * u)
    fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float = 2f) {
        drawLine(
            color = color,
            start = pt(x1, y1),
            end = pt(x2, y2),
            strokeWidth = width * u,
            cap = StrokeCap.Round,
        )
    }
    fun strokePath(width: Float = 2f, build: Path.() -> Unit) {
        drawPath(
            path = Path().apply(build),
            color = color,
            style = Stroke(width = width * u, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
    fun dot(x: Float, y: Float, radius: Float) {
        drawCircle(color = color, radius = radius * u, center = pt(x, y))
    }
    fun ring(x: Float, y: Float, radius: Float, width: Float = 2f) {
        drawCircle(
            color = color,
            radius = radius * u,
            center = pt(x, y),
            style = Stroke(width = width * u),
        )
    }
    fun arc(x: Float, y: Float, radius: Float, start: Float, sweep: Float, width: Float = 2f) {
        drawArc(
            color = color,
            startAngle = start,
            sweepAngle = sweep,
            useCenter = false,
            topLeft = pt(x - radius, y - radius),
            size = Size(radius * 2f * u, radius * 2f * u),
            style = Stroke(width = width * u, cap = StrokeCap.Round),
        )
    }

    when (glyph) {
        Glyph.Back -> {
            line(19f, 12f, 5f, 12f)
            strokePath {
                moveTo(11f * u, 6f * u)
                lineTo(5f * u, 12f * u)
                lineTo(11f * u, 18f * u)
            }
        }

        Glyph.Chevron -> strokePath {
            moveTo(9f * u, 5f * u)
            lineTo(16f * u, 12f * u)
            lineTo(9f * u, 19f * u)
        }

        Glyph.ChevronDown -> strokePath {
            moveTo(5f * u, 9f * u)
            lineTo(12f * u, 16f * u)
            lineTo(19f * u, 9f * u)
        }

        Glyph.Close -> {
            line(6f, 6f, 18f, 18f)
            line(18f, 6f, 6f, 18f)
        }

        Glyph.Check -> strokePath {
            moveTo(5f * u, 12.5f * u)
            lineTo(10f * u, 17.5f * u)
            lineTo(19f * u, 7f * u)
        }

        Glyph.Refresh -> {
            val cx = 12f
            val cy = 12f
            val r = 7.1f
            val start = -50f
            val sweep = 285f
            arc(cx, cy, r, start, sweep)
            val end = Math.toRadians((start + sweep).toDouble())
            val ex = cx + r * cos(end).toFloat()
            val ey = cy + r * sin(end).toFloat()
            val tx = -sin(end).toFloat()
            val ty = cos(end).toFloat()
            val nx = cos(end).toFloat()
            val ny = sin(end).toFloat()
            val tipX = ex + tx * 2.9f
            val tipY = ey + ty * 2.9f
            val baseX = tipX - tx * 3.4f
            val baseY = tipY - ty * 3.4f
            line(tipX, tipY, baseX + nx * 2.3f, baseY + ny * 2.3f)
            line(tipX, tipY, baseX - nx * 2.3f, baseY - ny * 2.3f)
        }

        Glyph.Mic, Glyph.MicOff -> {
            line(12f, 4.3f, 12f, 12.4f, width = 4.2f)
            arc(12f, 11.6f, 6f, 15f, 150f)
            line(12f, 17.6f, 12f, 20.6f)
            line(8.6f, 20.6f, 15.4f, 20.6f)
            if (glyph == Glyph.MicOff) {
                line(4.5f, 4.5f, 19.5f, 19.5f, width = 2.1f)
            }
        }

        Glyph.Stop -> drawRoundRect(
            color = color,
            topLeft = pt(6.5f, 6.5f),
            size = Size(11f * u, 11f * u),
            cornerRadius = CornerRadius(2.4f * u, 2.4f * u),
        )

        Glyph.Speaker -> {
            strokePath {
                moveTo(3.5f * u, 9.6f * u)
                lineTo(7.4f * u, 9.6f * u)
                lineTo(12.4f * u, 5.3f * u)
                lineTo(12.4f * u, 18.7f * u)
                lineTo(7.4f * u, 14.4f * u)
                lineTo(3.5f * u, 14.4f * u)
                close()
            }
            arc(13f, 12f, 3.2f, -48f, 96f)
            arc(13f, 12f, 6.2f, -48f, 96f)
        }

        Glyph.ArrowUp -> {
            line(12f, 19f, 12f, 5.5f)
            strokePath {
                moveTo(6.2f * u, 11.2f * u)
                lineTo(12f * u, 5.4f * u)
                lineTo(17.8f * u, 11.2f * u)
            }
        }

        Glyph.Lock -> {
            drawRoundRect(
                color = color,
                topLeft = pt(5f, 10.5f),
                size = Size(14f * u, 9.8f * u),
                cornerRadius = CornerRadius(2.6f * u, 2.6f * u),
                style = Stroke(width = 2f * u),
            )
            arc(12f, 10.4f, 4f, 180f, 180f)
            dot(12f, 15.3f, 1.3f)
        }

        Glyph.Warning -> {
            strokePath {
                moveTo(12f * u, 4.2f * u)
                lineTo(20.8f * u, 19.4f * u)
                lineTo(3.2f * u, 19.4f * u)
                close()
            }
            line(12f, 9.6f, 12f, 14.2f)
            dot(12f, 17.1f, 1.15f)
        }

        Glyph.Shield -> {
            strokePath {
                moveTo(12f * u, 3.6f * u)
                lineTo(18.8f * u, 6.2f * u)
                lineTo(18.8f * u, 11.2f * u)
                quadraticTo(18.8f * u, 16.5f * u, 12f * u, 20.4f * u)
                quadraticTo(5.2f * u, 16.5f * u, 5.2f * u, 11.2f * u)
                lineTo(5.2f * u, 6.2f * u)
                close()
            }
            strokePath {
                moveTo(9f * u, 12f * u)
                lineTo(11.2f * u, 14.2f * u)
                lineTo(15.2f * u, 10f * u)
            }
        }

        Glyph.Question -> {
            ring(12f, 12f, 8.6f)
            strokePath {
                moveTo(9.4f * u, 9.7f * u)
                quadraticTo(9.4f * u, 6.4f * u, 12.2f * u, 6.4f * u)
                quadraticTo(15.1f * u, 6.4f * u, 15.1f * u, 9.2f * u)
                quadraticTo(15.1f * u, 11.2f * u, 12.9f * u, 12.2f * u)
                quadraticTo(12f * u, 12.7f * u, 12f * u, 14.5f * u)
            }
            dot(12f, 17.6f, 1.15f)
        }

        Glyph.External -> {
            strokePath {
                moveTo(13.5f * u, 4.5f * u)
                lineTo(19.5f * u, 4.5f * u)
                lineTo(19.5f * u, 10.5f * u)
            }
            line(19.5f, 4.5f, 11.2f, 12.8f)
            strokePath {
                moveTo(17.2f * u, 13.2f * u)
                lineTo(17.2f * u, 18f * u)
                quadraticTo(17.2f * u, 19.6f * u, 15.6f * u, 19.6f * u)
                lineTo(6f * u, 19.6f * u)
                quadraticTo(4.4f * u, 19.6f * u, 4.4f * u, 18f * u)
                lineTo(4.4f * u, 8.4f * u)
                quadraticTo(4.4f * u, 6.8f * u, 6f * u, 6.8f * u)
                lineTo(10.8f * u, 6.8f * u)
            }
        }

        Glyph.Sliders -> {
            line(4f, 7f, 6.6f, 7f)
            ring(9f, 7f, 2.2f)
            line(11.4f, 7f, 20f, 7f)
            line(4f, 12f, 13.6f, 12f)
            ring(16f, 12f, 2.2f)
            line(18.4f, 12f, 20f, 12f)
            line(4f, 17f, 8.6f, 17f)
            ring(11f, 17f, 2.2f)
            line(13.4f, 17f, 20f, 17f)
        }

        Glyph.Plus -> {
            line(12f, 5f, 12f, 19f)
            line(5f, 12f, 19f, 12f)
        }

        Glyph.Minus -> line(5f, 12f, 19f, 12f)

        Glyph.Folder -> strokePath {
            moveTo(3.5f * u, 7.3f * u)
            quadraticTo(3.5f * u, 5.6f * u, 5.2f * u, 5.6f * u)
            lineTo(9.3f * u, 5.6f * u)
            lineTo(11.5f * u, 8.3f * u)
            lineTo(18.8f * u, 8.3f * u)
            quadraticTo(20.5f * u, 8.3f * u, 20.5f * u, 10f * u)
            lineTo(20.5f * u, 17.1f * u)
            quadraticTo(20.5f * u, 18.8f * u, 18.8f * u, 18.8f * u)
            lineTo(5.2f * u, 18.8f * u)
            quadraticTo(3.5f * u, 18.8f * u, 3.5f * u, 17.1f * u)
            close()
        }

        Glyph.Eye, Glyph.EyeOff -> {
            strokePath {
                moveTo(2.8f * u, 12f * u)
                quadraticTo(7f * u, 5.6f * u, 12f * u, 5.6f * u)
                quadraticTo(17f * u, 5.6f * u, 21.2f * u, 12f * u)
                quadraticTo(17f * u, 18.4f * u, 12f * u, 18.4f * u)
                quadraticTo(7f * u, 18.4f * u, 2.8f * u, 12f * u)
                close()
            }
            dot(12f, 12f, 2.5f)
            if (glyph == Glyph.EyeOff) {
                line(4.5f, 4.5f, 19.5f, 19.5f, width = 2.1f)
            }
        }

        Glyph.Info -> {
            ring(12f, 12f, 8.6f)
            line(12f, 11.2f, 12f, 16.4f)
            dot(12f, 8f, 1.15f)
        }
    }
}
