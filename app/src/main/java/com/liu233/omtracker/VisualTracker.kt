package com.liu233.omtracker

import android.graphics.RectF
import java.nio.ByteBuffer

interface VisualTracker {
    data class Result(val box: RectF, val score: Float, val inferMs: Float, val peakMargin: Float = 0f)

    val name: String

    fun init(
        rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int,
        initBox: RectF, roi: RectF
    ): Boolean

    fun initFromGpu(gpu: GpuFrameCapture, initBox: RectF, roi: RectF): Boolean

    fun trackFromGpu(
        gpu: GpuFrameCapture,
        roi: RectF,
        eraseNormBox: RectF? = null,
        searchScaleMul: Float = 1.0f,
        anchorAppSim: Float = 1.0f
    ): Result?

    /**
     * Thread-safe stateless probe on CPU ByteBuffer (used by async ReDetectWorker).
     */
    fun probeAt(
        rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int,
        probeCx: Float, probeCy: Float, probeW: Float, probeH: Float, roi: RectF
    ): Result?

    fun relock(box: RectF)

    fun close()
}
