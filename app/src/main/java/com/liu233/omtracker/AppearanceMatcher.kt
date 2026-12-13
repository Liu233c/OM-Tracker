package com.liu233.omtracker

import android.graphics.RectF
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Anti-distractor appearance fingerprint (<0.12ms):
 * 1) 2x2 spatial HSV histogram (64-dim) + global HSV histogram (16-dim)
 * 2) 8x8 Zero-Mean Normalized Cross-Correlation (ZNCC) luminance structure patch (64-dim)
 *    -> distinguishes shape/contrast (e.g. cursor vs monitor text) even when colors match!
 */
class AppearanceMatcher {
    companion object {
        private const val H_BINS = 12
        private const val SV_BINS = 4
        private const val CELL_DIM = H_BINS + SV_BINS
        private const val SPATIAL_DIM = 4 * CELL_DIM
        private const val STRUCT_GRID = 8
        private const val STRUCT_DIM = STRUCT_GRID * STRUCT_GRID
        private const val MAX_GALLERY = 8
    }

    private data class Feat(val spatial: FloatArray, val global: FloatArray, val structPatch: FloatArray)

    private val gallery = ArrayList<Feat>(MAX_GALLERY)
    private var nextReplaceSlot = 1
    private var smallTarget = false

    fun reset() {
        synchronized(gallery) {
            gallery.clear()
            nextReplaceSlot = 1
            smallTarget = false
        }
    }

    fun init(rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int, box: RectF) {
        val feat = extract(rgba, imgW, imgH, rowStride, pixelStride, box)
        synchronized(gallery) {
            gallery.clear()
            nextReplaceSlot = 1
            smallTarget = min(box.width(), box.height()) < 64f
            if (feat != null) gallery.add(feat)
        }
    }

    fun addSample(rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int, box: RectF) {
        val feat = extract(rgba, imgW, imgH, rowStride, pixelStride, box) ?: return
        synchronized(gallery) {
            if (gallery.isEmpty()) return
            if (sim(gallery[0], feat) < 0.52f) return
            var maxExist = 0f
            for (ref in gallery) {
                val s = sim(ref, feat)
                if (s > maxExist) maxExist = s
            }
            if (maxExist > 0.94f) return

            if (gallery.size < MAX_GALLERY) {
                gallery.add(feat)
            } else {
                gallery[nextReplaceSlot] = feat
                nextReplaceSlot = 1 + (nextReplaceSlot % (MAX_GALLERY - 1))
            }
        }
    }

    fun match(rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int, box: RectF): Float {
        val feat = extract(rgba, imgW, imgH, rowStride, pixelStride, box) ?: return 0f
        synchronized(gallery) {
            if (gallery.isEmpty()) return 1f
            var best = 0f
            for (ref in gallery) {
                val s = sim(ref, feat)
                if (s > best) best = s
            }
            return best
        }
    }

    fun matchAnchorOnly(rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int, box: RectF): Float {
        val feat = extract(rgba, imgW, imgH, rowStride, pixelStride, box) ?: return 0f
        synchronized(gallery) {
            if (gallery.isEmpty()) return 1f
            return sim(gallery[0], feat)
        }
    }

    private fun sim(a: Feat, b: Feat): Float {
        val sSpatial = cosine(a.spatial, b.spatial)
        val sGlobal = cosine(a.global, b.global)
        val colorSim = sSpatial * 0.60f + sGlobal * 0.40f
        // ZNCC lies in [-1, 1]; clamp negative correlation to 0
        val zncc = cosine(a.structPatch, b.structPatch).coerceAtLeast(0f)
        return if (smallTarget) {
            // For tiny monochrome/high-contrast targets (e.g. cursor), structural shape matters most
            zncc * 0.62f + colorSim * 0.38f
        } else {
            colorSim * 0.60f + zncc * 0.40f
        }
    }

    private fun extract(
        rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int, box: RectF
    ): Feat? {
        val insetX = box.width() * 0.08f
        val insetY = box.height() * 0.08f
        val x0 = (box.left + insetX).toInt().coerceIn(0, imgW - 1)
        val x1 = (box.right - insetX).toInt().coerceIn(x0 + 1, imgW)
        val y0 = (box.top + insetY).toInt().coerceIn(0, imgH - 1)
        val y1 = (box.bottom - insetY).toInt().coerceIn(y0 + 1, imgH)
        val w = x1 - x0
        val h = y1 - y0
        if (w < 4 || h < 4) return null

        val spatial = FloatArray(SPATIAL_DIM)
        val global = FloatArray(CELL_DIM)
        val stepX = max(1, w / 16)
        val stepY = max(1, h / 16)
        val midX = x0 + w / 2
        val midY = y0 + h / 2

        var y = y0
        while (y < y1) {
            val rowOff = y * rowStride
            val cy = if (y < midY) 0 else 2
            var x = x0
            while (x < x1) {
                val p = rowOff + x * pixelStride
                val r = (rgba.get(p).toInt() and 0xFF) / 255f
                val g = (rgba.get(p + 1).toInt() and 0xFF) / 255f
                val b = (rgba.get(p + 2).toInt() and 0xFF) / 255f

                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val delta = maxC - minC
                val sat = if (maxC > 1e-4f) delta / maxC else 0f

                val bin = if (sat > 0.14f && maxC > 0.10f) {
                    var hue = when {
                        delta < 1e-5f -> 0f
                        maxC == r -> ((g - b) / delta) % 6f
                        maxC == g -> (b - r) / delta + 2f
                        else -> (r - g) / delta + 4f
                    }
                    if (hue < 0f) hue += 6f
                    (hue / 6f * H_BINS).toInt().coerceIn(0, H_BINS - 1)
                } else {
                    H_BINS + (maxC * SV_BINS).toInt().coerceIn(0, SV_BINS - 1)
                }

                val cellBase = (cy + if (x < midX) 0 else 1) * CELL_DIM
                spatial[cellBase + bin] += 1f
                global[bin] += 1f
                x += stepX
            }
            y += stepY
        }

        // 8x8 zero-mean luminance structural patch (captures exact edge/contrast pattern)
        val structPatch = FloatArray(STRUCT_DIM)
        var meanL = 0f
        for (gy in 0 until STRUCT_GRID) {
            val sy = (y0 + (gy + 0.5f) * h / STRUCT_GRID).toInt().coerceIn(y0, y1 - 1)
            val rowOff = sy * rowStride
            for (gx in 0 until STRUCT_GRID) {
                val sx = (x0 + (gx + 0.5f) * w / STRUCT_GRID).toInt().coerceIn(x0, x1 - 1)
                val p = rowOff + sx * pixelStride
                val luma = 0.299f * (rgba.get(p).toInt() and 0xFF) +
                    0.587f * (rgba.get(p + 1).toInt() and 0xFF) +
                    0.114f * (rgba.get(p + 2).toInt() and 0xFF)
                structPatch[gy * STRUCT_GRID + gx] = luma
                meanL += luma
            }
        }
        meanL /= STRUCT_DIM
        for (i in structPatch.indices) structPatch[i] -= meanL

        if (!l2Normalize(spatial) || !l2Normalize(global)) return null
        // If flat uniform patch (zero variance), keep zeros so ZNCC=0 (rejects blank background!)
        l2Normalize(structPatch)
        return Feat(spatial, global, structPatch)
    }

    private fun l2Normalize(v: FloatArray): Boolean {
        var sumSq = 0f
        for (x in v) sumSq += x * x
        if (sumSq < 1e-6f) return false
        val inv = 1f / sqrt(sumSq)
        for (i in v.indices) v[i] *= inv
        return true
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot.coerceIn(-1f, 1f)
    }
}
