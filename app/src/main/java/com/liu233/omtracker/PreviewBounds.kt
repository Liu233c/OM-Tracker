package com.liu233.omtracker

import java.nio.ByteBuffer
import kotlin.math.abs

/** Fractional vertical bounds in a portrait camera buffer. */
internal data class PreviewBounds(val top: Float, val bottom: Float) {
    val isWideVideo get() = top == VIDEO_TOP

    companion object {
        private const val VIDEO_TOP = .125f
        private const val PHOTO_TOP = .1475f

        // Xiaomi's photo shutter stays white even when the scene is too dark
        // to locate either edge. Check the control and both bands outside 4:3.
        // The red video control is not present during every recording layout.
        fun xiaomiControls(
            width: Int, height: Int, rgba: ByteBuffer, w: Int, h: Int, stride: Int, pixelStride: Int
        ): PreviewBounds? {
            if (width <= 0 || height <= 0 || w < 100 || h < 200 || pixelStride < 3 ||
                stride < w * pixelStride || rgba.limit() < stride * h) return null
            val aspect = width.toFloat() / height
            if (aspect !in .445f.. .455f) return null
            fun pixel(x: Float, y: Float) = (y * h).toInt() * stride + (x * w).toInt() * pixelStride
            fun channel(i: Int) = rgba.get(i).toInt() and 255
            fun white(i: Int) = channel(i) > 220 && channel(i + 1) > 220 && channel(i + 2) > 220
            fun red(i: Int) = channel(i) > 150 && channel(i + 1) < 100 && channel(i + 2) < 100
            // The white rim flanks both the still and video shutter.
            for (side in listOf(-1f, 1f)) {
                if ((82..91).none { white(pixel(.5f + side * it / 1000f, .87f)) }) return null
            }
            val core = intArrayOf(pixel(.50f, .87f), pixel(.46f, .87f), pixel(.54f, .87f),
                pixel(.50f, .85f), pixel(.50f, .89f))
            if (core.all { red(it) }) return PreviewBounds(VIDEO_TOP, VIDEO_TOP + aspect * 16f / 9f)
            if (!core.all { white(it) }) return null
            // The mode selector draws a small white handle at (.50, .76).
            // Only sample the side bands, clear of the handle and the overlay.
            fun black(i: Int) = maxOf(channel(i), channel(i + 1), channel(i + 2)) <= 3
            for (x in floatArrayOf(.2f, .3f, .4f, .6f, .7f, .8f)) {
                if (!black(pixel(x, .138f)) || !black(pixel(x, .76f))) return null
            }
            return PreviewBounds(PHOTO_TOP, PHOTO_TOP + aspect * 4f / 3f)
        }

        // On the 20:9 Xiaomi camera UI the video preview extends behind the mode
        // selector and shutter. Dark objects there are not a reliable bottom edge.
        // Identify the layout at the toolbar, then use the full-width image ratio.
        fun xiaomi(width: Int, height: Int, top: Float?, bottom: Float?): PreviewBounds? {
            if (width <= 0 || height <= 0 || top == null) return null
            val aspect = width.toFloat() / height
            if (aspect !in .445f.. .455f) return null
            val video = VIDEO_TOP
            val photo = PHOTO_TOP
            return when {
                abs(top - video) <= .010f -> PreviewBounds(video, video + aspect * 16f / 9f)
                abs(top - photo) <= .009f && bottom != null &&
                    abs(bottom - (photo + aspect * 4f / 3f)) < .018f ->
                    PreviewBounds(photo, photo + aspect * 4f / 3f)
                else -> null // Ambiguous or sleeping camera. Keep the last confirmed layout.
            }
        }
    }
}
