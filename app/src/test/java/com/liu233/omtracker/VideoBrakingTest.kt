package com.liu233.omtracker

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

/** Large movements with delayed video feedback. Values are fractions of the viewfinder.
 * The camera is simulated. Control, pacing and startup protection are the production code.
 */
class VideoBrakingTest {
    private data class Stats(val peak: Float, val tail: Float, val first: Float, val rate: Float, val mean: Float)

    private fun stop(hz: Int, lag: Float, gain: Float, travel: Float, drop: Int, zoom: Float = 1f): Stats {
        val response = TrackingResponse()
        val guard = VotStartGuard()
        val pacer = VotPacer()
        val dt = 1f / hz
        val inference = if (hz <= 18) .06f else .012f
        val commands = FloatArray(((.08f + inference) * hz + .5f).toInt())
        val images = FloatArray((.10f * hz + .5f).toInt())
        var rate = 0f
        var camera = 0f
        var preview = 0f
        var previous = .5f
        var velocity = 0f
        var peak = 0f
        var tail = 0f
        var first = 9f
        var topRate = 0f
        var mean = 0f
        val side = if (travel > 0) 1f else -1f
        for (i in 0..hz * 6) {
            val ns = i * 1_000_000_000L / hz
            val slot = i % commands.size
            val turn = commands[slot]
            val drive = gain * (turn - turn.coerceIn(-.0115f, .0115f))
            rate += (drive - rate) * dt / (.045f + dt)
            camera += rate * dt * zoom
            val index = i % images.size
            preview += (images[index] - preview) * dt / (lag + dt)
            images[index] = camera
            // After a settled lock, the subject moves for half a second, then stops.
            val time = i * dt - 1.5f
            val error = travel * (1f + 2f * time).coerceIn(0f, 1f) - preview
            val x = .5f + error + side * ((i * 5 % 11) - 5) * .00035f
            velocity += ((x - previous) / dt - velocity) * .52f
            previous = x
            val gyro = if (drop != 0 && i % drop == 0) Float.NaN else rate * 70f
            response.update(x, velocity, ns, (inference * 1e9f).toLong(), .92f, i + 1,
                2, 2, pan = true, center = true, yawRate = gyro * zoom, stabilizedVideo = true, zoom = zoom)
            if (pacer.due(ns, true)) guard.update(ns, x, .5f, .92f, 1, response.command, .5f)
            commands[slot] = CameraZoom.command(guard.x, zoom) - .5f
            topRate = maxOf(topRate, abs(rate) * 70f)
            if (time >= 0) {
                peak = maxOf(peak, -error * side)
                if (abs(error) < .015f) first = minOf(first, time)
                if (time > 2f) tail = maxOf(tail, abs(error))
                if (time <= 2f) mean += abs(error) * dt / 2
            }
        }
        return Stats(peak, tail, first, topRate, mean)
    }

    @Test fun telephotoPreviewDoesNotAmplifyOvershoot() {
        for (zoom in listOf(2f, 3.2f, 5f, 10f)) for (drop in listOf(0, 9, 1))
        for (hz in listOf(16, 30, 60)) for (gain in listOf(3.6f, 5.5f))
        for (travel in listOf(-.15f, -.023f, .023f, .15f)) {
            val s = stop(hz, .32f, gain, travel, drop, zoom)
            val info = "zoom=$zoom drop=$drop hz=$hz gain=$gain offset=$travel $s"
            assertTrue(info, s.peak < .008f + abs(travel) * .15f)
            assertTrue(info, s.tail < .020f)
            assertTrue(info, s.rate * zoom < 36f)
        }
    }

    @Test fun stopsAfterRapidPanWithoutRepeatedCrossings() {
        // Include occasional dropped samples and devices without gyro data.
        for (drop in listOf(0, 9, 1)) for (hz in listOf(16, 30, 60))
        for (lag in listOf(.12f, .32f)) for (gain in listOf(3.6f, 5.5f))
        for (travel in listOf(.063f, .15f, .23f)) for (sign in listOf(-1f, 1f)) {
            val s = stop(hz, lag, gain, travel * sign, drop)
            val info = "drop=$drop hz=$hz lag=$lag gain=$gain offset=${travel * sign} $s"
            assertTrue(info, s.peak < .005f + travel * (if (drop == 0) .11f else .15f))
            assertTrue(info, s.tail < .020f)
            assertTrue(info, s.rate < 36f)
            // Holding the motor still must not count as good braking.
            assertTrue(info, s.first < 2.2f && s.mean < travel * .46f)
        }
    }

    @Test fun replayFastApproachAtLowFrameRate() {
        // Rounded Y+F samples from a Mobile 7 video preview. Logs capture roughly
        // every other frame. Interpolate once to approximate the 60 ms cadence.
        val offset = floatArrayOf(.006f, .001f, -.002f, -.019f, -.039f, -.073f, -.102f, -.119f, -.104f, -.010f)
        val gyro = floatArrayOf(.6f, .1f, 2.9f, -.3f, 0f, -3.3f, -16.8f, -22.8f, -47.1f, -50.8f)
        val score = floatArrayOf(1f, 1f, 1f, 1f, .99f, .93f, .98f, .99f, .86f, .87f)
        for (sign in listOf(-1f, 1f)) {
            val axis = TrackingResponse()
            val guard = VotStartGuard()
            var velocity = 0f
            var previous = .5f + offset.first() * sign
            val commands = FloatArray(offset.size)
            for (i in 0..offset.lastIndex * 2) {
                fun sample(values: FloatArray) = (values[i / 2] + values[(i + 1) / 2]) * .5f
                val x = .5f + sign * sample(offset)
                val ns = i * 60_000_000L
                velocity += ((x - previous) / .06f - velocity) * .52f
                previous = x
                axis.update(x, velocity, ns, 58_000_000L, sample(score), i + 1, 2, 2,
                    pan = true, center = true, yawRate = sign * sample(gyro), stabilizedVideo = true)
                guard.update(ns, x, .5f, sample(score), 1, axis.command, .5f)
                if (i % 2 == 0) commands[i / 2] = sign * (guard.x - .5f)
            }
            println("Y+F signed commands " + commands.contentToString())
            assertTrue(commands[5] < -.03f)
            assertTrue(commands.all { abs(it) <= .101f })
            assertTrue(abs(commands[8]) < abs(commands[7]))
            assertTrue(abs(commands[8]) < .03f)
            assertTrue(abs(commands.last()) < .005f)
        }
    }

    @Test fun brakeWhileThePreviewStillShowsTheSameOffset() {
        // The Y+F recording preview still showed a 6% error at ~16 deg/s.
        // A signed gyro must brake this approach, never accelerate a reversal.
        for (side in listOf(-1f, 1f)) {
            fun run(rate: Float): TrackingResponse {
                val axis = TrackingResponse()
                repeat(10) { i ->
                    axis.update(.5f + side * .063f, 0f, i * 62_500_000L, 60_000_000L,
                        .95f, i + 1, 2, 2, pan = true, center = true, yawRate = rate, stabilizedVideo = true)
                }
                return axis
            }
            val still = run(0f)
            val closing = run(side * 16f)
            assertTrue((still.command - .5f) * side > .04f)
            assertEquals(still.command, run(-side * 16f).command, .00001f)
            assertEquals(.5f, closing.command, .00001f)
            assertEquals(still.display, closing.display, 0f)
            closing.reset()
            repeat(10) { i ->
                closing.update(.5f + side * .063f, 0f, i * 62_500_000L, 60_000_000L,
                    .95f, i + 1, 2, 2, pan = true, center = true, yawRate = 0f, stabilizedVideo = true)
            }
            assertEquals(still.command, closing.command, .00001f)
        }
    }
}
