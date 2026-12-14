package com.liu233.omtracker

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Self-drawn 24x24 HyperOS/Miuix-style rounded stroke navigation icons (zero icon-library dependency).
 * Uniform 2.0dp stroke width, round caps & joins, tinted automatically by NavigationBarItem.
 */
object NavIcons {
    private val strokeColor = SolidColor(Color.Black)
    private const val STROKE = 2.0f

    private fun PathBuilder.roundedRect(l: Float, t: Float, r: Float, b: Float, rad: Float) {
        val rr = rad.coerceAtMost(minOf((r - l) * 0.5f, (b - t) * 0.5f))
        moveTo(l + rr, t)
        lineTo(r - rr, t)
        arcTo(rr, rr, 0f, false, true, r, t + rr)
        lineTo(r, b - rr)
        arcTo(rr, rr, 0f, false, true, r - rr, b)
        lineTo(l + rr, b)
        arcTo(rr, rr, 0f, false, true, l, b - rr)
        lineTo(l, t + rr)
        arcTo(rr, rr, 0f, false, true, l + rr, t)
        close()
    }

    private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
        moveTo(cx + r, cy)
        arcTo(r, r, 0f, true, false, cx - r, cy)
        arcTo(r, r, 0f, true, false, cx + r, cy)
        close()
    }

    /** S2: 运行脉搏 (状态) */
    val Status: ImageVector by lazy {
        ImageVector.Builder(
            name = "NavStatus",
            defaultWidth = 24.dp, defaultHeight = 24.dp,
            viewportWidth = 24f, viewportHeight = 24f
        ).apply {
            path(
                stroke = strokeColor,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                roundedRect(3.5f, 4.2f, 20.5f, 19.8f, 4.2f)
                moveTo(6.8f, 12.2f)
                lineTo(9.4f, 12.2f)
                lineTo(11.1f, 8.6f)
                lineTo(13.2f, 15.4f)
                lineTo(14.8f, 12.2f)
                lineTo(17.2f, 12.2f)
            }
        }.build()
    }

    /** G4: L臂稳定器 (云台) */
    val Gimbal: ImageVector by lazy {
        ImageVector.Builder(
            name = "NavGimbal",
            defaultWidth = 24.dp, defaultHeight = 24.dp,
            viewportWidth = 24f, viewportHeight = 24f
        ).apply {
            path(
                stroke = strokeColor,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // Horizontal phone head
                roundedRect(7.5f, 3.5f, 19.0f, 10.3f, 2.0f)
                // L-shaped gimbal arm
                moveTo(7.5f, 6.9f)
                lineTo(5.6f, 6.9f)
                arcTo(1.6f, 1.6f, 0f, false, false, 4.0f, 8.5f)
                lineTo(4.0f, 12.5f)
                arcTo(2.0f, 2.0f, 0f, false, false, 6.0f, 14.5f)
                lineTo(12.0f, 14.5f)
                // Handle grip
                roundedRect(10.2f, 14.5f, 13.8f, 20.7f, 1.6f)
            }
        }.build()
    }

    /** F1: 框选聚焦 (跟随) */
    val Follow: ImageVector by lazy {
        ImageVector.Builder(
            name = "NavFollow",
            defaultWidth = 24.dp, defaultHeight = 24.dp,
            viewportWidth = 24f, viewportHeight = 24f
        ).apply {
            path(
                stroke = strokeColor,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // Top-left corner
                moveTo(4.2f, 8.5f)
                lineTo(4.2f, 6.2f)
                arcTo(2.0f, 2.0f, 0f, false, true, 6.2f, 4.2f)
                lineTo(8.5f, 4.2f)
                // Top-right corner
                moveTo(15.5f, 4.2f)
                lineTo(17.8f, 4.2f)
                arcTo(2.0f, 2.0f, 0f, false, true, 19.8f, 6.2f)
                lineTo(19.8f, 8.5f)
                // Bottom-right corner
                moveTo(19.8f, 15.5f)
                lineTo(19.8f, 17.8f)
                arcTo(2.0f, 2.0f, 0f, false, true, 17.8f, 19.8f)
                lineTo(15.5f, 19.8f)
                // Bottom-left corner
                moveTo(8.5f, 19.8f)
                lineTo(6.2f, 19.8f)
                arcTo(2.0f, 2.0f, 0f, false, true, 4.2f, 17.8f)
                lineTo(4.2f, 15.5f)
                // Center target ring
                circle(12f, 12f, 2.7f)
            }
        }.build()
    }

    /** Rounded hexagon + center ring (设置, self-drawn matching Miuix silhouette) */
    val Settings: ImageVector by lazy {
        ImageVector.Builder(
            name = "NavSettings",
            defaultWidth = 24.dp, defaultHeight = 24.dp,
            viewportWidth = 24f, viewportHeight = 24f
        ).apply {
            path(
                stroke = strokeColor,
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(10.4f, 3.4f)
                arcTo(3.2f, 3.2f, 0f, false, true, 13.6f, 3.4f)
                lineTo(19.0f, 6.5f)
                arcTo(3.2f, 3.2f, 0f, false, true, 20.6f, 9.3f)
                lineTo(20.6f, 14.7f)
                arcTo(3.2f, 3.2f, 0f, false, true, 19.0f, 17.5f)
                lineTo(13.6f, 20.6f)
                arcTo(3.2f, 3.2f, 0f, false, true, 10.4f, 20.6f)
                lineTo(5.0f, 17.5f)
                arcTo(3.2f, 3.2f, 0f, false, true, 3.4f, 14.7f)
                lineTo(3.4f, 9.3f)
                arcTo(3.2f, 3.2f, 0f, false, true, 5.0f, 6.5f)
                close()
                circle(12f, 12f, 3.1f)
            }
        }.build()
    }
}
