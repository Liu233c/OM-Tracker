package com.liu233.omtracker

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class PreviewBoundsTest {
    @Test fun shutterDisambiguatesDarkPhotoAndVideoAtBothCaptureScales() {
        for ((w, h) in listOf(450 to 1000, 320 to 710)) {
            val stride = w * 4 + 16
            val pixels = ByteBuffer.allocate(stride * h)
            fun detect() = PreviewBounds.xiaomiControls(1080, 2400, pixels, w, h, stride, 4)
            fun paint(x: Float, y: Float, r: Int, g: Int, b: Int) {
                val i = (y * h).toInt() * stride + (x * w).toInt() * 4
                pixels.put(i, r.toByte()).put(i + 1, g.toByte()).put(i + 2, b.toByte())
            }
            fun core(r: Int, g: Int, b: Int) {
                for (x in listOf(.46f, .50f, .54f)) for (y in listOf(.85f, .87f, .89f)) paint(x, y, r, g, b)
            }
            assertNull(detect())
            core(255, 255, 255)
            assertNull(detect())
            for (x in listOf(.415f, .585f)) paint(x, .87f, 255, 255, 255)
            paint(.5f, .760f, 103, 103, 103) // Actual mode-selector handle on 24117RK2CC
            val photo = checkNotNull(detect())
            assertFalse(photo.isWideVideo)
            assertEquals(1074f, (photo.top + photo.bottom) * 1200f, .1f)
            paint(.3f, .760f, 8, 7, 5)
            assertNull(detect())
            core(207, 53, 42)
            val video = checkNotNull(detect())
            assertTrue(video.isWideVideo)
            assertEquals(1260f, (video.top + video.bottom) * 1200f, .1f)
            core(55, 55, 55)
            assertNull(detect())
        }
    }

    @Test fun darkVideoEdgesCannotMoveTheCenterToTheModeSelector() {
        for (bottom in listOf(.66f, .744f, .755f, .91f, .925f, null)) {
            val video = checkNotNull(PreviewBounds.xiaomi(1080, 2400, .126f, bottom))
            assertEquals(1260f, (video.bottom + video.top) * 1200f, .01f)
            assertEquals(1920f, (video.bottom - video.top) * 2400f, .01f)
        }
    }

    @Test fun photoLayoutRequiresBothEdgesAndUncertainFramesKeepPreviousBounds() {
        val photo = checkNotNull(PreviewBounds.xiaomi(1440, 3200, .149f, .746f))
        assertEquals(1920f, (photo.bottom - photo.top) * 3200f, .01f)
        assertNull(PreviewBounds.xiaomi(1080, 2400, null, null))
        assertNull(PreviewBounds.xiaomi(1080, 2400, .149f, .93f))
        assertNull(PreviewBounds.xiaomi(1080, 2400, .16f, .74f))
        assertNull(PreviewBounds.xiaomi(1080, 1920, .125f, .74f))
    }
}
