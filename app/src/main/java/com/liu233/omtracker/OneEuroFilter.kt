package com.liu233.omtracker

import kotlin.math.PI
import kotlin.math.abs

class OneEuroFilter(
    private val minCutoff: Float,
    private val beta: Float,
    private val dCutoff: Float
) {
    private var initialized = false
    private var xPrev = 0f
    private var dxPrev = 0f
    private var tPrevNs = 0L

    fun reset() {
        initialized = false
    }

    fun filter(x: Float, tNs: Long): Float {
        if (!initialized) {
            initialized = true
            xPrev = x
            dxPrev = 0f
            tPrevNs = tNs
            return x
        }
        var dt = (tNs - tPrevNs) * 1e-9f
        if (dt <= 1e-4f || dt > 1.0f) dt = 1f / 30f
        tPrevNs = tNs

        val dx = (x - xPrev) / dt
        val aD = alpha(dCutoff, dt)
        val dxHat = aD * dx + (1f - aD) * dxPrev
        dxPrev = dxHat

        val cutoff = minCutoff + beta * abs(dxHat)
        val a = alpha(cutoff, dt)
        val xHat = a * x + (1f - a) * xPrev
        xPrev = xHat
        return xHat
    }

    private fun alpha(cutoff: Float, dt: Float): Float {
        val tau = (1.0 / (2.0 * PI * cutoff)).toFloat()
        return 1.0f / (1.0f + tau / dt)
    }
}
