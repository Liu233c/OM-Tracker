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
import kotlin.math.exp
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
    private val ncnnVulkan: NcnnVulkanRunner?
    private val session: OrtSession?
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

    // Reusable output read buffers & Top-3 multi-peak buffers (zero GC)
    private val out1Arr = FloatArray(GRID_N)
    private val out2Arr = FloatArray(2 * GRID_N)
    private val out3Arr = FloatArray(2 * GRID_N)
    private val topIdx = IntArray(3)
    private val topRaw = FloatArray(3)
    private val topWeighted = FloatArray(3)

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
        val vk = if (useNpu) {
            NcnnVulkanRunner.tryLoadVulkan(ctx, "vittrack.ncnn.param", "vittrack.ncnn.bin", threads = 3)
        } else null
        if (vk != null) {
            ncnnVulkan = vk
            session = null
            backendTag = "VK"
        } else {
            ncnnVulkan = null
            val (s, tag) = OrtBackendHelper.createSession(ctx, "vittrack.onnx", useNpu)
            session = s
            backendTag = tag
        }
        val h1d = FloatArray(GRID) { i ->
            (0.5 - 0.5 * cos(2.0 * PI * (i + 1) / (GRID + 1))).toFloat()
        }
        for (y in 0 until GRID) {
            for (x in 0 until GRID) hanning[y * GRID + x] = h1d[y] * h1d[x]
        }
    }

    override fun initFromGpu(gpu: GpuFrameCapture, initBox: RectF, roi: RectF): Boolean {
        gpu.resetPbo()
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
        synchronized(sessionLock) {
            readGpuPatchNormalizedToBuf(gpu, cx, cy, cropSize, Z_SIZE, gpuZBuf, gpuZBytes, null, 14f, anchorBuf, anchorArr)
            copyFloatBuf(anchorBuf, dynBuf)
            hasDynTemplate = false
            stableHighConfFrames = 0
            initialized = true
        }
        return true
    }

    override fun trackFromGpu(
        gpu: GpuFrameCapture, roi: RectF, eraseNormBox: RectF?, eraseBandPx: Float,
        searchScaleMul: Float, anchorAppSim: Float,
        predDx: Float, predDy: Float, allowPboPipeline: Boolean
    ): VisualTracker.Result? {
        if (!initialized) return null
        val t0 = System.nanoTime()

        val minCrop = if (isSmallTarget) 140f * min(1f, searchScaleMul) else 32f
        val xFac = if (isSmallTarget) 4.8f else X_FACTOR
        val reqCropSize = max(minCrop, ceil(sqrt((bw * bh).toDouble())).toFloat() * xFac * searchScaleMul)
        val predCx = (cx + predDx).coerceIn(roi.left, roi.right)
        val predCy = (cy + predDy).coerceIn(roi.top, roi.bottom)

        var usedCx = predCx
        var usedCy = predCy
        var usedCrop = reqCropSize
        var best: VisualTracker.Result? = null

        synchronized(sessionLock) {
            gpu.readTrackingPatchPbo(
                predCx, predCy, reqCropSize, X_SIZE,
                eraseNormBox, eraseBandPx, allowPboPipeline, gpuXBuf
            ) { rgbaBuf, metaCx, metaCy, metaCrop ->
                usedCx = metaCx
                usedCy = metaCy
                usedCrop = metaCrop
                NativePreproc.convertRgbaToNchwNorm(rgbaBuf, searchBuf, X_SIZE * X_SIZE, gpuXBytes, searchArr)
            }
            val primaryTpl = if (hasDynTemplate) dynBuf else anchorBuf
            val primaryRes = runInferenceLocked(
                primaryTpl, searchBuf, usedCx, usedCy, usedCrop, roi,
                useHanning = true, expectedCx = predCx, expectedCy = predCy, refBw = bw, refBh = bh
            ) ?: return null
            best = primaryRes

            if (hasDynTemplate && primaryRes.score < 0.62f) {
                val anchorRes = runInferenceLocked(
                    anchorBuf, searchBuf, usedCx, usedCy, usedCrop, roi,
                    useHanning = true, expectedCx = predCx, expectedCy = predCy, refBw = bw, refBh = bh
                )
                if (anchorRes != null && anchorRes.score > primaryRes.score + 0.04f) {
                    best = anchorRes
                    copyFloatBuf(anchorBuf, dynBuf)
                    hasDynTemplate = false
                    stableHighConfFrames = 0
                }
            }
        }

        val res = best ?: return null
        val score = res.score
        val predBox = res.box

        // Return the measured center even for weak candidates. LocalSearch
        // checks it against the current frame before it can enter the history.
        if (score in .24f..<.34f) {
            stableHighConfFrames = 0
            val x = predBox.centerX()
            val y = predBox.centerY()
            return VisualTracker.Result(RectF(x-bw/2, y-bh/2, x+bw/2, y+bh/2),
                score, (System.nanoTime() - t0) * 1e-6f, res.peakMargin)
        }
        if (score >= .34f) {
            val jumpDist = hypot((predBox.centerX() - predCx).toDouble(), (predBox.centerY() - predCy).toDouble()).toFloat()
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

        // Guarded dual-template online update directly from GPU texture + NEON:
        // Require target strictly inside safe interior (not edge-clipped) + stable aspect ratio to prevent drift.
        val safeMarginX = roi.width() * 0.04f
        val safeMarginY = roi.height() * 0.04f
        val inSafeInterior = (cx - bw * 0.5f >= roi.left + safeMarginX) &&
            (cx + bw * 0.5f <= roi.right - safeMarginX) &&
            (cy - bh * 0.5f >= roi.top + safeMarginY) &&
            (cy + bh * 0.5f <= roi.bottom - safeMarginY)
        val curAspect = bw / max(1f, bh)
        val initAspect = initBw / max(1f, initBh)
        val aspectDrift = max(curAspect / max(1e-3f, initAspect), initAspect / max(1e-3f, curAspect))
        if (!isSmallTarget && inSafeInterior && aspectDrift <= 1.25f &&
            score >= 0.84f && res.peakMargin >= 0.24f && anchorAppSim >= 0.64f
        ) {
            stableHighConfFrames++
            if (stableHighConfFrames >= DYN_UPDATE_STABLE_FRAMES) {
                val scaleRatio = (bw * bh) / max(1f, initBw * initBh)
                if (scaleRatio in 0.50f..2.0f) {
                    val zCrop = max(16f, ceil(sqrt((bw * bh).toDouble())).toFloat() * Z_FACTOR)
                    synchronized(sessionLock) {
                        readGpuPatchNormalizedToBuf(gpu, cx, cy, zCrop, Z_SIZE, gpuZBuf, gpuZBytes, eraseNormBox, eraseBandPx, dynBuf, dynArr)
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

    private fun copyFloatBuf(src: FloatBuffer, dst: FloatBuffer) {
        src.rewind()
        dst.clear()
        dst.put(src)
        src.rewind()
        dst.rewind()
    }

    private fun readGpuPatchNormalizedToBuf(
        gpu: GpuFrameCapture, centerX: Float, centerY: Float, cropSize: Float,
        outSize: Int, readBuf: ByteBuffer, fallbackBytes: ByteArray,
        eraseNormBox: RectF?, eraseBandPx: Float, dstBuf: FloatBuffer, fallbackArr: FloatArray
    ) {
        val invW = 1f / gpu.width
        val invH = 1f / gpu.height
        val half = cropSize * 0.5f
        val u0 = (centerX - half) * invW
        val v0 = (centerY - half) * invH
        val u1 = (centerX + half) * invW
        val v1 = (centerY + half) * invH
        gpu.readRegionRgba(u0, v0, u1, v1, outSize, outSize, readBuf, eraseNormBox, eraseBandPx)
        NativePreproc.convertRgbaToNchwNorm(readBuf, dstBuf, outSize * outSize, fallbackBytes, fallbackArr)
    }

    override fun relock(box: RectF) {
        synchronized(sessionLock) {
            cx = box.centerX()
            cy = box.centerY()
            bw = max(8f, box.width())
            bh = max(8f, box.height())
            copyFloatBuf(anchorBuf, dynBuf)
            hasDynTemplate = false
            stableHighConfFrames = 0
        }
    }

    override fun softAdjust(box: RectF) {
        cx = box.centerX()
        cy = box.centerY()
        bw = max(8f, box.width())
        bh = max(8f, box.height())
    }

    override fun probeAt(
        rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int,
        probeCx: Float, probeCy: Float, probeW: Float, probeH: Float, roi: RectF
    ): VisualTracker.Result? {
        if (!initialized) return null
        val t0 = System.nanoTime()
        val refW = if (probeW > 8f) probeW else initBw
        val refH = if (probeH > 8f) probeH else initBh
        // Match zFac/xFac ratio (1.6 -> 3.2 for small targets, 2.0 -> 4.0 for normal targets)
        val xFac = if (isSmallTarget) 3.2f else X_FACTOR
        val minCrop = if (isSmallTarget) 44f else 56f
        val cropSize = max(minCrop, ceil(sqrt((refW * refH).toDouble())).toFloat() * xFac)
        cropRgbBilinear(rgba, rowStride, pixelStride, roi, null, probeCx, probeCy, cropSize, X_SIZE, probeSearchArr)
        val res = synchronized(sessionLock) {
            probeSearchBuf.clear(); probeSearchBuf.put(probeSearchArr); probeSearchBuf.rewind()
            runInferenceLocked(
                anchorBuf, probeSearchBuf, probeCx, probeCy, cropSize, roi,
                useHanning = false, expectedCx = probeCx, expectedCy = probeCy, refBw = refW, refBh = refH
            )
        } ?: return null
        val ms = (System.nanoTime() - t0) * 1e-6f
        return VisualTracker.Result(res.box, res.score, ms, res.peakMargin)
    }

    private fun runInferenceLocked(
        tplBuf: FloatBuffer, xBuf: FloatBuffer, searchCx: Float, searchCy: Float,
        cropSize: Float, roi: RectF, useHanning: Boolean,
        expectedCx: Float, expectedCy: Float, refBw: Float, refBh: Float
    ): VisualTracker.Result? {
        return runCatching {
            tplBuf.rewind()
            xBuf.rewind()
            val vk = ncnnVulkan
            if (vk != null) {
                if (!vk.runVitTrack(tplBuf, xBuf, out1Arr, out2Arr, out3Arr)) return@runCatching null
            } else {
                val s = session ?: return@runCatching null
                OnnxTensor.createTensor(env, tplBuf, longArrayOf(1, 3, Z_SIZE.toLong(), Z_SIZE.toLong())).use { zT ->
                    OnnxTensor.createTensor(env, xBuf, longArrayOf(1, 3, X_SIZE.toLong(), X_SIZE.toLong())).use { xT ->
                        s.run(mapOf("template" to zT, "search" to xT)).use { res ->
                            // Zero-GC direct FloatBuffer reads
                            (res[0] as OnnxTensor).floatBuffer.get(out1Arr)
                            (res[1] as OnnxTensor).floatBuffer.get(out2Arr)
                            (res[2] as OnnxTensor).floatBuffer.get(out3Arr)
                        }
                    }
                }
            }

            // Extract Top-3 non-overlapping local peaks (Chebyshev dist >= 3 cells)
                        var peakCount = 0
                        for (k in 0 until 3) {
                            var bestW = -1e9f
                            var bestI = -1
                            var bestRaw = 0f
                            for (i in 0 until GRID_N) {
                                val gx = i % GRID
                                val gy = i / GRID
                                var suppressed = false
                                for (p in 0 until peakCount) {
                                    val px = topIdx[p] % GRID
                                    val py = topIdx[p] / GRID
                                    if (abs(gx - px) < 3 && abs(gy - py) < 3) {
                                        suppressed = true
                                        break
                                    }
                                }
                                if (suppressed) continue
                                val sc = out1Arr[i]
                                val wsc = if (useHanning) sc * hanning[i] else sc
                                if (wsc > bestW) {
                                    bestW = wsc
                                    bestRaw = sc
                                    bestI = i
                                }
                            }
                            if (bestI >= 0) {
                                topIdx[peakCount] = bestI
                                topRaw[peakCount] = bestRaw
                                topWeighted[peakCount] = bestW
                                peakCount++
                            } else {
                                break
                            }
                        }

                        var chosenIdx = if (peakCount > 0) topIdx[0] else 136
                        var rawScore = if (peakCount > 0) topRaw[0] else 0f
                        val secondPeak = if (peakCount >= 2) topRaw[1] else 0f
                        val peakMargin = rawScore - secondPeak

                        // Multi-peak kinematic gating when a distractor peak rivals the primary peak
                        if (useHanning && peakCount >= 2 && peakMargin < 0.16f && secondPeak >= 0.30f) {
                            val sigma = max(48f, max(refBw, refBh) * 0.90f)
                            val inv2Sig2 = 0.5f / (sigma * sigma)
                            var bestArb = -1e9f
                            for (p in 0 until peakCount) {
                                val idx = topIdx[p]
                                val px = idx % GRID
                                val py = idx / GRID
                                val pcx = (px + out3Arr[idx]) / GRID
                                val pcy = (py + out3Arr[GRID_N + idx]) / GRID
                                val candCx = searchCx + (pcx - 0.5f) * cropSize
                                val candCy = searchCy + (pcy - 0.5f) * cropSize
                                val dx = candCx - expectedCx
                                val dy = candCy - expectedCy
                                val kin = exp((-(dx * dx + dy * dy) * inv2Sig2).toDouble()).toFloat()
                                val arb = topRaw[p] * 0.72f + kin * 0.28f
                                if (arb > bestArb) {
                                    bestArb = arb
                                    chosenIdx = idx
                                    rawScore = topRaw[p]
                                }
                            }
                        }

                        val bestX = chosenIdx % GRID
                        val bestY = chosenIdx / GRID
                        val effectiveScore = when {
                            !useHanning && peakMargin < 0.14f -> rawScore * 0.65f
                            useHanning && peakMargin < 0.08f && rawScore < 0.72f -> rawScore * 0.78f
                            else -> rawScore
                        }

                        val offX = out3Arr[chosenIdx]
                        val offY = out3Arr[GRID_N + chosenIdx]
                        val sizeW = out2Arr[chosenIdx]
                        val sizeH = out2Arr[GRID_N + chosenIdx]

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
            runCatching { ncnnVulkan?.close() }
            runCatching { session?.close() }
        }
    }
}
