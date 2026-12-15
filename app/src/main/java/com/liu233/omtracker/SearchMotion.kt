package com.liu233.omtracker

/** Upstream crop prediction, in capture pixels. Independent of motor gain and speed presets. */
internal class SearchMotion {
    var velocity = 0f
        private set
    private var previous = Float.NaN
    private var lastNs = 0L
    private var lastObservedVelocity = 0f

    fun reset() {
        velocity = 0f
        lastObservedVelocity = 0f
        previous = Float.NaN
        lastNs = 0L
    }

    fun observe(position: Float, timeNs: Long) {
        val elapsed = timeNs - lastNs
        if (previous.isFinite() && elapsed in 1L..200_000_000L) {
            val dt = (elapsed * 1e-9f).coerceAtLeast(.010f)
            velocity = .65f * velocity + .35f * (position - previous) / dt
        } else velocity = 0f
        lastObservedVelocity = velocity
        previous = position
        lastNs = timeNs
    }

    fun miss() {
        velocity *= .8f
    }

    // Look farther ahead for the original texture during a brief occlusion.
    // Only the correlation search moves. This prediction is never a detection.
    fun searchOffset(timeNs: Long): Float {
        val elapsed = timeNs - lastNs
        if (elapsed !in 1L..200_000_000L) return 0f
        return (lastObservedVelocity * (elapsed * 1e-9f) * .75f).coerceIn(-96f, 96f)
    }

    fun predict(timeNs: Long, imuShift: Float): Float {
        val dt = if (previous.isFinite()) ((timeNs - lastNs) * 1e-9f).coerceIn(.01f, .06f) else 0f
        return (.45f * velocity * dt + .55f * imuShift).coerceIn(-48f, 48f)
    }
}
