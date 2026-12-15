package com.liu233.omtracker

import org.junit.Assert.*
import org.junit.Test

class DetailTrackingTest {
    @Test fun centeredDetailKeepsPaddingAndExcludesDisconnectedMarginText() {
        for (inverted in listOf(false, true)) {
            val image = IntArray(32 * 32) { i ->
                val x = i % 32
                val y = i / 32
                val shape = (x in 11..20 && y in 8..23) || (y in 1..3 && x % 4 == 0)
                if (shape != inverted) 234 else 37
            }
            assertEquals(SelectionDetail.Bounds(9, 6, 23, 26), SelectionDetail.find(image))
        }
    }

    @Test fun smallForegroundCanOccupyLessThanSixPercentOfSelection() {
        val image = IntArray(32 * 32) { i ->
            if (i % 32 in 12..19 && i / 32 in 13..18) 240 else 105
        }
        assertEquals(SelectionDetail.Bounds(10, 11, 22, 21), SelectionDetail.find(image))
        assertNull(SelectionDetail.find(IntArray(32 * 32) { if (it % 31 == 0) 255 else 105 }))
    }

    @Test fun lowContrastClippedAndOffCenterSelectionsKeepUserBounds() {
        fun sample(start: Int, end: Int, color: Int) = IntArray(32 * 32) {
            if (it % 32 in start..end && it / 32 in 8..23) color else 40
        }
        assertNull(SelectionDetail.find(sample(10, 21, 65)))
        assertNull(SelectionDetail.find(sample(0, 27, 245)))
        assertNull(SelectionDetail.find(sample(2, 13, 245)))
        assertNull(SelectionDetail.find(IntArray(32 * 32) { if (it % 4 == 2) 255 else 0 }))
    }

    @Test fun gapSearchAdvancesDespiteDecayAndExpires() {
        for (sign in listOf(-1f, 1f)) {
            val axis = SearchMotion()
            axis.observe(100f, 0L)
            axis.observe(100f + 20f * sign, 20_000_000L)
            repeat(4) { axis.miss() }
            assertEquals(42f * sign, axis.searchOffset(180_000_000L), .001f)
            assertEquals(0f, axis.searchOffset(221_000_000L), 0f)
            axis.reset()
            assertEquals(0f, axis.searchOffset(50_000_000L), 0f)
        }
    }

    private val guard = VotStartGuard()
    private fun sample(ms: Long, score: Float, evidence: Boolean, x: Float = .62f) =
        guard.update(ms * 1_000_000L, x, .5f, score, 1, .71f, .5f, corroborated = evidence)

    private fun lock() {
        guard.select(.62f, .5f, .05f, .05f)
        for (i in 0L..6L) sample(40 * i, .83f, false)
        assertTrue(guard.active)
    }

    @Test fun independentMatchBridgesBriefDropButCannotStartOrSustainMotion() {
        repeat(6) { assertEquals(VotStartGuard.Action.WAIT, sample(it * 40L, .31f, true)) }
        lock()
        for (ms in listOf(280L, 320L, 360L)) {
            assertEquals(VotStartGuard.Action.SEND, sample(ms, .28f, true))
            assertTrue(guard.x in .5f.. .5351f)
        }
        assertEquals(VotStartGuard.Action.STOP, sample(400, .28f, true))
        assertFalse(guard.active)
        assertEquals(VotStartGuard.Action.WAIT, sample(440, .28f, true))
    }

    @Test fun weakEvidenceNeverAllowsLargeJumpStalePositionOrNearZeroScore() {
        lock()
        assertEquals(VotStartGuard.Action.STOP, sample(280, .32f, true, x = .7f))
        lock()
        assertEquals(VotStartGuard.Action.STOP, sample(315, .31f, true))
        lock()
        assertEquals(VotStartGuard.Action.STOP, sample(280, .18f, true))
        lock()
        assertEquals(VotStartGuard.Action.STOP, sample(280, .24f, false))
    }
}
