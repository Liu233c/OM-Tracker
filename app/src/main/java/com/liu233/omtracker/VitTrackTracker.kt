package com.liu233.omtracker

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.RectF
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Zero-GC VitTrack:
 * - Direct FloatBuffer inputs & OnnxTensor.floatBuffer outputs (zero nested array allocations)
 * - Fast row-buffer bilinear crop with in-flight green-bracket self-feedback erasure
 * - Guarded dual-template (immutable anchor + 4-guard online dynamic template)
 * - XNNPACK accelerated + thread-safe probeAt() for async re-detection
 */
class VitTrackTracker(ctx: Context, useNpu: Boolean = true) : VisualTracker {
    companion object {
        private const val Z_SIZE = 128
        private const val X_SIZE = 256
        private const val GRID = 16
        private const val GRID_N = GRID * GRID
        private const val Z_FACTOR = 2.0f
        private const val X_FACTOR = 4.0f
        private const val MEAN_R = 0.485f
        private const val MEAN_G = 0.456f
        private const val MEAN_B = 0.406f
        private const val STD_R = 0.229f
        private const val STD_G = 0.224f
        private const val STD_B = 0.225f
        private const val DYN_UPDATE_STABLE_FRAMES = 25

        fun readAsset(ctx: Context, name: String): ByteArray =
            ctx.assets.open(name).use { it.readBytes() }

        fun allocDirectFloat(count: Int): FloatBuffer =
            ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

        /**
         * Detect whether pixel (r,g,b) matches our own drawn green/yellow/red corner brackets
         * so full-screen MediaProjection never feeds our own overlay back into the tracker.
         */
        fun isOverlayBracketColor(r: Int, g: Int, b: Int): Boolean {
            // #34C759 green, #FFD600 yellow, #FF5252 red (with slight compression/AA tolerance)
            val isGreen = (g > 165 && g - r > 55 && g - b > 45)
            val isYellow = (r > 215 && g > 180 && b < 55)
            val isRed = (r > 215 && g < 110 && b < 110)
            return isGreen || isYellow || isRed
        }
    }

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val sessionLock = Any()
    private val hanning = FloatArray(GRID_N)

    // Pre-allocated Direct FloatBuffers (zero per-frame heap/GC pressure)
    private val anchorBuf = allocDirectFloat(3 * Z_SIZE * Z_SIZE)
    private val dynBuf = allocDirectFloat(3 * Z_SIZE * Z_SIZE)
    private val searchBuf = allocDirectFloat(3 * X_SIZE * X_SIZE)
    private val probeSearchBuf = allocDirectFloat(3 * X_SIZE * X_SIZE)

    private val anchorArr = FloatArray(3 * Z_SIZE * Z_SIZE)
    private val dynArr = FloatArray(3 * Z_SIZE * Z_SIZE)
    private val searchArr = FloatArray(3 * X_SIZE * X_SIZE)
    private val probeSearchArr = FloatArray(3 * X_SIZE * X_SIZE)

    // Reusable output read buffers
    private val out1Arr = FloatArray(GRID_N)
    private val out2Arr = FloatArray(2 * GRID_N)
    private val out3Arr = FloatArray(2 * GRID_N)

    // Pre-allocated GPU readback buffers (256KB max instead of 7.2MB full-screen copy!)
    private val gpuZBuf: ByteBuffer = ByteBuffer.allocateDirect(Z_SIZE * Z_SIZE * 4)
    private val gpuXBuf: ByteBuffer = ByteBuffer.allocateDirect(X_SIZE * X_SIZE * 4)
    private val gpuZBytes = ByteArray(Z_SIZE * Z_SIZE * 4)
    private val gpuXBytes = ByteArray(X_SIZE * X_SIZE * 4)

    // Reusable row copy buffers for async CPU probeAt()
    private var row0Buf = ByteArray(0)
    private var row1Buf = ByteArray(0)

    private var hasDynTemplate = false
    private var stableHighConfFrames = 0

    private var cx = 0f
    private var cy = 0f
    private var bw = 0f
    private var bh = 0f
    private var initBw = 0f
    private var initBh = 0f
    private var isSmallTarget = false
    private var initialized = false

    val backendTag: String
    override val name: String = "VitTrack"

    init {
        val (s, tag) = OrtBackendHelper.createSession(ctx, "vittrack.onnx", useNpu)
        session = s
        backendTag = tag
        val h1d = FloatArray(GRID) { i ->
            (0.5 - 0.5 * cos(2.0 * PI * (i + 1) / (GRID + 1))).toFloat()
        }
        for (y in 0 until GRID) {
            for (x in 0 until GRID) hanning[y * GRID + x] = h1d[y] * h1d[x]
        }
    }

    override fun initFromGpu(gpu: GpuFrameCapture, initBox: RectF, roi: RectF): Boolean {
        bw = max(8f, initBox.width())
        bh = max(8f, initBox.height())
        initBw = bw
        initBh = bh
        val baseSize = sqrt((bw * bh).toDouble()).toFloat()
        isSmallTarget = baseSize < 64f
        cx = initBox.centerX().coerceIn(roi.left, roi.right)
        cy = initBox.centerY().coerceIn(roi.top, roi.bottom)

        val zFac = if (isSmallTarget) 1.6f else Z_FACTOR
        val cropSize = max(14f, ceil(baseSize) * zFac)
        readGpuPatchNormalized(gpu, cx, cy, cropSize, Z_SIZE, gpuZBuf, gpuZBytes, null, anchorArr)
        synchronized(sessionLock) {
            anchorBuf.clear(); anchorBuf.put(anchorArr); anchorBuf.rewind()
            System.arraycopy(anchorArr, 0, dynArr, 0, anchorArr.size)
            dynBuf.clear(); dynBuf.put(dynArr); dynBuf.rewind()
            hasDynTemplate = false
            stableHighConfFrames = 0
            initialized = true
        }
        return true
    }

    override fun trackFromGpu(
        gpu: GpuFrameCapture, roi: RectF, eraseNormBox: RectF?, searchScaleMul: Float, anchorAppSim: Float
    ): VisualTracker.Result? {
        if (!initialized) return null
        val t0 = System.nanoTime()

        val minCrop = if (isSmallTarget) 140f else 32f
        val xFac = if (isSmallTarget) 4.8f else X_FACTOR
        val cropSize = max(minCrop, ceil(sqrt((bw * bh).toDouble())).toFloat() * xFac * searchScaleMul)
        readGpuPatchNormalized(gpu, cx, cy, cropSize, X_SIZE, gpuXBuf, gpuXBytes, eraseNormBox, searchArr)

        var best: VisualTracker.Result?
        synchronized(sessionLock) {
            searchBuf.clear(); searchBuf.put(searchArr); searchBuf.rewind()
            val primaryTpl = if (hasDynTemplate) dynBuf else anchorBuf
            val primaryRes = runInferenceLocked(primaryTpl, searchBuf, cx, cy, cropSize, roi, useHanning = true)
                ?: return null
            best = primaryRes

            if (hasDynTemplate && primaryRes.score < 0.62f) {
                val anchorRes = runInferenceLocked(anchorBuf, searchBuf, cx, cy, cropSize, roi, useHanning = true)
                if (anchorRes != null && anchorRes.score > primaryRes.score + 0.04f) {
                    best = anchorRes
                    System.arraycopy(anchorArr, 0, dynArr, 0, anchorArr.size)
                    dynBuf.clear(); dynBuf.put(dynArr); dynBuf.rewind()
                    hasDynTemplate = false
                    stableHighConfFrames = 0
                }
            }
        }

        val res = best ?: return null
        val score = res.score
        val predBox = res.box

        if (score >= 0.30f) {
            val jumpDist = hypot((predBox.centerX() - cx).toDouble(), (predBox.centerY() - cy).toDouble()).toFloat()
            val maxJump = if (isSmallTarget) max(110f, max(bw, bh) * 2.5f) else (max(bw, bh) * 0.85f + 24f)
            if (jumpDist <= maxJump || score >= 0.78f) {
                cx = predBox.centerX()
                cy = predBox.centerY()
                if (score >= 0.52f) {
                    val initAspect = initBw / max(1f, initBh)
                    val minScale = if (isSmallTarget) 0.75f else 0.45f
                    val maxScale = if (isSmallTarget) 1.35f else 2.1f
                    val targetW = predBox.width().coerceIn(bw * 0.93f, bw * 1.07f)
                        .coerceIn(initBw * minScale, initBw * maxScale)
                    val targetH = predBox.height().coerceIn(bh * 0.93f, bh * 1.07f)
                        .coerceIn(initBh * minScale, initBh * maxScale)
                    val candAspect = targetW / max(1f, targetH)
                    if (candAspect in (initAspect * 0.72f)..(initAspect * 1.38f)) {
                        bw = bw * 0.88f + targetW * 0.12f
                        bh = bh * 0.88f + targetH * 0.12f
                    }
                }
            }
        }

        // Guarded dual-template online update directly from GPU texture!
        if (!isSmallTarget && score >= 0.84f && res.peakMargin >= 0.24f && anchorAppSim >= 0.64f) {
            stableHighConfFrames++
            if (stableHighConfFrames >= DYN_UPDATE_STABLE_FRAMES) {
                val scaleRatio = (bw * bh) / max(1f, initBw * initBh)
                if (scaleRatio in 0.50f..2.0f) {
                    val zCrop = max(16f, ceil(sqrt((bw * bh).toDouble())).toFloat() * Z_FACTOR)
                    readGpuPatchNormalized(gpu, cx, cy, zCrop, Z_SIZE, gpuZBuf, gpuZBytes, eraseNormBox, dynArr)
                    synchronized(sessionLock) {
                        dynBuf.clear(); dynBuf.put(dynArr); dynBuf.rewind()
                        hasDynTemplate = true
                    }
                }
                stableHighConfFrames = 0
            }
        } else {
            stableHighConfFrames = 0
        }

        val ms = (System.nanoTime() - t0) * 1e-6f
        return VisualTracker.Result(
            RectF(cx - bw * 0.5f, cy - bh * 0.5f, cx + bw * 0.5f, cy + bh * 0.5f),
            score, ms, res.peakMargin
        )
    }

    private fun readGpuPatchNormalized(
        gpu: GpuFrameCapture, centerX: Float, centerY: Float, cropSize: Float,
        outSize: Int, readBuf: ByteBuffer, bytes: ByteArray, eraseNormBox: RectF?, dst: FloatArray
    ) {
        val invW = 1f / gpu.width
        val invH = 1f / gpu.height
        val half = cropSize * 0.5f
        val u0 = (centerX - half) * invW
        val v0 = (centerY - half) * invH
        val u1 = (centerX + half) * invW
        val v1 = (centerY + half) * invH
        gpu.readRegionRgba(u0, v0, u1, v1, outSize, outSize, readBuf, eraseNormBox)
        readBuf.get(bytes, 0, bytes.size)

        val plane = outSize * outSize
        val inv255 = 1f / 255f
        var p = 0
        for (i in 0 until plane) {
            val r = (bytes[p].toInt() and 0xFF) * inv255
            val g = (bytes[p + 1].toInt() and 0xFF) * inv255
            val b = (bytes[p + 2].toInt() and 0xFF) * inv255
            dst[i] = (r - MEAN_R) / STD_R
            dst[plane + i] = (g - MEAN_G) / STD_G
            dst[2 * plane + i] = (b - MEAN_B) / STD_B
            p += 4
        }
    }

    override fun init(
        rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int,
        initBox: RectF, roi: RectF
    ): Boolean {
        bw = max(8f, initBox.width())
        bh = max(8f, initBox.height())
        initBw = bw
        initBh = bh
        val baseSize = sqrt((bw * bh).toDouble()).toFloat()
        isSmallTarget = baseSize < 64f
        cx = initBox.centerX().coerceIn(roi.left, roi.right)
        cy = initBox.centerY().coerceIn(roi.top, roi.bottom)

        val zFac = if (isSmallTarget) 1.6f else Z_FACTOR
        val cropSize = max(14f, ceil(baseSize) * zFac)
        cropRgbBilinear(rgba, rowStride, pixelStride, roi, null, cx, cy, cropSize, Z_SIZE, anchorArr)
        synchronized(sessionLock) {
            anchorBuf.clear(); anchorBuf.put(anchorArr); anchorBuf.rewind()
            System.arraycopy(anchorArr, 0, dynArr, 0, anchorArr.size)
            dynBuf.clear(); dynBuf.put(dynArr); dynBuf.rewind()
            hasDynTemplate = false
            stableHighConfFrames = 0
            initialized = true
        }
        return true
    }

    override fun relock(box: RectF) {
        synchronized(sessionLock) {
            cx = box.centerX()
            cy = box.centerY()
            bw = max(8f, box.width())
            bh = max(8f, box.height())
            System.arraycopy(anchorArr, 0, dynArr, 0, anchorArr.size)
            dynBuf.clear(); dynBuf.put(dynArr); dynBuf.rewind()
            hasDynTemplate = false
            stableHighConfFrames = 0
        }
    }

    private fun trackCpuUnused(
        rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int,
        roi: RectF, eraseOverlayBox: RectF?, searchScaleMul: Float, anchorAppSim: Float
    ): VisualTracker.Result? {
        if (!initialized) return null
        val t0 = System.nanoTime()

        val minCrop = if (isSmallTarget) 140f else 32f
        val xFac = if (isSmallTarget) 4.8f else X_FACTOR
        val cropSize = max(minCrop, ceil(sqrt((bw * bh).toDouble())).toFloat() * xFac * searchScaleMul)
        cropRgbBilinear(rgba, rowStride, pixelStride, roi, eraseOverlayBox, cx, cy, cropSize, X_SIZE, searchArr)

        var best: VisualTracker.Result?
        synchronized(sessionLock) {
            searchBuf.clear(); searchBuf.put(searchArr); searchBuf.rewind()
            val primaryTpl = if (hasDynTemplate) dynBuf else anchorBuf
            val primaryRes = runInferenceLocked(primaryTpl, searchBuf, cx, cy, cropSize, roi, useHanning = true)
                ?: return null
            best = primaryRes

            // Cross-verify against immutable anchor if dynamic template confidence dips
            if (hasDynTemplate && primaryRes.score < 0.62f) {
                val anchorRes = runInferenceLocked(anchorBuf, searchBuf, cx, cy, cropSize, roi, useHanning = true)
                if (anchorRes != null && anchorRes.score > primaryRes.score + 0.04f) {
                    best = anchorRes
                    System.arraycopy(anchorArr, 0, dynArr, 0, anchorArr.size)
                    dynBuf.clear(); dynBuf.put(dynArr); dynBuf.rewind()
                    hasDynTemplate = false
                    stableHighConfFrames = 0
                }
            }
        }

        val res = best ?: return null
        val score = res.score
        val predBox = res.box

        if (score >= 0.30f) {
            val jumpDist = hypot((predBox.centerX() - cx).toDouble(), (predBox.centerY() - cy).toDouble()).toFloat()
            val maxJump = if (isSmallTarget) max(110f, max(bw, bh) * 2.5f) else (max(bw, bh) * 0.85f + 24f)
            if (jumpDist <= maxJump || score >= 0.78f) {
                cx = predBox.centerX()
                cy = predBox.centerY()
                if (score >= 0.52f) {
                    val initAspect = initBw / max(1f, initBh)
                    val minScale = if (isSmallTarget) 0.75f else 0.45f
                    val maxScale = if (isSmallTarget) 1.35f else 2.1f
                    val targetW = predBox.width().coerceIn(bw * 0.93f, bw * 1.07f)
                        .coerceIn(initBw * minScale, initBw * maxScale)
                    val targetH = predBox.height().coerceIn(bh * 0.93f, bh * 1.07f)
                        .coerceIn(initBh * minScale, initBh * maxScale)
                    val candAspect = targetW / max(1f, targetH)
                    if (candAspect in (initAspect * 0.72f)..(initAspect * 1.38f)) {
                        bw = bw * 0.88f + targetW * 0.12f
                        bh = bh * 0.88f + targetH * 0.12f
                    }
                }
            }
        }

        // Guarded dual-template online update (4 strict guards -> adapts to rotation/lighting without drifting!)
        if (!isSmallTarget && score >= 0.84f && res.peakMargin >= 0.24f && anchorAppSim >= 0.64f) {
            stableHighConfFrames++
            if (stableHighConfFrames >= DYN_UPDATE_STABLE_FRAMES) {
                val scaleRatio = (bw * bh) / max(1f, initBw * initBh)
                if (scaleRatio in 0.50f..2.0f) {
                    val zCrop = max(16f, ceil(sqrt((bw * bh).toDouble())).toFloat() * Z_FACTOR)
                    cropRgbBilinear(rgba, rowStride, pixelStride, roi, eraseOverlayBox, cx, cy, zCrop, Z_SIZE, dynArr)
                    synchronized(sessionLock) {
                        dynBuf.clear(); dynBuf.put(dynArr); dynBuf.rewind()
                        hasDynTemplate = true
                    }
                }
                stableHighConfFrames = 0
            }
        } else {
            stableHighConfFrames = 0
        }

        val ms = (System.nanoTime() - t0) * 1e-6f
        return VisualTracker.Result(
            RectF(cx - bw * 0.5f, cy - bh * 0.5f, cx + bw * 0.5f, cy + bh * 0.5f),
            score, ms, res.peakMargin
        )
    }

    override fun probeAt(
        rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int,
        probeCx: Float, probeCy: Float, probeW: Float, probeH: Float, roi: RectF
    ): VisualTracker.Result? {
        if (!initialized) return null
        val t0 = System.nanoTime()
        val refW = if (probeW > 8f) probeW else initBw
        val refH = if (probeH > 8f) probeH else initBh
        val cropSize = max(56f, ceil(sqrt((refW * refH).toDouble())).toFloat() * X_FACTOR)
        cropRgbBilinear(rgba, rowStride, pixelStride, roi, null, probeCx, probeCy, cropSize, X_SIZE, probeSearchArr)
        val res = synchronized(sessionLock) {
            probeSearchBuf.clear(); probeSearchBuf.put(probeSearchArr); probeSearchBuf.rewind()
            runInferenceLocked(anchorBuf, probeSearchBuf, probeCx, probeCy, cropSize, roi, useHanning = false)
        } ?: return null
        val ms = (System.nanoTime() - t0) * 1e-6f
        return VisualTracker.Result(res.box, res.score, ms, res.peakMargin)
    }

    private fun runInferenceLocked(
        tplBuf: FloatBuffer, xBuf: FloatBuffer, searchCx: Float, searchCy: Float,
        cropSize: Float, roi: RectF, useHanning: Boolean
    ): VisualTracker.Result? {
        return runCatching {
            tplBuf.rewind()
            xBuf.rewind()
            OnnxTensor.createTensor(env, tplBuf, longArrayOf(1, 3, Z_SIZE.toLong(), Z_SIZE.toLong())).use { zT ->
                OnnxTensor.createTensor(env, xBuf, longArrayOf(1, 3, X_SIZE.toLong(), X_SIZE.toLong())).use { xT ->
                    session.run(mapOf("template" to zT, "search" to xT)).use { res ->
                        // Zero-GC direct FloatBuffer reads (no nested Java arrays!)
                        (res[0] as OnnxTensor).floatBuffer.get(out1Arr)
                        (res[1] as OnnxTensor).floatBuffer.get(out2Arr)
                        (res[2] as OnnxTensor).floatBuffer.get(out3Arr)

                        var bestW = -1e9f
                        var bestIdx = 136
                        var rawScore = 0f
                        for (i in 0 until GRID_N) {
                            val sc = out1Arr[i]
                            val wsc = if (useHanning) sc * hanning[i] else sc
                            if (wsc > bestW) {
                                bestW = wsc
                                rawScore = sc
                                bestIdx = i
                            }
                        }

                        val bestX = bestIdx % GRID
                        val bestY = bestIdx / GRID
                        var secondPeak = 0f
                        for (y in 0 until GRID) {
                            for (x in 0 until GRID) {
                                if (abs(x - bestX) >= 3 || abs(y - bestY) >= 3) {
                                    val sc = out1Arr[y * GRID + x]
                                    if (sc > secondPeak) secondPeak = sc
                                }
                            }
                        }
                        val peakMargin = rawScore - secondPeak
                        val effectiveScore = when {
                            !useHanning && peakMargin < 0.14f -> rawScore * 0.65f
                            useHanning && peakMargin < 0.08f && rawScore < 0.72f -> rawScore * 0.78f
                            else -> rawScore
                        }

                        val offX = out3Arr[bestIdx]
                        val offY = out3Arr[GRID_N + bestIdx]
                        val sizeW = out2Arr[bestIdx]
                        val sizeH = out2Arr[GRID_N + bestIdx]

                        val predCx = (bestX + offX) / GRID
                        val predCy = (bestY + offY) / GRID

                        val newW = (sizeW * cropSize).coerceIn(10f, roi.width() * 0.92f)
                        val newH = (sizeH * cropSize).coerceIn(10f, roi.height() * 0.92f)
                        val newCx = (searchCx + (predCx - 0.5f) * cropSize)
                            .coerceIn(roi.left + newW * 0.2f, roi.right - newW * 0.2f)
                        val newCy = (searchCy + (predCy - 0.5f) * cropSize)
                            .coerceIn(roi.top + newH * 0.2f, roi.bottom - newH * 0.2f)

                        VisualTracker.Result(
                            RectF(newCx - newW * 0.5f, newCy - newH * 0.5f, newCx + newW * 0.5f, newCy + newH * 0.5f),
                            effectiveScore, 0f, peakMargin
                        )
                    }
                }
            }
        }.getOrNull()
    }

    private fun cropRgbBilinear(
        rgba: ByteBuffer, rowStride: Int, pixelStride: Int, roi: RectF, eraseBox: RectF?,
        centerX: Float, centerY: Float, cropSize: Float, outSize: Int, dst: FloatArray
    ) {
        val x0 = centerX - cropSize * 0.5f
        val y0 = centerY - cropSize * 0.5f
        val step = cropSize / outSize
        val plane = outSize * outSize
        val minX = roi.left.toInt()
        val maxX = max(minX, roi.right.toInt() - 1)
        val minY = roi.top.toInt()
        val maxY = max(minY, roi.bottom.toInt() - 1)
        val inv255 = 1f / 255f

        val hasErase = eraseBox != null && !eraseBox.isEmpty
        val eL = eraseBox?.left ?: 0f
        val eT = eraseBox?.top ?: 0f
        val eR = eraseBox?.right ?: 0f
        val eB = eraseBox?.bottom ?: 0f
        val eBand = 8f

        // Compute horizontal byte span once per crop and bulk-copy rows into ByteArray (2-3x faster on ART!)
        val spanStartX = (x0.toInt() - 10).coerceIn(minX, maxX)
        val spanEndX = ((x0 + cropSize).toInt() + 11).coerceIn(spanStartX, maxX)
        val spanBytes = (spanEndX - spanStartX + 1) * pixelStride
        if (row0Buf.size < spanBytes) {
            row0Buf = ByteArray(spanBytes)
            row1Buf = ByteArray(spanBytes)
        }
        val dup = rgba.duplicate()
        var cachedY0 = -1
        var cachedY1 = -1

        for (oy in 0 until outSize) {
            val fy = (y0 + (oy + 0.5f) * step).coerceIn(minY.toFloat(), maxY.toFloat())
            val iy0 = fy.toInt()
            val iy1 = min(iy0 + 1, maxY)
            val wy = fy - iy0
            val wy0 = 1f - wy
            if (iy0 != cachedY0) {
                dup.position(iy0 * rowStride + spanStartX * pixelStride)
                dup.get(row0Buf, 0, spanBytes)
                cachedY0 = iy0
            }
            if (iy1 != cachedY1) {
                if (iy1 == iy0) {
                    System.arraycopy(row0Buf, 0, row1Buf, 0, spanBytes)
                } else {
                    dup.position(iy1 * rowStride + spanStartX * pixelStride)
                    dup.get(row1Buf, 0, spanBytes)
                }
                cachedY1 = iy1
            }

            val dstRow = oy * outSize
            val nearVertEdge = hasErase && ((abs(fy - eT) <= eBand) || (abs(fy - eB) <= eBand))

            for (ox in 0 until outSize) {
                val fx = (x0 + (ox + 0.5f) * step).coerceIn(minX.toFloat(), maxX.toFloat())
                var ix0 = fx.toInt()
                var ix1 = min(ix0 + 1, maxX)

                if (hasErase && (nearVertEdge || abs(fx - eL) <= eBand || abs(fx - eR) <= eBand)) {
                    val cOff = (ix0 - spanStartX) * pixelStride
                    val cr = row0Buf[cOff].toInt() and 0xFF
                    val cg = row0Buf[cOff + 1].toInt() and 0xFF
                    val cb = row0Buf[cOff + 2].toInt() and 0xFF
                    if (isOverlayBracketColor(cr, cg, cb)) {
                        val shiftX = if (fx < (eL + eR) * 0.5f) 9 else -9
                        ix0 = (ix0 + shiftX).coerceIn(spanStartX, spanEndX)
                        ix1 = min(ix0 + 1, spanEndX)
                    }
                }

                val wx = fx - fx.toInt()
                val wx0 = 1f - wx
                val w00 = wy0 * wx0; val w01 = wy0 * wx
                val w10 = wy * wx0; val w11 = wy * wx

                val o0 = (ix0 - spanStartX) * pixelStride
                val o1 = (ix1 - spanStartX) * pixelStride

                val r = ((row0Buf[o0].toInt() and 0xFF) * w00 +
                    (row0Buf[o1].toInt() and 0xFF) * w01 +
                    (row1Buf[o0].toInt() and 0xFF) * w10 +
                    (row1Buf[o1].toInt() and 0xFF) * w11) * inv255
                val g = ((row0Buf[o0 + 1].toInt() and 0xFF) * w00 +
                    (row0Buf[o1 + 1].toInt() and 0xFF) * w01 +
                    (row1Buf[o0 + 1].toInt() and 0xFF) * w10 +
                    (row1Buf[o1 + 1].toInt() and 0xFF) * w11) * inv255
                val b = ((row0Buf[o0 + 2].toInt() and 0xFF) * w00 +
                    (row0Buf[o1 + 2].toInt() and 0xFF) * w01 +
                    (row1Buf[o0 + 2].toInt() and 0xFF) * w10 +
                    (row1Buf[o1 + 2].toInt() and 0xFF) * w11) * inv255

                val idx = dstRow + ox
                dst[idx] = (r - MEAN_R) / STD_R
                dst[plane + idx] = (g - MEAN_G) / STD_G
                dst[2 * plane + idx] = (b - MEAN_B) / STD_B
            }
        }
    }

    override fun close() {
        synchronized(sessionLock) {
            runCatching { session.close() }
        }
    }
}
