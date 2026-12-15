package com.liu233.omtracker

import java.nio.ByteBuffer

/** Reads fixed lens stops in Xiaomi's portrait 20:9 camera layout (both 5-stop and 4-stop bars). */
internal class CameraZoom {
    companion object {
        const val W = 240
        const val H = 36
        private val lenses5 = floatArrayOf(.6f, 1f, 2f, 3.2f, 5f)
        private val centers5 = intArrayOf(22, 70, 118, 166, 214)
        private val lenses4 = floatArrayOf(.6f, 1f, 2f, 3.2f)
        private val centers4 = intArrayOf(47, 96, 144, 193)

        private fun isAccentHighlight(r: Int, g: Int, b: Int): Boolean {
            val isRed = r >= 145 && r > 2 * g && r > 2 * b
            val isGreen = g >= 135 && g - r >= 24 && g - b >= 32
            val isYellow = r >= 185 && g >= 160 && b < 95 && r - b >= 90
            return isRed || isGreen || isYellow
        }

        private fun matchStops(rgba: ByteBuffer, lenses: FloatArray, centers: IntArray, minLabels: Int): Float? {
            var selected = -1
            var labels = 0
            for (i in lenses.indices) {
                var accent = 0
                var white = 0
                var dark = 0
                val cx = centers[i]
                for (y in 2..33) for (x in cx - 16..cx + 16) {
                    val p = (y * W + x) * 4
                    val r = rgba.get(p).toInt() and 255
                    val g = rgba.get(p + 1).toInt() and 255
                    val b = rgba.get(p + 2).toInt() and 255
                    if (isAccentHighlight(r, g, b)) accent++
                    if (minOf(r, g, b) > 178 && maxOf(r, g, b) - minOf(r, g, b) < 42) white++
                    if (maxOf(r, g, b) < 152) dark++
                }
                if (accent in 10..210 && white < 12 && dark >= 520) {
                    if (selected >= 0) return null
                    selected = i
                } else if (white in 6..175 && accent < 10) labels++
            }
            return if (selected >= 0 && labels >= minLabels) lenses[selected] else null
        }

        // Source strip x=.25.. .75, y=.696.. .730. Glyphs can be upright or sideways.
        // Supports both 5-stop (0.6/1/2/3.2/5) and 4-stop (0.6/1/2/3.2) bars with red/green/yellow highlight.
        fun read(rgba: ByteBuffer): Float? {
            if (rgba.limit() < W * H * 4) return null
            return matchStops(rgba, lenses5, centers5, minLabels = 3)
                ?: matchStops(rgba, lenses4, centers4, minLabels = 2)
        }

        // The device interprets offset beyond its center dead zone as angular speed.
        // Reduce that speed on BOTH axes, after startup limiting and slew limiting.
        fun command(position: Float, zoom: Float): Float {
            if (!position.isFinite()) return .5f
            if (zoom <= 1f || !zoom.isFinite()) return position
            val delta = position - .5f
            val center = delta.coerceIn(-.0115f, .0115f)
            // Small corrections can already span the remaining error during the
            // stabilized preview's delay. Leave extra braking margin near center.
            val trim = ((.065f - kotlin.math.abs(delta)) / .035f).coerceIn(0f, 1f)
            return .5f + center + (delta - center) * (1f - .34f * trim) / zoom
        }
    }

    var detected = 1f
        private set
    private var previous: Float? = null

    // A hidden row (recording, camera asleep, gesture in progress) is not evidence of 1×.
    // Apply the safer gain immediately, require confirmation before increasing speed.
    fun observe(value: Float?) {
        if (value != null && (value >= detected || value == previous)) detected = value
        previous = value
    }
}
