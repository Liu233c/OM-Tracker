package com.liu233.omtracker

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Tighten a loose small selection only around a distinct, centered foreground.
 * Disconnected text in the margin should not become part of the model template. */
internal object SelectionDetail {
    const val SIDE = 32
    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

    fun find(gray: IntArray): Bounds? = foreground(gray)?.takeIf {
        (it.right-it.left) * (it.bottom-it.top) < SIDE * SIDE * .72f
    }

    fun foreground(gray: IntArray): Bounds? {
        val n = SIDE
        val size = n * n
        require(gray.size == size)
        val sorted = gray.sortedArray()
        // A valid component may occupy only 36 out of 1024 samples. Estimate
        // the contrast inside that support, even for a loosely drawn box.
        val dark = sorted[size / 32]
        val bright = sorted[size - 1 - size / 32]
        if (bright - dark < 90) return null
        val threshold = (dark + bright) / 2
        val light = sorted[size / 2] < threshold
        // A thin stroke of the text underneath a cursor can connect it to
        // an entire word at the midtone cutoff. Prefer the compact brighter
        // (or darker) component if it stands out from the surrounding ink.
        val ink = if (light) sorted[size * 9 / 10] else sorted[size / 10]
        val peak = if (light) bright else dark
        if (abs(peak - ink) >= 24 && abs(ink - threshold) >= 12 && (ink > threshold) == light &&
            gray.indices.count { (it % n !in 8..23 || it / n !in 8..23) &&
                (gray[it] > threshold) == light } >= size / 12) {
            val cutoff = (peak + ink) / 2
            val core = component(gray, cutoff, light)
            if (core != null && (core.right-core.left)*(core.bottom-core.top) < size * .5f) return core
        }
        return component(gray, threshold, light)
    }

    private fun component(gray: IntArray, threshold: Int, light: Boolean): Bounds? {
        val n = SIDE
        val size = n * n
        val seen = BooleanArray(size)
        val queue = IntArray(size)
        var best: Bounds? = null
        for (seed in 0 until size) {
            if (seen[seed] || (gray[seed] > threshold) != light) continue
            var l = n
            var r = 0
            var t = n
            var b = 0
            var start = 0
            var end = 1
            var center = 0
            queue[0] = seed
            seen[seed] = true
            while (start < end) {
                val i = queue[start++]
                val x = i % n
                val y = i / n
                if (x in 12..19 && y in 12..19) center++
                l = min(l, x)
                r = max(r, x + 1)
                t = min(t, y)
                b = max(b, y + 1)
                for (yy in max(0, y-1)..min(n-1, y+1)) for (xx in max(0, x-1)..min(n-1, x+1)) {
                    val p = yy * n + xx
                    if (!seen[p] && (gray[p] > threshold) == light) {
                        seen[p] = true
                        queue[end++] = p
                    }
                }
            }
            if (center < 12 || end < 36 || r-l < 6 || b-t < 6 ||
                l == 0 || t == 0 || r == n || b == n ||
                abs(l+r-n) > 8 || abs(t+b-n) > 8) continue
            if (best != null) return null
            val margin = max(2, max(r-l, b-t) / 6)
            best = Bounds(max(0, l-margin), max(0, t-margin), min(n, r+margin), min(n, b+margin))
        }
        return best
    }
}
