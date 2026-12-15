package com.liu233.omtracker

import kotlin.math.abs

/** Match signed contrast across a small foreground's own boundary. Unlike a
 * rectangular template, changing pixels beyond its outline carry no weight. */
internal class OutlineSearch {
    companion object {
        const val SIDE = 32
        const val SIZE = SIDE * 5
        const val CENTER = (SIZE - SIDE) / 2
    }
    private val inner = IntArray(192)
    private val outer = IntArray(192)
    private val direction = IntArray(192)
    private val scores = FloatArray((CENTER + 1) * (CENTER + 1))
    private var count = 0
    private var polarity = 1
    private var contrast = 0
    val ready get() = count > 0

    fun clear() { count = 0 }

    fun select(gray: IntArray) {
        clear()
        if (SelectionDetail.foreground(gray) == null) return
        val sorted = gray.sortedArray()
        val dark = sorted[SIDE]
        val bright = sorted[sorted.lastIndex - SIDE]
        contrast = bright - dark
        val mid = (bright + dark) / 2
        polarity = if (sorted[sorted.size / 2] < mid) 1 else -1
        fun inside(i: Int) = (gray[i] - mid) * polarity > contrast / 5
        val steps = intArrayOf(-1, 1, -SIDE, SIDE)
        for (y in 2 until SIDE-2) for (x in 2 until SIDE-2) {
            val p = y * SIDE + x
            if (!inside(p)) continue
            for (d in steps) {
                if (!inside(p-d) || (gray[p+d]-mid) * polarity > 0) continue
                val delta = if (abs(d) == 1) d else d / SIDE * SIZE
                val idx = y * SIZE + x
                inner[count] = idx - delta
                outer[count] = idx + delta
                direction[count] = delta
                if (++count == inner.size) { clear(); return }
            }
        }
        if (count < 20) clear()
    }

    private fun score(gray: IntArray, start: Int): Float {
        var sum = 0
        for (i in 0 until count) {
            val p = start + outer[i]
            val d = direction[i]
            val outside = if (polarity > 0) minOf(gray[p], gray[p+d]) else maxOf(gray[p], gray[p+d])
            val diff = (gray[start + inner[i]] - outside) * polarity
            sum += diff.coerceIn(0, contrast)
        }
        return sum.toFloat() / (count * contrast)
    }

    fun locate(gray: IntArray): Int {
        if (!ready) return -1
        var best = 0f
        var at = 0
        var i = 0
        for (y in 0..2*CENTER step 2) for (x in 0..2*CENTER step 2) {
            val pos = y*SIZE+x
            val s = score(gray, pos)
            scores[i++] = s
            if (s > best) { best = s; at = pos }
        }
        if (best < .36f) return -1
        val bx = at % SIZE
        val by = at / SIZE
        for (y in maxOf(0, by-1)..minOf(2*CENTER, by+1))
            for (x in maxOf(0, bx-1)..minOf(2*CENTER, bx+1)) {
                val pos = y*SIZE+x
                val s = score(gray, pos)
                if (s > best) { best = s; at = pos }
            }
        var second = 0f
        var other = 0
        i = 0
        for (y in 0..2*CENTER step 2) for (x in 0..2*CENTER step 2) {
            if (scores[i] > second && (abs(x-at%SIZE) >= SIDE/2 || abs(y-at/SIZE) >= SIDE/2)) {
                second = scores[i]
                other = y * SIZE + x
            }
            i++
        }
        // A duplicate can sit between coarse samples even if the winner doesn't.
        if (second >= .30f) {
            val x2 = other % SIZE
            val y2 = other / SIZE
            for (y in maxOf(0, y2-1)..minOf(2*CENTER, y2+1))
                for (x in maxOf(0, x2-1)..minOf(2*CENTER, x2+1))
                    second = maxOf(second, score(gray, y * SIZE + x))
        }
        if (best < .50f || best-second < .12f) return -1
        return at
    }
}
