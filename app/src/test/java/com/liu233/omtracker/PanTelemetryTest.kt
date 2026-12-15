package com.liu233.omtracker

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class PanTelemetryTest {
    @Test fun aOneSecondAttitudeFixCannotBecomeOneFrameOfMotion() {
        val motion = PanMotion()
        for (frame in 0..40) {
            val t = 50_000_000L * frame
            val second = frame / 20
            motion.frame(t, 75f + .12f * frame, -18f, -15f + 2.4f * second, second * 1_000_000_000L)
            assertEquals(-15f + .12f * frame, motion.yaw, .001f)
            assertEquals(if (frame == 0) 0f else .12f, motion.deltaYaw, .001f)
            assertEquals(0f, motion.deltaPitch, .001f)
        }
        motion.frame(2_050_000_000L, 79.8f, -18f, -5f, 2_050_000_000L)
        assertEquals(0f, motion.deltaYaw, .001f)
        assertTrue(motion.yaw in -10.21f..-9.99f)
    }

    @Test fun crossingNorthUsesShortestDeltaAndDisconnectDiscardsOldHeading() {
        val motion = PanMotion()
        motion.frame(0, 179.9f, 0f, 179.9f, 1)
        motion.frame(50_000_000, -179.8f, 0f, -179.8f, 2)
        assertEquals(.3f, motion.deltaYaw, .001f)
        assertEquals(180.2f, motion.yaw, .001f)
        motion.reset()
        motion.frame(100_000_000, -90f, 0f, -30f, 3)
        assertEquals(-30f, motion.yaw, 0f)
        assertEquals(0f, motion.deltaYaw, 0f)
    }

    @Test fun missingSensorStallsAndImplausibleRotationNeverKickThePredictor() {
        val motion = PanMotion()
        motion.frame(0, Float.NaN, 0f, 30f, 1)
        motion.frame(50_000_000, Float.NaN, 0f, 34f, 2)
        assertFalse(motion.estimated)
        assertEquals(34f, motion.yaw, 0f)
        for ((ms, angle) in listOf(100 to 90f, 150 to 120f, 350 to 122f)) {
            motion.frame(ms * 1_000_000L, angle, 0f, 34f, 2)
            assertEquals(0f, motion.deltaYaw, 0f)
        }
        motion.frame(400_000_000, 122.1f, .2f, 34f, 2)
        assertTrue(motion.estimated)
        assertEquals(.1f, motion.deltaYaw, .001f)
        assertEquals(.2f, motion.deltaPitch, .001f)
    }

    @Test fun recordingBudgetRecoversAfterLateFramesWithoutCatchUpBursts() {
        val pacer = EcoPacer()
        val frames = (0 until 600).map { it * 1_000_000_000L / 60 }.filter { pacer.due(it) }
        assertTrue(frames.size in 219..221)
        assertTrue(frames.zipWithNext().all { (a,b) -> b - a >= 30_000_000L })
        assertTrue(pacer.due(12_000_000_000L))
        assertFalse(pacer.due(12_005_000_000L))
        pacer.reset()
        assertTrue(pacer.due(12_006_000_000L))
    }

    @Test fun recordingPacerSpeedsUpThenReturnsToBudgetWithoutBursts() {
        val pacer = EcoPacer()
        val frames = (0 until 1800).map { it * 1_000_000_000L / 60 + (it % 3) * 500_000L }
            .filter { pacer.due(it, moving = it in 10_000_000_000L until 20_000_000_000L) }
        val counts = frames.groupingBy { it / 10_000_000_000L }.eachCount()
        assertTrue(counts.getValue(0L) in 219..221)
        assertTrue(counts.getValue(1L) in 298..301)
        assertTrue(counts.getValue(2L) in 219..221)
        assertTrue(frames.zipWithNext().all { (a, b) -> b - a >= 30_000_000L })
    }

    @Test fun oscillatingSmallErrorsDoNotProduceLargeSpeedChangesOrDelayCentering() {
        for (sign in listOf(-1f, 1f)) {
            val axis = TrackingResponse()
            val guard = VotStartGuard()
            guard.select(.5f, .52f, .2f, .2f)
            var last = .5f
            var velocity = 0f
            var previous = .5f
            var variation = 0f
            var t = 0L
            val intervals = listOf(50, 50, 50, 67, 50, 83, 50, 50, 50, 50, 50)
            repeat(45) { i ->
                val ms = intervals[i % intervals.size]
                val x = if (i in 5..43) .5f + sign * (.023f + (i * 5 % 11 - 5) * .0008f) else .5f
                velocity += ((x - last) * 1000f / ms - velocity) * .52f
                axis.update(x, velocity, t, 12_000_000, .9f, i+1, 2, 2, pan = true)
                guard.update(t, .5f, x, .9f, 1, .5f, axis.command)
                if (i in 15..43) {
                    assertTrue((guard.y - .5f) * sign > .01f)
                    variation += abs(guard.y - previous)
                }
                previous = guard.y
                last = x
                t += ms * 1_000_000L
            }
            assertEquals(.5f, guard.y, 0f)
            assertTrue("variation=$variation", variation < .05f)
        }
    }
}
