package com.liu233.omtracker

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class RecoveryLocatorTest {
    private val finder = RecoveryLocator()
    private val w = 273
    private val h = 455
    private val row = w * 4 + 16
    private val frame = ByteBuffer.allocateDirect(row * h)
    private val first = RecoveryLocator.Patch(74.5f, 71f, 31f, 24f)

    private fun pixel(x: Int, y: Int, luma: Int) {
        val pos = y * row + x * 4
        for (c in 0..2) frame.put(pos + c, luma.toByte())
    }

    private fun background(shift: Int) {
        for (y in 0 until h) for (x in 0 until w) {
            val ink = (x + shift) % 13 < 7 && y % 19 in 5..13
            pixel(x, y, (if (ink) 163 else 22) + (x * y + shift) % 60)
        }
    }

    private fun draw(x: Int, y: Int, brightness: Int = 0) {
        for (i in 0..30) for (j in 0..23) {
            val white = j in 2..8 && i in 2..25 || (i-19)*(i-19) + (j-16)*(j-16) < 31
            pixel(x+i, y+j, brightness + if (white) 195 else 18)
        }
    }

    private fun select() {
        background(0)
        draw(59, 59)
        finder.select(frame, w, h, row, first)
        background(8)
    }

    private fun find(bottom: Int = 439) = finder.locate(frame, w, h, row, 9, 15, w-10, bottom, 31f, 24f)

    @Test fun recoversNearBottomAcrossChangedTextWithoutReadingPadding() {
        select()
        draw(228, 413, 39)
        frame.position(22)
        val result = requireNotNull(find())
        assertTrue(result.toString(), result.unique)
        assertEquals(243.5f, result.patch.x, 1f)
        assertEquals(425f, result.patch.y, 1f)
        assertEquals(22, frame.position())
        assertFalse(find(390)?.unique == true)
    }

    @Test fun rejectsDuplicatesAndRecoversWhenOneLeaves() {
        select()
        draw(171, 240)
        draw(65, 377, 10)
        val both = requireNotNull(find())
        assertTrue(both.toString(), both.ambiguous)
        assertFalse(both.unique)
        background(4)
        draw(61, 370)
        assertTrue(find()?.unique == true)
    }

    @Test fun flatOrTinySelectionCannotReusePreviousIdentity() {
        select()
        draw(74, 200)
        assertTrue(find()?.unique == true)
        for (y in 59..83) for (x in 59..90) pixel(x, y, 236)
        finder.select(frame, w, h, row, first)
        assertNull(find())
        select()
        draw(74, 200)
        finder.select(frame, w, h, row, first.copy(width = 7f))
        assertNull(find())
    }

    @Test fun ignoresClutterAloneAndInvalidBounds() {
        select()
        assertFalse(find()?.unique == true)
        assertNull(find(37))
        assertNull(finder.locate(frame, w, h, row, 0, 0, w, h, 7f, 22f))
    }

    @Test fun modelMustConfirmLocationAndPeak() {
        val match = RecoveryLocator.Match(first, .88f, .6f)
        assertTrue(match.agrees(76f, 68f, .66f, .2f))
        assertFalse(match.agrees(76f, 68f, .35f, .2f))
        assertFalse(match.agrees(76f, 68f, .51f, .04f))
        assertFalse(match.agrees(76f, 91f, .9f, .2f))
        assertFalse(match.copy(alternative = .85f).agrees(76f, 68f, .9f, .2f))
    }

    @Test fun staleRepeatedOrDistantMeasurementsCannotConfirmEachOther() {
        val gate = RecoveryGate()
        fun checkAt(t: Long, x: Float) = gate.confirm(t, x, 42f, 20f, .57f, .81f, false)
        assertFalse(checkAt(0L, 11f))
        assertFalse(checkAt(0L, 11f))
        assertFalse(checkAt(500_000_000L, 11f))
        assertFalse(checkAt(533_000_000L, 61f))
        assertTrue(checkAt(567_000_000L, 69f))
        assertFalse(checkAt(600_000_000L, 70f))
        gate.clear()
        assertFalse(checkAt(633_000_000L, 71f))
    }

    @Test fun aStrongVisualMatchStillHasAFastPath() {
        val gate = RecoveryGate()
        assertTrue(gate.confirm(0L, 100f, 50f, 20f, .8f, .70f, false))
        assertTrue(gate.confirm(1L, 20f, 50f, 20f, .66f, .51f, true))
    }
}
