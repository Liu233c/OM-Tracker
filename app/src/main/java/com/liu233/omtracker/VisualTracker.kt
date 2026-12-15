package com.liu233.omtracker

import android.graphics.RectF
import java.nio.ByteBuffer

interface VisualTracker {
    data class Result(
        val box: RectF, val score: Float, val inferMs: Float, val peakMargin: Float = 0f,
        val corroborated: Boolean = false
    )

    val name: String

    fun initFromGpu(gpu: GpuFrameCapture, initBox: RectF, roi: RectF): Boolean

    fun trackFromGpu(
        gpu: GpuFrameCapture,
        roi: RectF,
        eraseNormBox: RectF? = null,
        eraseBandPx: Float = 14f,
        searchScaleMul: Float = 1.0f,
        anchorAppSim: Float = 1.0f,
        predDx: Float = 0f,
        predDy: Float = 0f,
        allowPboPipeline: Boolean = false
    ): Result?

    /**
     * Thread-safe stateless probe on CPU ByteBuffer (used by async ReDetectWorker).
     */
    fun probeAt(
        rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int,
        probeCx: Float, probeCy: Float, probeW: Float, probeH: Float, roi: RectF
    ): Result?

    /** Hard relock after target loss (resets dynamic template back to anchor). */
    fun relock(box: RectF)

    /** Gentle box calibration (e.g. class-matched detector assist) without resetting dynamic template. */
    fun softAdjust(box: RectF)

    fun close()
}
