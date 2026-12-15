package com.liu233.omtracker

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class TrackingMotionTest {
    /** Repeatable stress test, not a fitted model of the motors. The subject moves,
     * stops, then turns twice. Positive corrections reduce the error after a delay. */
    @Test fun delayedResponseBrakesOnStopsAndTurns() {
        for (hz in listOf(20, 30, 60)) {
            val axis = TrackingResponse()
            val guard = VotStartGuard()
            guard.select(.5f, .5f, .15f, .15f)
            val delay = FloatArray((hz * .15f).toInt())
            val dt = 1f / hz
            var image = .5f
            var previous = image
            var velocity = 0f
            var rate = 0f
            var overshoot = 0f
            var movementError = 0f
            var peakStep = 0f
            var last = .5f
            var variation = 0f
            for (i in 0 until 11 * hz) {
                val targetRate = when (i / hz) {
                    1, 2 -> .14f
                    5, 6 -> -.16f
                    7 -> .16f
                    else -> 0f
                }
                val now = i * 1_000_000_000L / hz
                rate += (delay[i % delay.size] * 2.8f - rate) * dt / (.12f + dt)
                image += (targetRate - rate) * dt
                val noise = if (i % 2 == 0) .0015f else -.0015f
                val x = image + noise
                velocity += ((x - previous) / dt - velocity) * .52f
                previous = x
                axis.update(x, velocity, now, 12_000_000L, .9f, i + 1, 2, 2)
                guard.update(now, x, .5f, .9f, 1, axis.command, .5f)
                delay[i % delay.size] = guard.x - .5f
                val step = abs(guard.x - last)
                peakStep = maxOf(peakStep, step)
                variation += step
                last = guard.x
                if (targetRate != 0f) movementError += abs(image - .5f) * dt
                if (i / hz in 3..4 || i >= 8 * hz) overshoot = maxOf(overshoot, .5f - image)
            }
            val stats = "hz=$hz overshoot=$overshoot final=$image step=$peakStep totalVariation=$variation movingError=${movementError / 5}"
            println(stats)
            assertTrue(stats, overshoot < .013f && abs(image - .5f) < .012f)
            assertTrue(stats, peakStep < .035f && variation < .9f)
            assertTrue(stats, movementError / 5 < .046f)
        }
    }

    @Test fun isolatedSoftDipSkipsOneCommandWithoutRestartingOrRenewingTheDeadline() {
        val guard = established()
        val last = guard.x
        assertEquals(VotStartGuard.Action.SKIP, guard.update(750_000_000, .545f, .5f, .31f, 1, .95f, .05f))
        assertTrue(guard.active)
        assertEquals(last, guard.x, 0f)
        assertEquals(.5f, guard.y, 0f)
        assertEquals(VotStartGuard.Action.SEND, guard.update(800_000_000, .545f, .5f, .9f, 1, .56f, .5f))
        assertEquals(.56f, guard.x, 1e-5f)
        assertEquals(VotStartGuard.Action.SKIP, guard.update(850_000_000, .545f, .5f, .31f, 1, .56f, .5f))
        assertEquals(VotStartGuard.Action.STOP, guard.update(930_000_000, .545f, .5f, .9f, 1, .56f, .5f))
    }

    @Test fun neverCoastsOnLossJumpSecondWeakFrameStrongCommandOrRotation() {
        fun sample(guard: VotStartGuard, t: Long, score: Float, x: Float = .54f, axis: Int = 1) =
            guard.update(t * 1_000_000, x, .5f, score, axis, .56f, .5f)
        for (score in listOf(0f, .2f, Float.NaN)) {
            assertEquals(VotStartGuard.Action.STOP, sample(established(), 750, score))
        }
        assertEquals(VotStartGuard.Action.STOP, sample(established(), 750, .30f, x = .67f))
        assertEquals(VotStartGuard.Action.STOP, sample(established(), 750, .30f, axis = 3))
        assertEquals(VotStartGuard.Action.STOP, sample(established(.65f), 750, .30f))
        val guard = established()
        assertEquals(VotStartGuard.Action.SKIP, sample(guard, 750, .28f))
        assertEquals(VotStartGuard.Action.STOP, sample(guard, 800, .32f))
        assertFalse(guard.active)
        assertEquals(.5f, guard.x, 0f)
        assertEquals(VotStartGuard.Action.WAIT, sample(guard, 850, .9f))
        assertEquals(VotStartGuard.Action.SEND, sample(guard, 900, .9f))
        assertEquals(.525f, guard.x, 1e-6f)
    }

    @Test fun weakFrameNearOrAcrossCenterCannotProlongCorrection() {
        for (position in listOf(.508f, .499f)) {
            val guard = established(command = .52f, position = .516f)
            assertTrue(guard.x > .5f)
            assertEquals(VotStartGuard.Action.STOP, guard.update(750_000_000, position, .5f, .3f, 1, .52f, .5f))
            assertEquals(.5f, guard.x, 0f)
        }
    }

    @Test fun centerOrSignCrossingImmediatelyRemovesPreviousDirection() {
        for ((position, command) in listOf(.50f to .50f, .40f to .44f, .39f to .56f)) {
            val guard = established()
            assertEquals(VotStartGuard.Action.SEND, guard.update(750_000_000, position, .5f, 1f, 1, command, .5f))
            assertEquals(.5f, guard.x, 0f)
            guard.update(800_000_000, .42f, .5f, 1f, 1, .32f, .5f)
            assertTrue(guard.x in .46f.. .499f)
        }
    }

    private fun established(command: Float = .56f, position: Float = .54f) = VotStartGuard().apply {
        select(position, .5f, .2f, .2f)
        for (i in 0..14) update(i * 50_000_000L, position, .5f, .9f, 1, command, .5f)
    }
}
