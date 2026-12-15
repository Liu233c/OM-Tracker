package com.liu233.omtracker

import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class PanMotionTest {
    private data class Stats(
        val rateRipple: Float, val idle: Int, val commandVariation: Float,
        val followError: Float, val overshoot: Float
    )

    // Simulate a delayed pan with a constant-speed subject in both directions.
    // Use actual time steps, including the 45 Hz send scheduler on faster cameras.
    private fun follow(
        hz: Int, speed: Float, pan: Boolean, latencyMs: Int = 150, center: Boolean = false, gyro: Boolean = false
    ): Stats {
        val response = TrackingResponse()
        val guard = VotStartGuard()
        val pacer = VotPacer()
        val delay = FloatArray((hz * latencyMs + 500) / 1000)
        val dt = 1f / hz
        var error = 0f
        var rate = 0f
        var last = .5f
        var velocity = 0f
        var lastCommand = .5f
        var ripple = 0f
        var variation = 0f
        var idle = 0
        var count = 0
        var overshoot = 0f
        var followError = 0f
        guard.select(.5f, .5f, .2f, .2f)
        for (i in 0 until 14 * hz) {
            val sec = i / hz
            val target = when (sec) {
                in 1..5 -> speed
                in 8..12 -> -speed
                else -> 0f
            }
            val slot = i % delay.size
            rate += (delay[slot] * 2.8f - rate) * dt / (.12f + dt)
            error += (target - rate) * dt
            // Subpixel drift plus up to ~2 pixels of center noise on a 640 px crop.
            val x = .5f + error + ((i * 37 % 17) - 8) * .0004f
            val t = i * 1_000_000_000L / hz
            velocity += ((x - last) / dt - velocity) * .52f
            last = x
            response.update(x, velocity, t, 12_000_000, .9f, i + 1, 2, 2, pan, center,
                yawRate = if (gyro) rate * 70f else Float.NaN)
            if (pacer.due(t, true)) {
                guard.update(t, x, .5f, .9f, 3, response.command, .5f)
            }
            delay[slot] = guard.x - .5f
            if (sec in 3..5 || sec in 10..12) {
                val delta = rate - target
                ripple += delta * delta
                variation += abs(guard.x - lastCommand)
                if (guard.x == .5f) idle++
                count++
            }
            lastCommand = guard.x
            if (target != 0f) followError += abs(error) * dt
            if (sec in 6..7) overshoot = maxOf(overshoot, -error)
            if (sec == 13) overshoot = maxOf(overshoot, error)
        }
        return Stats(sqrt(ripple / count), idle, variation, followError / 10, overshoot)
    }

    @Test fun sustainedPanSmoothsMotionWithoutStallingOrLosingTheSubject() {
        for (hz in listOf(20, 30, 60)) for (speed in listOf(.025f, .05f, .10f, .16f)) {
            val reference = follow(hz, speed, false)
            val stats = follow(hz, speed, true)
            val result = "hz=$hz speed=$speed $stats reference=$reference"
            println(result)
            assertEquals(result, 0, stats.idle)
            assertTrue(result, stats.commandVariation < .9f * reference.commandVariation)
            assertTrue(result, stats.followError < reference.followError + .005f)
            assertTrue(result, stats.overshoot < .013f)
            if (speed == .025f || speed == .16f) assertTrue(result, stats.rateRipple < reference.rateRipple)
        }
    }

    @Test fun centeringDuringPan() {
        for (hz in listOf(20, 30, 60)) for (speed in listOf(.025f, .05f, .10f, .16f)) {
            val prior = follow(hz, speed, true)
            val assisted = follow(hz, speed, true, center = true)
            val result = "new=$hz speed=$speed $assisted reference=$prior"
            println(result)
            assertEquals(result, 0, assisted.idle)
            assertTrue(result, assisted.followError < prior.followError * .90f)
            assertTrue(result, assisted.commandVariation < prior.commandVariation * 1.10f)
            assertTrue(result, assisted.rateRipple < prior.rateRipple * 1.2f)
            assertTrue(result, assisted.overshoot < .016f)
        }
    }

    @Test fun measuredPanBrakesBeforeThePreviewReachesCenter() {
        for (hz in listOf(20, 30, 60)) for (speed in listOf(.025f, .05f, .10f, .16f)) {
            val prior = follow(hz, speed, true, center = true)
            val corrected = follow(hz, speed, true, center = true, gyro = true)
            val result = "brake=$hz speed=$speed $corrected reference=$prior"
            println(result)
            assertTrue(result, corrected.followError <= prior.followError + .002f)
            assertTrue(result, corrected.overshoot <= prior.overshoot + .0015f)
            assertTrue(result, corrected.commandVariation < prior.commandVariation * 1.2f)
            assertEquals(result, 0, corrected.idle)
        }
    }

    // The monitor test moves 18 px either side of center in a 960 px preview.
    // Include a motor threshold, late preview and a stationary tail.
    @Test fun slowReversalsWithMotorThreshold() {
        for (hz in listOf(30,60)) {
            val dt = 1f / hz
            val delay = FloatArray((.26f * hz + .5f).toInt())
            var camera = 0f
            var rate = 0f
            var previous = .5f
            var velocity = 0f
            val r = TrackingResponse()
            val guard = VotStartGuard()
            val pacer = VotPacer()
            var err = 0f
            var peak = 0f
            var tail = 0f
            repeat(hz * 13) { i ->
                val t = i * dt
                val slot = i % delay.size
                val cmd = delay[slot]
                val demand = cmd - cmd.coerceIn(-.012f, .012f)
                rate += (demand * 6f - rate) * dt / (.20f + dt)
                camera += rate * dt
                val target = if (t in 1f..9f) .019f * kotlin.math.sin((t - 1f) * Math.PI.toFloat() / 2) else 0f
                val error = target - camera
                val x = .5f + error + .00024f * (i * 5 % 11 - 5)
                val ns = i * 1_000_000_000L / hz
                velocity += ((x - previous) / dt - velocity) * .52f
                previous = x
                r.update(x, velocity, ns, 12_000_000L, .9f, i + 1, 2, 2, pan = true, center = true, yawRate = rate * 70f)
                if (pacer.due(ns, true)) guard.update(ns,x,.5f,.9f,1,r.command,.5f)
                delay[slot] = guard.x - .5f
                if (t in 1f..9f) {
                    err += abs(error) * dt / 8f
                    peak = maxOf(peak,abs(error))
                }
                if (t > 11f) tail = maxOf(tail,abs(error))
            }
            println("slow=$hz mean=$err peak=$peak tail=$tail")
            assertTrue(err < .012f)
            assertTrue(peak < .024f)
            assertTrue(tail < .005f)
        }
    }

    @Test fun stableSmallOffsetConvergesOnBothAxesWithoutReversing() {
        for (pan in listOf(true, false)) for (sign in listOf(-1, 1)) for (hz in listOf(20, 30, 60)) {
            val response = TrackingResponse()
            val guard = VotStartGuard()
            val delay = FloatArray((.15f * hz + .5f).toInt())
            var error = .013f * sign
            var rate = 0f
            var firstMs = -1
            var reversals = 0
            val dt = 1f / hz
            for (i in 0..hz * 3) {
                val t = i * 1_000_000_000L / hz
                val slot = i % delay.size
                rate += (delay[slot] * 2.8f - rate) * dt / (.12f + dt)
                error -= rate * dt
                val x = .5f + error
                response.update(x, -rate, t, 12_000_000L, .9f, i + 1, 2, 2, pan, center = true)
                guard.update(t, x, .5f, .9f, 3, response.command, .5f)
                delay[slot] = guard.x - .5f
                if (delay[slot] * sign < 0f) reversals++
                if (firstMs < 0 && guard.x != .5f) firstMs = i * 1000 / hz
            }
            val result = "static=$hz pan=$pan sign=$sign firstMs=$firstMs residual=$error"
            println(result)
            assertTrue(result, firstMs in 60..230)
            assertEquals(result, 0, reversals)
            assertTrue(result, abs(error) < .005f)
        }
    }

    @Test fun centerNoiseAndLowConfidenceDoNotRestartMotors() {
        for (pan in listOf(true, false)) {
            val axis = TrackingResponse()
            repeat(120) { i ->
                val x = if (i < 60) .5f + (if (i % 2 == 0) .008f else -.008f) else .513f
                val score = if (i < 60) .95f else .38f
                axis.update(x, 0f, i * 50_000_000L, 0L, score, 10, 2, 2, pan, center = true)
                assertEquals(.5f, axis.command, 0f)
            }
            repeat(10) { i ->
                axis.update(.513f, 0f, (120 + i) * 50_000_000L, 0L, .9f, 10, 2, 2, pan, center = true)
            }
            assertTrue(axis.command > .5f)
            axis.update(.498f, -.15f, 6_500_000_000L, 0L, .9f, 10, 2, 2, pan, center = true)
            assertEquals(.5f, axis.command, 0f)
            axis.reset()
            axis.update(.513f, 0f, 6_550_000_000L, 0L, .9f, 10, 2, 2, pan, center = true)
            assertEquals(.5f, axis.command, 0f)
        }
    }

    @Test fun trimRequiresLiveStationaryPhoneAndStopsAtCenter() {
        for (sign in listOf(-1f, 1f)) {
            fun settle(rate: Float): TrackingResponse {
                val axis = TrackingResponse()
                repeat(45) {
                    axis.update(.5f + .010f * sign, 0f, it * 33_333_333L, 12_000_000, .9f,
                        it + 1, 2, 2, pan = true, center = true, yawRate = rate)
                }
                return axis
            }
            val trimmed = settle(0f)
            val noSensor = settle(Float.NaN)
            assertEquals(noSensor.command, settle(sign * 4f).command, 1e-5f)
            assertTrue((trimmed.command - noSensor.command) * sign > .005f)
            trimmed.update(.50f, -.04f * sign, 1_500_000_000L, 12_000_000, .9f,
                46, 2, 2, pan = true, center = true, yawRate = 0f)
            assertEquals(.5f, trimmed.command, 0f)
        }
    }

    @Test fun panAxisFollowsTheClampEvenWithAPortraitLockedCamera() {
        for (mount in 1..4) for (rotation in 0..3) {
            val axis = BleDuml.autoVotAxis(GimbalModel.OM7, mount, rotation)
            val panX = BleDuml.yawUsesScreenX(mount, axis)
            assertEquals(mount <= 2 || rotation % 2 == 1, panX)
            val x = if (panX) .54f else .5f
            val y = if (panX) .5f else .54f
            BleDuml.mapVotBox(axis, x, y, .2f, .2f) { u, v, _, _ ->
                assertEquals(.04f, abs((if (mount <= 2) v else u) - .5f), 1e-6f)
                assertEquals(.5f, if (mount <= 2) u else v, 0f)
                assertEquals(if (mount <= 2) v < .5f else u > .5f, BleDuml.positivePanRight(mount, axis))
            }
        }
    }

    @Test fun panBrakesAtCenterAndRestartsGentlyAfterReset() {
        val response = TrackingResponse()
        fun sample(i: Int, x: Float, v: Float) {
            response.update(x, v, i * 50_000_000L, 12_000_000, .95f, 6, 2, 2, pan = true)
        }
        repeat(10) { sample(it, .61f, .14f) }
        assertTrue(response.command > .6f)
        sample(10, .507f, -.15f)
        assertEquals(.5f, response.command, 0f)
        sample(11, .49f, -.12f)
        assertEquals(.5f, response.command, 0f)
        response.reset()
        sample(12, .20f, .6f)
        assertEquals(.488f, response.command, 1e-6f)
    }

    @Test fun repeatedBriefLocksStopImmediatelyAndRequireStableRecovery() {
        val guard = VotStartGuard()
        fun sample(ms: Long, valid: Boolean = true) =
            guard.update(ms * 1_000_000, .55f, .5f, if (valid) .9f else .1f, 3, .56f, .5f)
        for (t in listOf(0L, 150L)) {
            assertEquals(VotStartGuard.Action.WAIT, sample(t))
            assertEquals(VotStartGuard.Action.SEND, sample(t + 50))
            assertEquals(VotStartGuard.Action.STOP, sample(t + 100, false))
            assertEquals(VotStartGuard.StopReason.CONFIDENCE, guard.stopReason)
        }
        for (t in 300L..750L step 50) {
            assertEquals(VotStartGuard.Action.WAIT, sample(t, t != 400L && t != 550L))
            assertFalse(guard.active)
        }
        assertEquals(VotStartGuard.Action.SEND, sample(800))
        assertEquals(VotStartGuard.Action.STOP, sample(850, false))
        guard.select(.55f, .5f, .2f, .2f)
        assertEquals(VotStartGuard.Action.WAIT, sample(900))
        assertEquals(VotStartGuard.Action.SEND, sample(950))
    }
}
