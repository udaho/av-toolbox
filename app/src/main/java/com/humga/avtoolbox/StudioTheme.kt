package com.humga.avtoolbox

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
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
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val Ink = Color(0xFF14121D)
internal val Panel = Color(0xFF201C2B)
internal val Raised = Color(0xFF2A2439)
internal val Line = Color(0xFF3A324A)
internal val Paper = Color(0xFFF6F1FA)
internal val Muted = Color(0xFFBDB3CC)
internal val Lilac = Color(0xFFCBBAFA)
internal val Lime = Color(0xFFE0FA76)
internal val Warning = Color(0xFFFFBBBE)

private fun type(
    size: Int,
    height: Int,
    weight: FontWeight,
    spacing: Double = 0.0,
): TextStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = height.sp,
    letterSpacing = spacing.sp,
)

private val studioTypography = Typography(
    displaySmall = type(42, 46, FontWeight.Bold, -1.8),
    headlineSmall = type(25, 32, FontWeight.Bold, -0.5),
    titleLarge = type(22, 28, FontWeight.Bold, -0.4),
    titleMedium = type(17, 23, FontWeight.SemiBold, -0.1),
    bodyLarge = type(16, 24, FontWeight.Normal),
    bodyMedium = type(14, 20, FontWeight.Normal, 0.03),
    bodySmall = type(12, 17, FontWeight.Normal, 0.05),
    labelLarge = type(14, 20, FontWeight.SemiBold, 0.1),
    labelMedium = type(12, 16, FontWeight.SemiBold, 0.15),
)

@Composable
internal fun AVToolboxTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Lime,
            onPrimary = Ink,
            secondary = Lilac,
            onSecondary = Ink,
            background = Ink,
            onBackground = Paper,
            surface = Panel,
            onSurface = Paper,
            surfaceVariant = Raised,
            onSurfaceVariant = Muted,
            outline = Line,
            error = Warning,
        ),
        typography = studioTypography,
        content = content,
    )
}

internal enum class Mark {
    WAVE, VIDEO, FOLDER, PLAY, PAUSE, CHECK, CHEVRON, DOWNLOAD, SHARE, FILE, CLOSE, LOCK, REPLAY, SETTINGS, BACK,
    UNDO, REDO, ZOOM_IN, ZOOM_OUT, EARLIER, LATER, PREVIOUS_FRAME, NEXT_FRAME, SET_START, SET_END, COLLAPSE,
}

@Composable
internal fun Glyph(
    mark: Mark,
    color: Color,
    size: Dp = 20.dp,
    description: String? = null,
) {
    val semantics = if (description == null) Modifier else Modifier.semantics {
        contentDescription = description
    }
    Canvas(Modifier.size(size).then(semantics)) {
        scale(this.size.width / 24f, this.size.height / 24f, pivot = Offset.Zero) {
            val stroke = Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            when (mark) {
                Mark.WAVE -> {
                    val heights = listOf(5f, 11f, 17f, 10f, 5f)
                    heights.forEachIndexed { index, height ->
                        val x = 4f + 4f * index
                        drawLine(color, Offset(x, 12f - height / 2), Offset(x, 12f + height / 2), 1.9f, StrokeCap.Round)
                    }
                }
                Mark.VIDEO -> {
                    drawRoundRect(color, Offset(2.5f, 4.5f), Size(19f, 15f), CornerRadius(3f), style = stroke)
                    polygon(9f, 8.5f, 15.5f, 12f, 9f, 15.5f, close = true, color = color)
                }
                Mark.FOLDER -> polygon(
                    2.5f, 7f, 2.5f, 18.8f, 21.5f, 18.8f, 21.5f, 8.4f,
                    11.4f, 8.4f, 8.7f, 5.2f, 2.5f, 5.2f, close = true, color = color, stroke = stroke,
                )
                Mark.PLAY -> polygon(7f, 4f, 20f, 12f, 7f, 20f, close = true, color = color)
                Mark.PAUSE -> {
                    drawRoundRect(color, Offset(6f, 4.5f), Size(3.7f, 15f), CornerRadius(1f))
                    drawRoundRect(color, Offset(14.3f, 4.5f), Size(3.7f, 15f), CornerRadius(1f))
                }
                Mark.CHECK -> polygon(4.5f, 12f, 9.5f, 17f, 19.5f, 7f, color = color, stroke = stroke)
                Mark.CHEVRON -> polygon(6.7f, 9.4f, 12f, 14.8f, 17.3f, 9.4f, color = color, stroke = stroke)
                Mark.DOWNLOAD -> {
                    polygon(12f, 3f, 12f, 15.3f, color = color, stroke = stroke)
                    polygon(6.8f, 10.6f, 12f, 15.8f, 17.2f, 10.6f, color = color, stroke = stroke)
                    polygon(4f, 17.5f, 4f, 21f, 20f, 21f, 20f, 17.5f, color = color, stroke = stroke)
                }
                Mark.SHARE -> {
                    polygon(6f, 12f, 18f, 5f, color = color, stroke = stroke)
                    polygon(6f, 12f, 18f, 19f, color = color, stroke = stroke)
                    listOf(Offset(5f, 12f), Offset(19f, 4.5f), Offset(19f, 19.5f)).forEach {
                        drawCircle(color, 2.8f, it)
                    }
                }
                Mark.FILE -> {
                    polygon(5f, 3f, 14f, 3f, 19f, 8f, 19f, 21f, 5f, 21f, close = true, color = color, stroke = stroke)
                    polygon(13.6f, 3.5f, 13.6f, 8.6f, 18.5f, 8.6f, color = color, stroke = stroke)
                    polygon(8.5f, 14.5f, 15.5f, 14.5f, color = color, stroke = stroke)
                }
                Mark.CLOSE -> {
                    polygon(6f, 6f, 18f, 18f, color = color, stroke = stroke)
                    polygon(6f, 18f, 18f, 6f, color = color, stroke = stroke)
                }
                Mark.LOCK -> {
                    drawArc(color, 180f, 180f, false, Offset(8f, 4f), Size(8f, 8f), style = stroke)
                    drawRoundRect(color, Offset(5.5f, 10f), Size(13f, 10f), CornerRadius(2f), style = stroke)
                    drawCircle(color, 1f, Offset(12f, 15f))
                }
                Mark.REPLAY -> {
                    drawArc(color, 220f, 290f, false, Offset(4.5f, 4.5f), Size(15f, 15f), style = stroke)
                    polygon(4.5f, 5f, 4.5f, 10.6f, 10f, 10.6f, color = color, stroke = stroke)
                }
                Mark.SETTINGS -> {
                    polygon(9f, 3f, 15f, 3f, 16f, 5.8f, 19f, 6f, 21.5f, 10f,
                        19.8f, 12f, 21.5f, 14f, 19f, 18f, 16f, 18.2f, 15f, 21f,
                        9f, 21f, 8f, 18.2f, 5f, 18f, 2.5f, 14f, 4.2f, 12f,
                        2.5f, 10f, 5f, 6f, 8f, 5.8f, close = true, color = color, stroke = stroke)
                    drawCircle(color, 3.1f, Offset(12f, 12f), style = stroke)
                }
                Mark.BACK -> {
                    polygon(20f, 12f, 5f, 12f, color = color, stroke = stroke)
                    polygon(11f, 6f, 5f, 12f, 11f, 18f, color = color, stroke = stroke)
                }
                Mark.UNDO, Mark.REDO -> {
                    val flip = if (mark == Mark.UNDO) 1f else -1f
                    scale(flip, 1f, pivot = Offset(12f, 12f)) {
                        polygon(8.5f, 4.5f, 3.5f, 9.5f, 8.5f, 14.5f, color = color, stroke = stroke)
                        val curve = Path().apply {
                            moveTo(4f, 9.5f)
                            lineTo(14.5f, 9.5f)
                            cubicTo(22f, 9.5f, 22f, 19.5f, 14.5f, 19.5f)
                            lineTo(11f, 19.5f)
                        }
                        drawPath(curve, color, style = stroke)
                    }
                }
                Mark.ZOOM_IN, Mark.ZOOM_OUT -> {
                    drawCircle(color, 6f, Offset(10f, 10f), style = stroke)
                    polygon(14.5f, 14.5f, 20f, 20f, color = color, stroke = stroke)
                    polygon(7f, 10f, 13f, 10f, color = color, stroke = stroke)
                    if (mark == Mark.ZOOM_IN) polygon(10f, 7f, 10f, 13f, color = color, stroke = stroke)
                }
                Mark.EARLIER, Mark.LATER -> {
                    val flip = if (mark == Mark.EARLIER) 1f else -1f
                    scale(flip, 1f, pivot = Offset(12f, 12f)) {
                        polygon(14.5f, 6f, 8.5f, 12f, 14.5f, 18f, color = color, stroke = stroke)
                    }
                }
                Mark.PREVIOUS_FRAME, Mark.NEXT_FRAME -> {
                    val flip = if (mark == Mark.NEXT_FRAME) 1f else -1f
                    scale(flip, 1f, pivot = Offset(12f, 12f)) {
                        polygon(6f, 6f, 15f, 12f, 6f, 18f, close = true, color = color, stroke = stroke)
                        polygon(18f, 6f, 18f, 18f, color = color, stroke = stroke)
                    }
                }
                Mark.SET_START, Mark.SET_END -> {
                    val flip = if (mark == Mark.SET_START) 1f else -1f
                    scale(flip, 1f, pivot = Offset(12f, 12f)) {
                        polygon(8f, 5f, 5f, 5f, 5f, 19f, 8f, 19f, color = color, stroke = stroke)
                        polygon(18.5f, 12f, 9.5f, 12f, 13.5f, 8f, color = color, stroke = stroke)
                        polygon(9.5f, 12f, 13.5f, 16f, color = color, stroke = stroke)
                    }
                }
                Mark.COLLAPSE -> polygon(6.5f, 14.8f, 12f, 9.4f, 17.5f, 14.8f, color = color, stroke = stroke)
            }
        }
    }
}

private fun DrawScope.polygon(
    vararg xy: Float,
    close: Boolean = false,
    color: Color,
    stroke: Stroke? = null,
) {
    val path = Path().apply {
        moveTo(xy[0], xy[1])
        for (index in 2 until xy.size step 2) lineTo(xy[index], xy[index + 1])
        if (close) close()
    }
    if (stroke != null) drawPath(path, color, style = stroke) else drawPath(path, color)
}
