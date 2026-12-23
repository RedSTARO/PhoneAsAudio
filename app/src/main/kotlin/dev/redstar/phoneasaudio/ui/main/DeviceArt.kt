package dev.redstar.phoneasaudio.ui.main

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.redstar.phoneasaudio.Bridge
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** A static cable motif at rest. Only actual PCM peaks change its amplitude. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun DeviceArt(connected: Boolean) {
    val colors = MaterialTheme.colorScheme
    val signal by Bridge.level.collectAsStateWithLifecycle()
    val level by animateFloatAsState(
        if (connected) signal else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(), label = "音频电平",
    )
    Canvas(Modifier.fillMaxWidth().height(106.dp)) {
        val u = min(size.width / 292f, size.height / 102f)
        val pc = center - Offset(103 * u, 0f)
        val phone = center + Offset(103 * u, 0f)
        val amplitude = level.coerceIn(0f, 1f)
        val wave = listOf(3, 7, 12, 6, 18, 27, 11, 16, 6, 12, 22, 15, 6, 9, 3)
        wave.forEachIndexed { i, h ->
            val x = center.x + (i - 7) * u * 7.5f
            val height = h * u * (if (connected) 0.18f + amplitude * 1.3f else 0.86f)
            drawLine(lerp(colors.primary, colors.tertiary, i / 14f), Offset(x, center.y - height),
                Offset(x, center.y + height), u * 4f, StrokeCap.Round)
        }
        val burst = Path().apply {
            for (i in 0..240) {
                val a = (i * 2 * PI / 240).toFloat()
                val r = u * (39f + 2.8f * cos(10f * a))
                val point = pc + Offset(cos(a) * r, sin(a) * r)
                if (i == 0) moveTo(point.x, point.y) else lineTo(point.x, point.y)
            }
            close()
        }
        drawPath(burst, colors.primary)
        val outline = Stroke(width = u * 3f, cap = StrokeCap.Round)
        rotate(-7f, pc) {
            drawRoundRect(colors.onPrimary, pc - Offset(u * 17f, u * 13f), Size(u * 34f, u * 22f),
                CornerRadius(u * 3f), style = outline)
            drawLine(colors.onPrimary, pc + Offset(-21 * u, 14 * u), pc + Offset(21 * u, 14 * u),
                3.5f * u, StrokeCap.Round)
        }
        rotate(9f, phone) {
            drawRoundRect(colors.tertiaryContainer, phone - Offset(36 * u, 36 * u), Size(72 * u, 72 * u),
                CornerRadius(25 * u))
            drawRoundRect(colors.onTertiaryContainer, phone - Offset(u * 11f, u * 19f),
                Size(u * 22f, u * 38f), CornerRadius(4.5f * u), style = outline)
            drawLine(colors.onTertiaryContainer, phone + Offset(-3 * u, 13.5f * u),
                phone + Offset(3 * u, 13.5f * u), 2.6f * u, StrokeCap.Round)
        }
        sparkle(center + Offset(48 * u, -34 * u), u * 6.5f, colors.primary)
        sparkle(center + Offset(-42 * u, 31 * u), u * 5f, colors.tertiary)
    }
}

private fun DrawScope.sparkle(at: Offset, size: Float, color: androidx.compose.ui.graphics.Color) {
    drawPath(Path().apply {
        moveTo(at.x, at.y - size)
        quadraticTo(at.x, at.y, at.x + size, at.y)
        quadraticTo(at.x, at.y, at.x, at.y + size)
        quadraticTo(at.x, at.y, at.x - size, at.y)
        quadraticTo(at.x, at.y, at.x, at.y - size)
    }, color)
}
