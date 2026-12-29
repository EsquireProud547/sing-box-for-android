package io.nekohasekai.sfa.compose

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

@Composable
fun LineChart(
    data: List<Float>,
    modifier: Modifier = Modifier,
    lineColor: Color = MaterialTheme.colorScheme.primary,
    gridColor: Color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
    animate: Boolean = true,
) {
    val animationProgress = remember(animate) { Animatable(if (animate) 0f else 1f) }
    val gridDashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(10f, 10f), 0f) }
    val linePath = remember { Path() }
    val fillPath = remember { Path() }

    if (animate) {
        LaunchedEffect(data) {
            animationProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 300),
            )
        }
    }

    Canvas(
        modifier =
        modifier
            .fillMaxWidth()
            .height(80.dp),
    ) {
        val width = size.width
        val height = size.height
        var peak = 1f
        for (i in data.indices) {
            val v = data[i]
            if (v > peak) peak = v
        }
        val maxValue = peak * 1.2f // Add 20% padding
        val pointCount = data.size

        // Draw horizontal grid lines
        val gridLineCount = 3
        val gridStrokeWidth = 1.dp.toPx()
        for (i in 0..gridLineCount) {
            val y = height * i / gridLineCount
            drawLine(
                color = gridColor,
                start = Offset(0f, y),
                end = Offset(width, y),
                strokeWidth = gridStrokeWidth,
                pathEffect = gridDashEffect,
            )
        }

        if (pointCount > 1) {
            linePath.rewind()
            fillPath.rewind()
            val spacing = width / (pointCount - 1).toFloat()
            val progress = if (animate) animationProgress.value else 1f

            val firstY = height * (1f - (data[0] / maxValue).coerceIn(0f, 1f))
            linePath.moveTo(0f, firstY)
            fillPath.moveTo(0f, firstY)

            var lastX = 0f
            for (i in 1 until pointCount) {
                val pointIndex = (i * progress).toInt().coerceAtMost(pointCount - 1)
                if (i <= pointIndex) {
                    val x = i * spacing
                    val y = height * (1f - (data[i] / maxValue).coerceIn(0f, 1f))
                    linePath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                    lastX = x
                }
            }

            // Draw the line
            drawPath(
                path = linePath,
                color = lineColor,
                style =
                Stroke(
                    width = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                ),
            )

            // Draw fill under the line
            fillPath.lineTo(lastX, height)
            fillPath.lineTo(0f, height)
            fillPath.close()
            drawPath(
                path = fillPath,
                color = lineColor.copy(alpha = 0.1f),
            )
        }
    }
}
