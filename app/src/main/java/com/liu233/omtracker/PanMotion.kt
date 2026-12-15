package com.liu233.omtracker

import kotlin.math.abs
import kotlin.math.exp

/** Angles in degrees. Sparse BLE fixes anchor the readout, never the visual predictor. */
internal class PanMotion {
    private var heading = Float.NaN
    private var elevation = 0f
    private var lastFrameNs = 0L
    private var lastFixNs = 0L
    private var correction = 0f
    var yaw = Float.NaN
        private set
    var deltaYaw = 0f
        private set
    var deltaPitch = 0f
        private set
    var estimated = false
        private set

    fun reset() {
        lastFixNs = 0L
        lastFrameNs = 0L
        correction = 0f
        heading = Float.NaN
        yaw = Float.NaN
        estimated = false
        deltaYaw = 0f
        deltaPitch = 0f
    }

    fun frame(nowNs: Long, cameraYaw: Float, cameraPitch: Float, fixYaw: Float, fixNs: Long) {
        val elapsed = nowNs - lastFrameNs
        val dt = (elapsed * 1e-9f).coerceIn(.008f, .12f)
        val dy = wrap(cameraYaw - heading)
        val dp = cameraPitch - elevation
        val valid = cameraYaw.isFinite() && cameraPitch.isFinite()
        estimated = valid && elapsed in 1L..120_000_000L &&
            abs(dy) <= 180f * dt && abs(dp) <= 180f * dt
        deltaYaw = if (estimated) dy else 0f
        deltaPitch = if (estimated) dp else 0f
        heading = if (valid) cameraYaw else Float.NaN
        elevation = cameraPitch
        lastFrameNs = nowNs

        if (!yaw.isFinite()) yaw = fixYaw
        yaw += deltaYaw
        if (fixNs != lastFixNs) {
            lastFixNs = fixNs
            correction = wrap(fixYaw - yaw)
        }
        // A delayed fix should not undo the subsequent motion. Apply only the
        // residual measured on arrival, with a bounded rate for the HUD.
        val adjust = if (valid) (correction * (1f - exp(-dt / .3f))).coerceIn(-4f * dt, 4f * dt)
            else correction
        correction -= adjust
        yaw += adjust
    }

    private fun wrap(angle: Float): Float {
        val a = angle % 360f
        return when {
            a > 180f -> a - 360f
            a < -180f -> a + 360f
            else -> a
        }
    }
}
