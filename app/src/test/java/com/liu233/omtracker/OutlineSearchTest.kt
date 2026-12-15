package com.liu233.omtracker

import org.junit.Assert.*
import org.junit.Test

class OutlineSearchTest {
    private val n = OutlineSearch.SIZE
    private val outline = OutlineSearch()

    // An asymmetric glyph. Its stroke stays dark on both light and dark surfaces.
    private fun draw(gray: IntArray, side: Int, left: Int, top: Int) {
        for (y in 6..25) for (x in 7..24) {
            if (x <= 16 || y >= 16) {
                gray[(top+y)*side+left+x] = if (x <= 8 || x >= 23 || y <= 7 || y >= 24 ||
                    (x >= 15 && y <= 17)) 21 else 247
            }
        }
    }

    private fun select(invert: Boolean = false) {
        val ref = IntArray(32*32) { 29 }
        draw(ref, 32, 0, 0)
        if (invert) ref.indices.forEach { ref[it] = 255-ref[it] }
        outline.select(ref)
        assertTrue(outline.ready)
    }

    @Test fun lightAndDarkGlyphsSurviveBackgroundChange() {
        for (invert in listOf(false, true)) {
            select(invert)
            val frame = IntArray(n*n) { if (it % 17 < 4) 170 else 231 }
            draw(frame, n, 101, 23)
            if (invert) frame.indices.forEach { frame[it] = 255-frame[it] }
            val pos = outline.locate(frame)
            assertEquals(101f, (pos % n).toFloat(), 1f)
            assertEquals(23f, (pos / n).toFloat(), 1f)
        }
    }

    @Test fun missingOrRepeatedOutlineCannotGuide() {
        select()
        val frame = IntArray(n*n) { 213 }
        assertEquals(-1, outline.locate(frame))
        draw(frame, n, 0, 0)
        draw(frame, n, n-33, n-33)
        assertEquals(-1, outline.locate(frame))
    }

    @Test fun unstructuredReselectionClearsPreviousTemplate() {
        select()
        outline.select(IntArray(32*32) { 110 })
        assertFalse(outline.ready)
    }

    @Test fun touchingTextDoesNotExpandTheSelectionToTheWord() {
        for (inverse in listOf(false, true)) {
            val pixels = IntArray(32 * 32) {
                val x = it % 32
                val y = it / 32
                val gray = when {
                    x in 11..20 && y in 12..19 -> 245
                    y % 8 in 4..5 || x % 8 == 2 -> 184
                    else -> 41
                }
                if (inverse) 255-gray else gray
            }
            assertEquals(SelectionDetail.Bounds(9, 10, 23, 22), SelectionDetail.find(pixels))
        }
    }

    @Test fun anIsolatedTwoToneSubjectKeepsBothShades() {
        val pixels = IntArray(32 * 32) {
            val x = it % 32
            val y = it / 32
            when {
                x in 12..19 && y in 12..19 -> 245
                x in 9..22 && y in 9..22 -> 184
                else -> 41
            }
        }
        assertEquals(SelectionDetail.Bounds(7, 7, 25, 25), SelectionDetail.find(pixels))
    }
}
