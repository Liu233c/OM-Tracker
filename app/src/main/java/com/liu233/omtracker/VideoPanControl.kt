package com.liu233.omtracker

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min

/** Phone gyro and image velocity are expressed in viewfinder widths per second.
 * Signs in the prediction are relative to the current side of the target.
 * A feed-forward correction can only augment an existing visual command. */
internal class VideoPanControl {
    private var rate = 0f
    private var previewRate = 0f
    private var motionTime = 0f
    private var following = false
    private var driftRate = 0f
    private var visible = 0f
    private var subjectRate = 0f

    fun reset() {
        rate = 0f
        previewRate = 0f
        motionTime = 0f
        following = false
        driftRate = 0f
        visible = 0f
        subjectRate = 0f
    }

    // Observe every frame, including ones held inside the center dead zone.
    fun observe(
        dt: Float, elapsed: Long, yawRate: Float, zoom: Float, error: Float,
        imageVelocity: Float, consistent: Boolean
    ) {
        // Let the brake decay on a missing gyro sample. Drop the extra speed immediately.
        val measured = if (yawRate.isFinite()) (yawRate / 70f).coerceIn(-1.5f, 1.5f) else 0f
        rate += (measured - rate) * (1f - exp(-dt / .27f))
        following = yawRate.isFinite() && elapsed in 1L..120_000_000L
        if (!following) {
            previewRate = 0f
            motionTime = 0f
            return
        }
        // The 5× preview followed measured yaw more slowly than the 2× preview.
        // A nearly stationary box can still belong to a steadily moving subject.
        val tau = if (zoom >= 4f) .52f else .32f
        previewRate += (rate - previewRate) * (1f - exp(-dt / tau))
        val side = if (error > 0f) 1f else -1f
        driftRate = imageVelocity * side
        visible = (previewRate * side).coerceAtLeast(0f)
        subjectRate = driftRate + visible * .85f
        val cruising = driftRate >= -.02f && (motionTime > .12f || visible > .04f && abs(error) > .025f)
        motionTime = when {
            !consistent || abs(error) < .0035f -> 0f
            subjectRate > .006f && (driftRate > .007f || cruising) -> min(.85f, motionTime + dt)
            subjectRate < .004f -> (motionTime - 4f * dt).coerceAtLeast(0f)
            else -> (motionTime - dt * .05f).coerceAtLeast(0f)
        }
    }

    fun command(
        request: Float, rawError: Float, approachingSpeed: Float, dt: Float,
        inferenceNs: Long, score: Float, zoom: Float, livePan: Boolean
    ): Float {
        val side = if (rawError > 0f) 1f else -1f
        var demand = request
        val closing = (rate * side).coerceAtLeast(0f)
        val delay = .355f + (inferenceNs * 1e-9f).coerceIn(0f, .08f)
        // Both estimates can describe the same motion. Use the larger one once.
        val travel = maxOf(closing * delay, .25f * approachingSpeed)
        val strength = ((maxOf(abs(rawError), travel) - .020f) / .012f).coerceIn(0f, 1f)
        val remaining = (abs(rawError) - travel).coerceAtLeast(0f)
        val threshold = .011f * (remaining / .005f).coerceAtMost(1f)
        val limit = min(.10f, (if (livePan) .83f else .34f) * remaining + threshold)
        demand += (demand.coerceIn(-limit, limit) - demand) * strength
        if (!following || demand * side <= 0f) return demand

        // Fast preview frames may react to a large departure. Smaller errors or
        // slower frames need sustained motion before adding speed.
        if (score > .55f && motionTime > .03f) {
            val confidence = ((score - .55f) / .18f).coerceIn(0f, 1f)
            val sustained = ((motionTime - .60f) / .18f).coerceIn(0f, 1f)
            val distance = ((abs(rawError) - .018f) / .014f).coerceIn(0f, 1f)
            val tele = ((zoom - 1f) / .8f).coerceIn(0f, 1f)
            val cadence = ((.060f - dt) / .026f).coerceIn(0f, 1f)
            val moving = ((motionTime - .03f) / .09f).coerceIn(0f, 1f)
            val assist = maxOf(tele * cadence * moving * distance, sustained * maxOf(tele, distance))
            // Subtract only rotation that the camera has not yet displayed.
            val forecast = abs(rawError) + .55f * driftRate - delay * (closing - .8f * visible)
            val follow = (.95f * forecast + .25f * subjectRate).coerceIn(0f, .0885f + tele * .035f)
            val target = follow + min(.0115f, follow * 2f)
            val proximity = (remaining / maxOf(.010f, abs(rawError) * (.65f - sustained * tele * .4f))).coerceIn(0f, 1f)
            val increasing = (target - abs(demand)).coerceAtLeast(0f)
            val extra = min(increasing, .035f + .035f * sustained)
            demand += side * extra * assist * confidence * proximity
        }
        // Release the extra drive early on a turn, while the image is catching up.
        if (zoom > 1f && approachingSpeed > .04f) {
            val turning = ((.08f - subjectRate) / .06f).coerceIn(0f, 1f)
            val horizon = .47f + .25f * ((zoom - 2f) / 3f).coerceIn(0f, 1f)
            val stop = ((horizon * approachingSpeed - abs(rawError)) / .025f).coerceIn(0f, 1f)
            demand *= 1f - turning * stop
        }
        return demand
    }
}
