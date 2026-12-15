package com.liu233.omtracker

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Worker coordinates are capture pixels. Never confirm from a cached frame. */
internal class RecoveryGate {
    private var pendingNs: Long? = null
    private var x = 0f
    private var y = 0f

    fun clear() { pendingNs = null }

    fun confirm(frameNs: Long, cx: Float, cy: Float, extent: Float,
                score: Float, appearance: Float, sameClass: Boolean): Boolean {
        val previous = pendingNs
        if ((score >= .78f && appearance >= .58f) ||
            (sameClass && score >= .64f && appearance >= .48f) ||
            (previous != null && frameNs - previous in 1L..400_000_000L &&
                hypot(cx - x, cy - y) < max(24f, extent * 1.4f))) {
            clear()
            return true
        }
        pendingNs = frameNs
        x = cx
        y = cy
        return false
    }
}

/** ReDetectWorker only. Proposes a crop for the neural probe, never a tracking result.
 * Block averages suppress monitor moire. Normalization removes global brightness changes. */
internal class RecoveryLocator {
    data class Patch(val x: Float, val y: Float, val width: Float, val height: Float)
    data class Match(val patch: Patch, val score: Float, val alternative: Float) {
        val unique get() = score >= .72f && score - alternative >= .085f
        val ambiguous get() = alternative >= .72f && !unique

        fun agrees(x: Float, y: Float, modelScore: Float, margin: Float) =
            unique && modelScore >= .40f && (margin >= .10f || modelScore >= .62f) &&
                abs(x - patch.x) <= .35f * patch.width && abs(y - patch.y) <= .35f * patch.height
    }
    private companion object {
        const val SIDE = 8
        const val COUNT = SIDE * SIDE
        const val KEEP = 12
    }

    private val reference = FloatArray(COUNT)
    private var ready = false
    private var integral = IntArray(0)
    private var row = ByteArray(0)
    private var stride = 0
    private val offsets = IntArray(COUNT)
    private var dx = 0
    private var dy = 0
    private val xs = IntArray(KEEP)
    private val ys = IntArray(KEEP)
    private val scores = FloatArray(KEEP)

    private fun prepare(rgba: ByteBuffer, width: Int, height: Int, rowBytes: Int) {
        stride = width + 1
        val required = stride * (height + 1)
        if (integral.size < required) integral = IntArray(required)
        if (row.size < width * 4) row = ByteArray(width * 4)
        val src = rgba.duplicate()
        val sat = integral
        sat.fill(0, 0, stride)
        for (y in 0 until height) {
            src.position(y * rowBytes)
            src.get(row, 0, width * 4)
            var sum = 0
            val base = (y + 1) * stride
            sat[base] = 0
            for (x in 0 until width) {
                val p = 4 * x
                sum += ((row[p].toInt() and 255) + 2 * (row[p+1].toInt() and 255) +
                    (row[p+2].toInt() and 255)) shr 2
                sat[base + x + 1] = sum + sat[base + x + 1 - stride]
            }
        }
    }

    private fun configure(w: Int, h: Int) {
        dx = w / SIDE
        dy = h / SIDE
        // Keep the whole interior at each scale, even with fractional cell widths.
        for (i in offsets.indices) {
            val x = ((i % SIDE + .5f) * w / SIDE - dx * .5f).roundToInt()
            val y = ((i / SIDE + .5f) * h / SIDE - dy * .5f).roundToInt()
            offsets[i] = y * stride + x
        }
    }

    private fun evaluate(x: Int, y: Int, initializing: Boolean = false): Float {
        val sat = integral
        val base = y * stride + x
        val down = dy * stride
        var sum = 0f
        var square = 0f
        var dot = 0f
        for (i in 0 until COUNT) {
            val p = base + offsets[i]
            val value = (sat[p] - sat[p + dx] - sat[p + down] + sat[p + down + dx]).toFloat()
            sum += value
            square += value * value
            if (initializing) reference[i] = value else dot += value * reference[i]
        }
        val energy = square - sum * sum / COUNT
        val floor = dx * dy * (if (initializing) 12f else 7f)
        if (energy <= COUNT * floor * floor) return 0f
        val norm = sqrt(energy)
        if (initializing) {
            for (i in reference.indices) reference[i] = (reference[i] - sum / COUNT) / norm
            return 1f
        }
        return (dot / norm).coerceIn(-1f, 1f)
    }

    fun select(rgba: ByteBuffer, width: Int, height: Int, rowBytes: Int, box: Patch) {
        ready = false
        val w = box.width.roundToInt()
        val h = box.height.roundToInt()
        if (w !in SIDE..width || h !in SIDE..height) return
        val x = (box.x - w / 2f).roundToInt().coerceIn(0, width - w)
        val y = (box.y - h / 2f).roundToInt().coerceIn(0, height - h)
        prepare(rgba, width, height, rowBytes)
        configure(w, h)
        ready = evaluate(x, y, initializing = true) > 0f
    }

    fun locate(
        rgba: ByteBuffer, width: Int, height: Int, rowBytes: Int,
        left: Int, top: Int, right: Int, bottom: Int, boxWidth: Float, boxHeight: Float
    ): Match? {
        if (!ready) return null
        val w = boxWidth.roundToInt()
        val h = boxHeight.roundToInt()
        val x0 = max(0, left)
        val y0 = max(0, top)
        val x1 = min(width, right) - w
        val y1 = min(height, bottom) - h
        if (min(w, h) < SIDE || x0 > x1 || y0 > y1) return null
        prepare(rgba, width, height, rowBytes)
        configure(w, h)
        scores.fill(0f)
        // Bound the work on high-resolution snapshots of very small subjects.
        val minStep = max(1, sqrt((x1-x0).toFloat() * (y1-y0) / 55_000f).roundToInt())
        val stepX = max(minStep, w / 7)
        val stepY = max(minStep, h / 7)
        for (y in y0..y1 step stepY) for (x in x0..x1 step stepX) {
            val score = evaluate(x, y)
            if (score < .43f) continue
            var slot = 0
            for (i in scores.indices) {
                if (abs(x - xs[i]) < w * .45f && abs(y - ys[i]) < h * .45f && scores[i] > 0f) {
                    slot = i
                    break
                }
                if (scores[i] < scores[slot]) slot = i
            }
            if (score > scores[slot]) {
                xs[slot] = x
                ys[slot] = y
                scores[slot] = score
            }
        }

        // Refine every independent peak before comparing the two best matches.
        var best = -1
        for (i in scores.indices) {
            if (scores[i] <= 0f) continue
            var sx = stepX
            var sy = stepY
            do {
                sx = max(1, sx / 2)
                sy = max(1, sy / 2)
                val cx = xs[i]
                val cy = ys[i]
                for (yy in -1..1) for (xx in -1..1) {
                    val x = (cx + xx * sx).coerceIn(x0, x1)
                    val y = (cy + yy * sy).coerceIn(y0, y1)
                    val score = evaluate(x, y)
                    if (score > scores[i]) {
                        scores[i] = score
                        xs[i] = x
                        ys[i] = y
                    }
                }
            } while (sx > 1 || sy > 1)
            if (best < 0 || scores[i] > scores[best]) best = i
        }
        if (best < 0 || scores[best] < .65f) return null
        var second = 0f
        for (i in scores.indices) {
            if (abs(xs[i] - xs[best]) >= w * .5f || abs(ys[i] - ys[best]) >= h * .5f)
                second = max(second, scores[i])
        }
        return Match(Patch(xs[best] + w/2f, ys[best] + h/2f, w.toFloat(), h.toFloat()),
            scores[best], second)
    }
}
