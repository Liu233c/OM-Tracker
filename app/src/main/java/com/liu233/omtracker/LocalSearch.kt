package com.liu233.omtracker

import android.graphics.RectF
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt

/** A frozen, low-resolution luminance template guides the neural search on fast turns.
 * No detection or motor command can come from correlation alone. */
internal class LocalSearch {
    private companion object {
        const val SIDE = 16
        const val SIZE = SIDE * 6
        const val CENTER = (SIZE - SIDE) / 2
        const val SAMPLES = (SIDE - 2) * (SIDE - 2)
    }

    private val pixels = ByteBuffer.allocateDirect(OutlineSearch.SIZE * OutlineSearch.SIZE * 4)
    private val rgba = ByteArray(pixels.capacity())
    private val luma = IntArray(OutlineSearch.SIZE * OutlineSearch.SIZE)
    private val outline = OutlineSearch()
    private var initialW = 0f
    private var initialH = 0f
    private var outlineStreak = 0
    private val template = FloatArray(SAMPLES)
    private val coarse = FloatArray((CENTER + 1) * (CENTER + 1))
    private val box = RectF()
    private var textured = false
    private var moving = 0
    private var matchQuality = 0f
    var confirmedMotion = false
        private set

    fun refine(gpu: GpuFrameCapture, target: RectF): RectF {
        val w = target.width()
        val h = target.height()
        if (minOf(w, h) < 24f || maxOf(w, h) > 148f || w / h !in .5f..2f) return target
        val n = SelectionDetail.SIDE
        gpu.readRegionRgba(target.left / gpu.width, target.top / gpu.height,
            target.right / gpu.width, target.bottom / gpu.height, n, n, pixels)
        val bounds = SelectionDetail.find(IntArray(n * n) { luminance(it) }) ?: return target
        return RectF(target.left + w * bounds.left / n, target.top + h * bounds.top / n,
            target.left + w * bounds.right / n, target.top + h * bounds.bottom / n)
    }

    private fun luminance(i: Int): Int {
        val r = pixels.get(i * 4).toInt() and 255
        val g = pixels.get(i * 4 + 1).toInt() and 255
        val b = pixels.get(i * 4 + 2).toInt() and 255
        return (r + 2 * g + b) shr 2
    }

    fun select(gpu: GpuFrameCapture, target: RectF) {
        resetPosition(target)
        outline.clear()
        initialW = target.width()
        initialH = target.height()
        if (minOf(initialW, initialH) >= 14f && maxOf(initialW, initialH) <= 128f) {
            val n = OutlineSearch.SIDE
            gpu.readRegionRgba(target.left / gpu.width, target.top / gpu.height,
                target.right / gpu.width, target.bottom / gpu.height, n, n, pixels)
            outline.select(IntArray(n*n) { luminance(it) })
        }
        read(gpu, SIDE, null, 0f)
        // Skip the outer edge normally covered by the selection brackets.
        var i = 0
        var sum = 0f
        for (y in 1 until SIDE - 1) for (x in 1 until SIDE - 1) {
            val value = luma[y * SIDE + x].toFloat()
            template[i++] = value
            sum += value
        }
        var energy = 0f
        for (j in template.indices) {
            template[j] -= sum / SAMPLES
            energy += template[j] * template[j]
        }
        textured = energy > SAMPLES * 12f * 12f
        if (textured) {
            val norm = sqrt(energy)
            for (j in template.indices) template[j] /= norm
        }
    }

    fun resetPosition(target: RectF) {
        box.set(target)
        outlineStreak = 0
        moving = 0
        confirmedMotion = false
    }

    fun adjust(target: RectF) {
        box.set(target)
    }

    private fun read(gpu: GpuFrameCapture, size: Int, erase: RectF?, band: Float,
                     shiftX: Float = 0f, shiftY: Float = 0f) {
        val rx = box.width() * size / (2 * SIDE)
        val ry = box.height() * size / (2 * SIDE)
        val cx = box.centerX() + shiftX
        val cy = box.centerY() + shiftY
        gpu.readRegionRgba((cx - rx) / gpu.width, (cy - ry) / gpu.height,
            (cx + rx) / gpu.width, (cy + ry) / gpu.height, size, size, pixels, erase, band)
        readLuma(size)
    }

    private fun readLuma(size: Int) {
        pixels.get(rgba, 0, size * size * 4)
        for (i in 0 until size * size) {
            val p = 4 * i
            luma[i] = ((rgba[p].toInt() and 255) + 2 * (rgba[p + 1].toInt() and 255) +
                (rgba[p + 2].toInt() and 255)) shr 2
        }
    }

    private fun correlation(x: Int, y: Int): Float {
        var sum = 0
        var squares = 0
        var dot = 0f
        var index = 0
        for (row in 1 until SIDE - 1) {
            var offset = (row + y) * SIZE + x + 1
            for (col in 1 until SIDE - 1) {
                val value = luma[offset++]
                sum += value
                squares += value * value
                dot += template[index++] * value
            }
        }
        val energy = squares - sum.toFloat() * sum / SAMPLES
        return if (energy > SAMPLES * 8f * 8f) dot / sqrt(energy) else 0f
    }

    // Return only an unambiguous match. Repeated textures leave the model in charge.
    private fun locate(): Int {
        matchQuality = 0f
        var best = 0f
        var bx = 0
        var by = 0
        var index = 0
        for (y in 0..2 * CENTER step 2) for (x in 0..2 * CENTER step 2) {
            val score = correlation(x, y)
            coarse[index++] = score
            if (score > best) {
                best = score
                bx = x
                by = y
            }
        }
        if (best < .48f) return -1
        var result = by * SIZE + bx
        for (y in maxOf(0, by - 1)..minOf(2 * CENTER, by + 1))
            for (x in maxOf(0, bx - 1)..minOf(2 * CENTER, bx + 1)) {
                val score = correlation(x, y)
                if (score > best) {
                    best = score
                    result = y * SIZE + x
                }
            }
        // Compare against the final peak, not an earlier running maximum.
        var second = 0f
        index = 0
        for (y in 0..2 * CENTER step 2) for (x in 0..2 * CENTER step 2) {
            val score = coarse[index++]
            if (abs(x - result % SIZE) >= SIDE / 2 || abs(y - result / SIZE) >= SIDE / 2)
                second = maxOf(second, score)
        }
        if (best - second >= .14f) matchQuality = best
        return if (best >= .65f && best - second >= .09f) result else -1
    }

    fun track(
        tracker: VisualTracker, gpu: GpuFrameCapture, roi: RectF, erase: RectF?, band: Float,
        misses: Int, anchorSimilarity: Float, predX: Float, predY: Float, pipeline: Boolean,
        searchX: Float = 0f, searchY: Float = 0f, allowSupport: Boolean = false
    ): VisualTracker.Result? {
        confirmedMotion = false
        val w = box.width().coerceAtLeast(8f)
        val h = box.height().coerceAtLeast(8f)
        val fast = moving > 0 || misses > 0 || abs(predX) > w * .10f || abs(predY) > h * .10f
        var dx = predX
        var dy = predY
        var guided = false
        var outlined = false
        val detail = tracker is VitTrackTracker && minOf(w, h) < 80f && textured
        var referenceX = Float.NaN
        var referenceY = Float.NaN
        if (detail && outline.ready) {
            val n = OutlineSearch.SIZE
            val cx = box.centerX() + searchX.coerceIn(-initialW, initialW)
            val cy = box.centerY() + searchY.coerceIn(-initialH, initialH)
            val rx = initialW * n / (2 * OutlineSearch.SIDE)
            val ry = initialH * n / (2 * OutlineSearch.SIDE)
            gpu.readRegionRgba((cx-rx)/gpu.width, (cy-ry)/gpu.height, (cx+rx)/gpu.width,
                (cy+ry)/gpu.height, n, n, pixels, erase, band)
            readLuma(n)
            val at = outline.locate(luma)
            if (at >= 0) {
                val mx = cx + (at % n - OutlineSearch.CENTER) * initialW / OutlineSearch.SIDE
                val my = cy + (at / n - OutlineSearch.CENTER) * initialH / OutlineSearch.SIDE
                if (roi.contains(mx, my)) {
                    dx = mx - box.centerX()
                    dy = my - box.centerY()
                    guided = true
                    outlined = true
                }
            }
        }
        matchQuality = 0f
        val searched = !outlined && textured && (fast || minOf(w, h) < 64f || detail)
        if (searched) {
            // On the first miss the subject may just have reversed. Preserve
            // both sides of the search window until a longer gap is evident.
            val lookAhead = detail && misses >= 2
            val shiftX = if (lookAhead) searchX.coerceIn(-1.6f * w, 1.6f * w) else 0f
            val shiftY = if (lookAhead) searchY.coerceIn(-1.6f * h, 1.6f * h) else 0f
            read(gpu, SIZE, erase, band, shiftX, shiftY)
            val match = locate()
            if (match >= 0) {
                val x = match % SIZE - CENTER
                val y = match / SIZE - CENTER
                val matchX = shiftX + x * w / SIDE
                val matchY = shiftY + y * h / SIDE
                if (roi.contains(box.centerX() + matchX, box.centerY() + matchY)) {
                    referenceX = matchX
                    referenceY = matchY
                    // A remote secondary peak can be stronger than the target
                    // for one frame. Require a clear lead before a large jump.
                    val distant = abs(matchX - predX) > 1.8f * w || abs(matchY - predY) > 1.8f * h
                    if ((!distant || matchQuality >= .75f) &&
                        (abs(x) >= 4 || abs(y) >= 4 || misses > 0)) {
                        dx = matchX
                        dy = matchY
                        guided = true
                    }
                }
            }
        }
        val scale = when {
            outlined -> .68f
            guided -> 1f
            misses > 0 -> 1.30f
            detail -> 1f
            fast -> 1.13f
            else -> 1f
        }
        if (detail && fast && !guided && misses == 0 && abs(searchX) <= w * .55f && abs(searchY) <= h * .55f) {
            // A large change of background can make the anchor ambiguous.
            // Keep the search near the subject's last measured trajectory.
            dx = searchX.coerceIn(-w, w)
            dy = searchY.coerceIn(-h, h)
        }
        var result = tracker.trackFromGpu(gpu, roi, erase, band, scale, anchorSimilarity,
            dx, dy, pipeline && !fast && !guided && !detail) ?: return null
        // Give a marginal narrow crop its original context if there is time.
        // An outline cannot validate itself. Require a clear model peak on it.
        if (outlined && misses == 0 && result.score < .34f && result.inferMs < 36f) {
            tracker.softAdjust(box)
            val retry = tracker.trackFromGpu(gpu, roi, erase, band, 1f, anchorSimilarity, dx, dy, false)
            if (retry != null && retry.score >= .40f && retry.peakMargin >= .10f &&
                abs(retry.box.centerX() - box.centerX() - dx) < .25f * w &&
                abs(retry.box.centerY() - box.centerY() - dy) < .25f * h) {
                result = retry.copy(inferMs = result.inferMs + retry.inferMs)
            }
        }
        // A reversal can put the subject at the edge of a velocity-led crop.
        // Verify a marginal displaced peak on the same frame before losing
        // the next crop. Don't retry on slow frames or while already lost.
        if (detail && fast && !guided && misses == 0 && result.inferMs < 50f &&
            result.score in .24f..<.34f) {
            val tx = result.box.centerX() - box.centerX()
            val ty = result.box.centerY() - box.centerY()
            if ((abs(tx - dx) > w * .5f || abs(ty - dy) > h * .5f) &&
                abs(tx) < w * 1.5f && abs(ty) < h * 1.5f) {
                tracker.softAdjust(box)
                val retry = tracker.trackFromGpu(gpu, roi, erase, band, 1f, anchorSimilarity, tx, ty, false)
                if (retry != null && retry.score >= .50f && retry.peakMargin >= .12f &&
                    abs(retry.box.centerX() - result.box.centerX()) < .25f * w &&
                    abs(retry.box.centerY() - result.box.centerY()) < .25f * h) {
                    result = retry.copy(inferMs = result.inferMs + retry.inferMs)
                }
            }
        }
        val mx = result.box.centerX() - box.centerX()
        val my = result.box.centerY() - box.centerY()
        val weak = allowSupport && textured && misses == 0 &&
            result.score in .24f..<.34f && result.peakMargin >= .09f
        // Large, slowly moving targets normally skip template search. On a
        // borderline model result check the current texture before giving up.
        if (weak && !searched && !outlined) {
            read(gpu, SIZE, erase, band)
            val match = locate()
            if (match >= 0) {
                referenceX = (match % SIZE - CENTER) * w / SIDE
                referenceY = (match / SIZE - CENTER) * h / SIDE
            }
        }
        val supported = weak && matchQuality >= .75f &&
            abs(mx - referenceX) <= minOf(.22f * w, .025f * roi.width()) &&
            abs(my - referenceY) <= minOf(.22f * h, .025f * roi.height()) &&
            abs(mx) < .045f * roi.width() && abs(my) < .045f * roi.height()
        val uncertainRecovery = detail && misses > 0 && !guided && result.score < .40f
        // A suddenly missing contour plus a displaced weak peak is often
        // a nearby icon. Keep the last measured position for the next search.
        val switched = outlineStreak >= 2 && !guided && result.score < .62f &&
            (misses > 0 || abs(mx - searchX) > .48f * w || abs(my - searchY) > .48f * h)
        val tolerance = if (outlined) .40f else .60f
        if ((!supported && result.score < .34f) || uncertainRecovery || switched ||
            (guided && (abs(mx - dx) > w * tolerance || abs(my - dy) > h * tolerance))) {
            // Do not let a rejected location become the center of the next crop.
            if (guided) tracker.relock(box) else tracker.softAdjust(box)
            return if (result.score < .34f) result else result.copy(score = 0f)
        }
        moving = if (abs(mx) > .20f * w || abs(my) > .20f * h) 5 else (moving - 1).coerceAtLeast(0)
        outlineStreak = if (outlined) minOf(5, outlineStreak + 1) else maxOf(0, outlineStreak - 1)
        confirmedMotion = guided && misses == 0 && abs(mx - dx) <= .24f * w && abs(my - dy) <= .24f * h
        box.set(result.box)
        if (supported) tracker.softAdjust(box)
        return if (supported) result.copy(corroborated = true) else result
    }
}
