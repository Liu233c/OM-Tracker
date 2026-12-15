package com.liu233.omtracker

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class TrackingResponseTest {
    private val frame = 16_666_667L

    @Test fun preservesFractionalPeriodsAtCommonCameraRates() {
        fun updates(rate: Int, fast: Boolean): Int {
            val pacer = VotPacer()
            return (0 until rate).count { pacer.due(it * 1_000_000_000L / rate, fast) }
        }
        assertEquals(30, updates(60, false))
        assertEquals(45, updates(60, true))
        assertEquals(45, updates(90, true))
        assertEquals(30, updates(30, true))
        assertEquals(22, updates(22, true))
    }

    @Test fun neverBurstsAfterAStallAndStartsImmediatelyOnRelock() {
        val pacer = VotPacer()
        assertTrue(pacer.due(0, true))
        assertTrue(pacer.due(700_000_000, true))
        assertFalse(pacer.due(700_500_000, true))
        pacer.reset()
        assertTrue(pacer.due(701_000_000, true))
    }

    @Test fun fasterStartStillHoldsCenterAndLimitsEdgeCommands() {
        val axis = TrackingResponse()
        axis.update(.55f, 0f, frame, 0L, .9f, 1, 2, 2)
        assertTrue(axis.command > .545f)
        axis.update(.55f, 0f, 2 * frame, 0L, .9f, 2, 2, 2)
        assertTrue(axis.command > .57f)
        axis.reset()
        repeat(120) { i ->
            axis.update(if (i % 2 == 0) .503f else .497f, 0f, i * frame, 0L, .9f, i + 1, 2, 2)
            assertEquals(.5f, axis.command, 0f)
        }
        axis.reset()
        axis.update(.99f, 1f, frame, 0L, .9f, 10, 2, 2)
        assertEquals(.98f, axis.command, 0f)
    }

    @Test fun holdsCenterThroughNoiseAndReleasesOnlyBeyondOuterThreshold() {
        val axis = TrackingResponse()
        fun update(i: Int, x: Float, v: Float = 0f) {
            axis.update(x, v, i * frame, 22_000_000, 1f, i + 1, 2, 2)
        }
        update(0, .57f)
        assertTrue(axis.command > .5f)
        update(1, .508f, -1f)
        assertEquals(.5f, axis.command, 0f)
        repeat(80) { i ->
            val sign = if (i % 2 == 0) -1 else 1
            update(i + 2, .5f + sign * .016f, sign * .9f)
            assertEquals(.5f, axis.command, 0f)
        }
        update(82, .47f, -.6f)
        assertTrue(axis.command < .5f)
        axis.reset()
        update(83, .485f, -.4f)
        assertEquals(.5f, axis.command, 0f)
    }

    @Test fun approachingCenterBrakesWithoutDrivingPastIt() {
        for (sign in listOf(-1f, 1f)) {
            val axis = TrackingResponse()
            axis.update(.5f + sign * .04f, 0f, 0, 0L, 1f, 20, 2, 2)
            val initial = abs(axis.command - .5f)
            axis.update(.5f + sign * .02f, -sign * 1.5f, frame, 25_000_000, 1f, 21, 2, 2)
            assertTrue((axis.command - .5f) * sign in 0f..initial)
        }
    }

    @Test fun displayTracksMovingTargetWithLessLagAtPresentationTime() {
        val axis = TrackingResponse()
        val old = OneEuroFilter(4.5f, 18f, 1.5f)
        var oldError = 0f
        var newError = 0f
        repeat(48) { i ->
            val position = .25f + i * .008f
            val presentation = position + .48f * .024f
            axis.update(position, .48f, i * frame, 16_000_000L, .92f, i + 1, 2, 2)
            oldError += abs(presentation - old.filter(position, i * frame))
            newError += abs(presentation - axis.display)
        }
        assertTrue(newError < oldError * .65f)
    }

    @Test fun stopReversalAndUncertainFramesSuppressExtrapolation() {
        for ((position, score) in listOf(.5f to .9f, .48f to .9f, .52f to .35f)) {
            val axis = TrackingResponse()
            val reference = TrackingResponse()
            for (a in listOf(axis, reference)) a.update(.5f, 0f, 0L, 0, .9f, 1, 2, 2)
            axis.update(position, 1f, frame, 22_000_000L, score, 2, 2, 2)
            reference.update(position, 0f, frame, 22_000_000L, score, 2, 2, 2)
            assertEquals(reference.display, axis.display, 0f)
            assertEquals(reference.command, axis.command, 0f)
        }
    }

    @Test fun standardAndSmoothKeepOriginalResponse() {
        val axis = TrackingResponse()
        axis.update(.6f, 0f, 0, 0, .9f, 35, 0, 0)
        assertEquals(.556f, axis.command, 1e-6f)
        axis.update(.6f, 0f, frame, 0, .9f, 20, 1, 1)
        assertEquals(.584f, axis.command, 1e-6f)
    }
}
