package com.liu233.omtracker

import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test

/** Constant-speed traverse, two reversals and a stop. Only the camera and motor
 * are simulated. Use actual frame pacing, gyro compensation and startup checks. */
class ContinuousPanTest {
    @Test fun feedForwardRequiresFreshConsistentMotionAndExistingDrive() {
        for (side in listOf(-1f, 1f)) {
            val video = VideoPanControl()
            fun step(gyro: Float = 0f, gap: Long = 33_333_333L, consistent: Boolean = true) {
                video.observe(.033f, gap, gyro, 5f, side * .06f, side * .085f, consistent)
            }
            fun output(request: Float = .05f, score: Float = .9f, live: Boolean = true) =
                side * video.command(side * request, side * .06f, 0f, .033f, 12_000_000L, score, 5f, live)
            repeat(30) { step() }
            assertTrue(output() > .07f)
            assertEquals(0f, output(0f), 0f)
            assertEquals(.05f, output(score = .50f), 1e-6f)
            step(Float.NaN)
            assertTrue(output(live = false) <= .05f)
            repeat(30) { step() }
            step(gap = 160_000_000L)
            assertEquals(.05f, output(), 1e-6f)
            repeat(30) { step() }
            step(consistent = false)
            assertEquals(.05f, output(), 1e-6f)
            video.reset()
            assertEquals(.05f, output(), 1e-6f)
        }
    }

    @Test fun traverseWithDelayedVideoAtTwoAndFiveTimesZoom() {
        traverse(period = 4, speed = .076f)
    }

    @Test fun halfWidthReversalsAtTwoAndFiveTimesZoom() {
        traverse(period = 5, speed = .096f)
    }

    // The monitor target starts in the center, turns at each end, then stops
    // in the center. A full end-to-end traverse takes one period.
    private fun traverse(period: Int, speed: Float) {
        val duration = 2f * period
        val turn = 1.5f * period
        val cruiseStart = turn - .55f * period
        for (zoom in listOf(2f, 5f)) for (hz in listOf(30, 60)) for (lag in listOf(.32f, .58f))
        for (gain in listOf(3.6f, 5.5f)) for (sign in listOf(-1f, 1f)) {
            val response = TrackingResponse()
            val guard = VotStartGuard()
            val pacer = VotPacer()
            val commands = FloatArray((hz * .092f).roundToInt())
            val images = FloatArray((hz * .12f).roundToInt())
            val dt = 1f / hz
            var rate = 0f
            var camera = 0f
            var preview = 0f
            var velocity = 0f
            var previous = .5f
            var mean = 0f
            var cruise = 0f
            var peak = 0f
            var tail = 0f
            for (i in 0 until (2 * period + 5) * hz) {
                val t = i * dt - 1f
                val ns = i * 1_000_000_000L / hz
                val cmd = commands[i % commands.size]
                val drive = gain * (cmd - cmd.coerceIn(-.0115f, .0115f))
                rate += (drive - rate) * dt / (.045f + dt)
                camera += rate * dt * zoom * if (lag > .5f) .82f else 1f
                preview += (images[i % images.size] - preview) * dt / (lag + dt)
                images[i % images.size] = camera
                val subject = sign * speed * when {
                    t <= 0f -> 0f
                    t < period * .5f -> -t
                    t < turn -> t - period
                    t < duration -> duration - t
                    else -> 0f
                }
                val error = subject - preview
                val x = .5f + error + sign * ((i * 5 % 11) - 5) * .00026f
                velocity += ((x - previous) / dt - velocity) * .52f
                previous = x
                response.update(x, velocity, ns, 12_000_000L, .89f, i + 1, 2, 2,
                    pan = true, center = true, yawRate = rate * 70f * zoom, stabilizedVideo = true, zoom = zoom)
                if (pacer.due(ns, true)) guard.update(ns, x, .5f, .89f, 1, response.command, .5f)
                commands[i % commands.size] = CameraZoom.command(guard.x, zoom) - .5f
                if (t >= 0 && t < duration) {
                    mean += abs(error) * dt / duration
                    peak = maxOf(peak, abs(error))
                }
                if (t >= cruiseStart && t < turn) cruise += abs(error) * dt / (turn - cruiseStart)
                if (t >= duration + 2f) tail = maxOf(tail, abs(error))
            }
            val info = "zoom=$zoom fps=$hz lag=$lag gain=$gain side=$sign mean=$mean cruise=$cruise peak=$peak tail=$tail"
            // Keep the same allowed lag (distance / target speed) for both runs.
            val scale = speed / .076f
            assertTrue(info, mean < .052f * scale && cruise < .052f * scale)
            assertTrue(info, peak < .09f * scale)
            // Bound residual error after stopping, even on the faster half-width run.
            assertTrue(info, tail < minOf(.02f, .017f * scale))
        }
    }
}
