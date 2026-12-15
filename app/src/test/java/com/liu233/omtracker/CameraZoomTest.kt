package com.liu233.omtracker

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class CameraZoomTest {
    private fun strip(vararg active: Int): ByteBuffer {
        val out = ByteBuffer.allocate(CameraZoom.W * CameraZoom.H * 4)
        for (i in 0..4) for (y in 12..21) for (x in 19..24) {
            val at = (y * CameraZoom.W + x + i * 48) * 4
            val color = if (i in active) 0xd6382dff else 0xecececff
            out.putInt(at, color.toInt())
        }
        return out
    }

    @Test fun requiresSingleSelectionAndMatchingLayout() {
        listOf(.6f, 1f, 2f, 3.2f, 5f).forEachIndexed { i, z ->
            assertEquals(z, CameraZoom.read(strip(i)))
        }
        assertNull(CameraZoom.read(strip(1, 2)))
        assertNull(CameraZoom.read(strip()))
        assertNull(CameraZoom.read(ByteBuffer.allocate(10)))
        val noLabels = strip(2)
        repeat(CameraZoom.H) { y ->
            for (x in 0 until CameraZoom.W) if (x !in 100..130) noLabels.putInt((y * CameraZoom.W + x) * 4, 0)
        }
        assertNull(CameraZoom.read(noLabels))
    }

    @Test fun neverAccelerateOnAHiddenOrTransientZoomBar() {
        val zoom = CameraZoom()
        zoom.observe(2f)
        zoom.observe(1f)
        repeat(30) { zoom.observe(null) }
        zoom.observe(1f)
        assertEquals(2f, zoom.detected, 0f)
        zoom.observe(1f)
        assertEquals(1f, zoom.detected, 0f)
    }

    @Test fun centerAndDirectionArePreservedOnBothSides() {
        for (i in 0..1000) {
            val p = i / 1000f
            assertEquals(p, CameraZoom.command(p, 1f), 0f)
            var last = p
            for (z in listOf(2f, 3.2f, 5f, 10f, 30f)) {
                val cmd = CameraZoom.command(p, z)
                assertTrue(cmd in minOf(.5f, last) - 1e-6f..maxOf(.5f, last) + 1e-6f)
                last = cmd
            }
        }
        assertEquals(.5f, CameraZoom.command(.5f, 5f), 0f)
    }
}
