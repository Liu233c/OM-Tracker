package com.liu233.omtracker

import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

/** Replay slow, small movements with separate motor and preview delays.
 * The camera model approximates the monitor measurements. It is not a hardware trace.
 */
class StabilizedPanTest {
    private data class Result(val mean: Float, val peak: Float, val tail: Float, val changes: Float, val start: Float)

    private fun replay(hz: Int, video: Boolean, ramp: Boolean, lag: Float, sign: Float): Result {
        val response = TrackingResponse()
        val guard = VotStartGuard()
        val pacer = VotPacer()
        val dt = 1f / hz
        val delay = FloatArray((hz * .085f + .5f).toInt())
        var camera = 0f
        var preview = 0f
        var firstStage = 0f
        var rate = 0f
        var previous = .5f
        var velocity = 0f
        var mean = 0f
        var peak = 0f
        var tail = 0f
        var changes = 0f
        var start = 99f
        var previousTurn = 0f
        val duration = if (ramp) 10f else 8f
        for (i in 0..(hz * (duration + 5)).toInt()) {
            val t = i * dt
            val ns = i * 1_000_000_000L / hz
            val slot = i % delay.size
            val cmd = delay[slot]
            val drive = (cmd - cmd.coerceIn(-.0115f, .0115f)) * 5f
            rate += (drive - rate) * dt / (.045f + dt)
            camera += rate * dt
            firstStage += (camera - firstStage) * dt / (.10f + dt)
            preview += (firstStage - preview) * dt / (lag + dt)
            val u = ((t - 1f) / (duration / 2f)).coerceIn(0f, 2f)
            val subject = sign * if (!ramp) .0165f * sin(u * 2f * Math.PI.toFloat()) else .018f * when {
                u < .25f -> u * 4f
                u < .5f -> 1f
                u < 1f -> 1f - (u - .5f) * 4f
                u < 1.25f -> -1f
                u < 1.5f -> -1f + (u - 1.25f) * 4f
                else -> 0f
            }
            val error = subject - preview
            val x = .5f + error + sign * ((i * 5 % 13) - 6) * .00021f
            velocity += ((x - previous) / dt - velocity) * .52f
            previous = x
            response.update(x, velocity, ns, 12_000_000L, .93f, i + 1, 2, 2, pan = true,
                center = true, yawRate = rate * 70f, stabilizedVideo = video)
            if (pacer.due(ns, true)) guard.update(ns, x, .5f, .93f, 1, response.command, .5f)
            delay[slot] = guard.x - .5f
            if (abs(rate) > .005f) start = minOf(start, t - 1f)
            if (t in 1f..duration + 1f) {
                mean += abs(error) * dt / duration
                peak = maxOf(peak, abs(error))
                changes += abs(rate - previousTurn)
            }
            if (t > duration + 3) tail = maxOf(tail, abs(error))
            previousTurn = rate
        }
        return Result(mean, peak, tail, changes, start)
    }

    @Test fun smallerFramingErrorAndEarlierMotionAcrossPreviewRates() {
        for (hz in listOf(22, 30, 60)) for (ramp in listOf(false, true))
        for (lag in listOf(.22f, .40f)) for (direction in listOf(-1f, 1f)) {
            val reference = replay(hz, false, ramp, lag, direction)
            val assisted = replay(hz, true, ramp, lag, direction)
            val result = "hz=$hz ramp=$ramp lag=$lag sign=$direction $assisted reference=$reference"
            assertTrue(result, assisted.start in 0f..reference.start)
            assertTrue(result, assisted.mean < reference.mean && assisted.peak < reference.peak)
            assertTrue(result, assisted.tail < .008f)
            // Total variation of angular velocity over two periods, in frame widths/s.
            assertTrue(result, assisted.changes < if (ramp) .36f else .72f)
        }
    }

    @Test fun gyroAloneCannotMoveTheTargetOrDriveThroughCenter() {
        for (sign in listOf(-1f, 1f)) {
            val response = TrackingResponse()
            fun frame(i: Int, offset: Float, velocity: Float, rate: Float) {
                response.update(.5f + sign * offset, velocity * sign, i * 33_333_333L, 12_000_000L,
                    .93f, i + 1, 2, 2, pan = true, center = true, yawRate = rate * sign, stabilizedVideo = true)
            }
            repeat(60) {
                frame(it, if (it % 2 == 0) .004f else -.004f, 0f, 8f)
                assertEquals(.5f, response.command, 0f)
            }
            for (i in 60..85) frame(i, .018f, .02f, 0f)
            assertTrue((response.command - .5f) * sign > 0f)
            for (i in 86..100) {
                frame(i, 0f, -.02f, 6f)
                assertEquals(.5f, response.command, 0f)
            }
        }
    }

    @Test fun videoCorrectionNeedsLiveGyroAndFastPan() {
        fun commands(video: Boolean, rate: Float, pan: Boolean, speed: Int): FloatArray {
            val response = TrackingResponse()
            return FloatArray(90) { i ->
                val angle = i * .07f
                response.update(.5f + .019f * sin(angle), .04f * kotlin.math.cos(angle),
                    i * 33_333_333L, 12_000_000L, .93f, i + 1, 2, speed,
                    pan = pan, center = true, yawRate = rate, stabilizedVideo = video)
                response.command
            }
        }
        for (rate in listOf(Float.NaN, 2f)) for (pan in listOf(false, true)) for (speed in 1..2) {
            if (rate.isFinite() && pan && speed == 2) continue
            assertArrayEquals(commands(false, rate, pan, speed), commands(true, rate, pan, speed), 0f)
        }
    }
}
