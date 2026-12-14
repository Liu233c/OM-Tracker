package com.liu233.omtracker

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.RectF
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-CNN FEAR-XS tracker (FBNet-C + Siamese Cross-Correlation, ECCV 2022):
 * - 100% NNAPI-FP16 friendly static CNN graph -> runs directly on NPU/GPU!
 * - Rectangular aspect-preserving GPU Dual-PBO crop + ARM64 NEON zero-copy normalization
 * - Top-3 multi-peak kinematic gating + guarded dual-template online update
 * - Thread-safe probeAt() for async ReDetectWorker
 */
class FearTracker(ctx: Context, useNpu: Boolean = true) : VisualTracker {
    companion object {
        private const val Z_SIZE = 128
        private const val X_SIZE = 256
        private const val GRID = 16
        private const val GRID_N = GRID * GRID
        private const val STRIDE = 16
        private const val TEMPLATE_OFFSET = 0.20f
        private const val SEARCH_CONTEXT = 2.0f
        private const val PENALTY_K = 0.062f
        private const val WINDOW_INFLUENCE = 0.38f
        private const val MEAN_R = 0.485f
        private const val MEAN_G = 0.456f
        private const val MEAN_B = 0.406f
        private const val STD_R = 0.229f
        private const val STD_G = 0.224f
        private const val STD_B = 0.225f
        private const val DYN_UPDATE_STABLE_FRAMES = 25
    }

    private val env = OrtEnvironment.getEnvironment()
    private val ncnnVulkan: NcnnVulkanRunner?
    private val session: OrtSession?
    private val sessionLock = Any()

    private val hanning = FloatArray(GRID_N)
    private val gridX = FloatArray(GRID_N)
    private val gridY = FloatArray(GRID_N)

    // Pre-allocated Direct FloatBuffers (zero per-frame GC)
    private val anchorBuf = VitTrackTracker.allocDirectFloat(3 * Z_SIZE * Z_SIZE)
    private val dynBuf = VitTrackTracker.allocDirectFloat(3 * Z_SIZE * Z_SIZE)
    private val searchBuf = VitTrackTracker.allocDirectFloat(3 * X_SIZE * X_SIZE)
    private val probeSearchBuf = VitTrackTracker.allocDirectFloat(3 * X_SIZE * X_SIZE)

    private val anchorArr = FloatArray(3 * Z_SIZE * Z_SIZE)
    private val dynArr = FloatArray(3 * Z_SIZE * Z_SIZE)
    private val searchArr = FloatArray(3 * X_SIZE * X_SIZE)
    private val probeSearchArr = FloatArray(3 * X_SIZE * X_SIZE)

    // Output & multi-peak scratch buffers
    private val bboxArr = FloatArray(4 * GRID_N)
    private val clsArr = FloatArray(GRID_N)
    private val sigGrid = FloatArray(GRID_N)
    private val pScoreGrid = FloatArray(GRID_N)
    private val x1Grid = FloatArray(GRID_N)
    private val y1Grid = FloatArray(GRID_N)
    private val x2Grid = FloatArray(GRID_N)
    private val y2Grid = FloatArray(GRID_N)
    private val topIdx = IntArray(3)

    private val gpuZBuf: ByteBuffer = ByteBuffer.allocateDirect(Z_SIZE * Z_SIZE * 4)
    private val gpuXBuf: ByteBuffer = ByteBuffer.allocateDirect(X_SIZE * X_SIZE * 4)
    private val gpuZBytes = ByteArray(Z_SIZE * Z_SIZE * 4)
    private val gpuXBytes = ByteArray(X_SIZE * X_SIZE * 4)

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
    override val name: String = "FEAR-XS"

    init {
        val vk = if (useNpu) {
            NcnnVulkanRunner.tryLoadVulkan(ctx, "fear_xs.ncnn.param", "fear_xs.ncnn.bin", threads = 3)
        } else null
        if (vk != null) {
            ncnnVulkan = vk
            session = null
            backendTag = "VK"
        } else {
            ncnnVulkan = null
            val (s, tag) = OrtBackendHelper.createSession(ctx, "fear_xs.onnx", useNpu, isCnnModel = true)
            session = s
            backendTag = tag
        }

        // np.hanning(16): 0.5 - 0.5 * cos(2*pi*i / 15)
        val h1d = FloatArray(GRID) { i ->
            (0.5 - 0.5 * cos(2.0 * PI * i / (GRID - 1))).toFloat()
        }
        val half = GRID / 2
        for (y in 0 until GRID) {
            for (x in 0 until GRID) {
                val idx = y * GRID + x
                hanning[idx] = h1d[y] * h1d[x]
                gridX[idx] = ((x - half) * STRIDE + X_SIZE / 2).toFloat()
                gridY[idx] = ((y - half) * STRIDE + X_SIZE / 2).toFloat()
            }
        }
    }

    override fun initFromGpu(gpu: GpuFrameCapture, initBox: RectF, roi: RectF): Boolean {
        gpu.resetPbo()
        bw = max(8f, initBox.width())
        bh = max(8f, initBox.height())
        initBw = bw
        initBh = bh
        isSmallTarget = sqrt((bw * bh).toDouble()).toFloat() < 64f
        cx = initBox.centerX().coerceIn(roi.left, roi.right)
        cy = initBox.centerY().coerceIn(roi.top, roi.bottom)

        val tplW = max(14f, bw * (1f + 2f * TEMPLATE_OFFSET))
        val tplH = max(14f, bh * (1f + 2f * TEMPLATE_OFFSET))
        synchronized(sessionLock) {
            readGpuRectNormalizedToBuf(gpu, cx, cy, tplW, tplH, Z_SIZE, gpuZBuf, gpuZBytes, null, 14f, anchorBuf, anchorArr)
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

        val ctxMul = (1f + 2f * SEARCH_CONTEXT) * searchScaleMul
        val minCrop = if (isSmallTarget) 120f else 36f
        val reqW = max(minCrop, bw * ctxMul)
        val reqH = max(minCrop, bh * ctxMul)
        val predCx = (cx + predDx).coerceIn(roi.left, roi.right)
        val predCy = (cy + predDy).coerceIn(roi.top, roi.bottom)

        var usedCx = predCx
        var usedCy = predCy
        var usedW = reqW
        var usedH = reqH
        var best: VisualTracker.Result? = null

        synchronized(sessionLock) {
            gpu.readTrackingPatchPboRect(
                predCx, predCy, reqW, reqH, X_SIZE,
                eraseNormBox, eraseBandPx, allowPboPipeline, gpuXBuf
            ) { rgbaBuf, metaCx, metaCy, metaW, metaH ->
                usedCx = metaCx
                usedCy = metaCy
                usedW = metaW
                usedH = metaH
                NativePreproc.convertRgbaToNchwNorm(rgbaBuf, searchBuf, X_SIZE * X_SIZE, gpuXBytes, searchArr)
            }
            val primaryTpl = if (hasDynTemplate) dynBuf else anchorBuf
            val primaryRes = runInferenceLocked(
                primaryTpl, searchBuf, usedCx, usedCy, usedW, usedH, bw, bh, roi,
                useHanning = true, expectedCx = predCx, expectedCy = predCy
            ) ?: return null
            best = primaryRes

            if (hasDynTemplate && primaryRes.score < 0.62f) {
                val anchorRes = runInferenceLocked(
                    anchorBuf, searchBuf, usedCx, usedCy, usedW, usedH, bw, bh, roi,
                    useHanning = true, expectedCx = predCx, expectedCy = predCy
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

        if (score >= 0.30f) {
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

        // Guarded dual-template online update:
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
            score >= 0.84f && res.peakMargin >= 0.22f && anchorAppSim >= 0.64f
        ) {
            stableHighConfFrames++
            if (stableHighConfFrames >= DYN_UPDATE_STABLE_FRAMES) {
                val scaleRatio = (bw * bh) / max(1f, initBw * initBh)
                if (scaleRatio in 0.50f..2.0f) {
                    val tplW = max(16f, bw * (1f + 2f * TEMPLATE_OFFSET))
                    val tplH = max(16f, bh * (1f + 2f * TEMPLATE_OFFSET))
                    synchronized(sessionLock) {
                        readGpuRectNormalizedToBuf(gpu, cx, cy, tplW, tplH, Z_SIZE, gpuZBuf, gpuZBytes, eraseNormBox, eraseBandPx, dynBuf, dynArr)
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
        val ctxMul = 1f + 2f * SEARCH_CONTEXT
        val cropW = max(48f, refW * ctxMul)
        val cropH = max(48f, refH * ctxMul)
        cropRectRgbBilinear(rgba, rowStride, pixelStride, roi, probeCx, probeCy, cropW, cropH, X_SIZE, probeSearchArr)
        val res = synchronized(sessionLock) {
            probeSearchBuf.clear(); probeSearchBuf.put(probeSearchArr); probeSearchBuf.rewind()
            runInferenceLocked(
                anchorBuf, probeSearchBuf, probeCx, probeCy, cropW, cropH, refW, refH, roi,
                useHanning = false, expectedCx = probeCx, expectedCy = probeCy
            )
        } ?: return null
        val ms = (System.nanoTime() - t0) * 1e-6f
        return VisualTracker.Result(res.box, res.score, ms, res.peakMargin)
    }

    private fun runInferenceLocked(
        tplBuf: FloatBuffer, xBuf: FloatBuffer,
        searchCx: Float, searchCy: Float, cropW: Float, cropH: Float,
        refBw: Float, refBh: Float, roi: RectF,
        useHanning: Boolean, expectedCx: Float, expectedCy: Float
    ): VisualTracker.Result? {
        return runCatching {
            tplBuf.rewind()
            xBuf.rewind()
            val vk = ncnnVulkan
            if (vk != null) {
                if (!vk.runFear(tplBuf, xBuf, bboxArr, clsArr)) return@runCatching null
            } else {
                val s = session ?: return@runCatching null
                OnnxTensor.createTensor(env, tplBuf, longArrayOf(1, 3, Z_SIZE.toLong(), Z_SIZE.toLong())).use { zT ->
                    OnnxTensor.createTensor(env, xBuf, longArrayOf(1, 3, X_SIZE.toLong(), X_SIZE.toLong())).use { xT ->
                        s.run(mapOf("template" to zT, "search" to xT)).use { res ->
                            (res[0] as OnnxTensor).floatBuffer.get(bboxArr)
                            (res[1] as OnnxTensor).floatBuffer.get(clsArr)
                        }
                    }
                }
            }

            val wScale = cropW / X_SIZE
                        val hScale = cropH / X_SIZE
                        val prevW256 = max(4f, refBw / wScale)
                        val prevH256 = max(4f, refBh / hScale)
                        val prevSq = squaredSize(prevW256, prevH256)
                        val prevAspect = prevW256 / max(1f, prevH256)

                        for (idx in 0 until GRID_N) {
                            val sc = (1.0 / (1.0 + exp(-clsArr[idx].toDouble()))).toFloat()
                            sigGrid[idx] = sc

                            val lx1 = gridX[idx] - bboxArr[idx]
                            val ly1 = gridY[idx] - bboxArr[GRID_N + idx]
                            val lx2 = gridX[idx] + bboxArr[2 * GRID_N + idx]
                            val ly2 = gridY[idx] + bboxArr[3 * GRID_N + idx]
                            x1Grid[idx] = lx1
                            y1Grid[idx] = ly1
                            x2Grid[idx] = lx2
                            y2Grid[idx] = ly2

                            val pw = max(2f, lx2 - lx1)
                            val ph = max(2f, ly2 - ly1)
                            val sC = limitRatio(squaredSize(pw, ph) / prevSq)
                            val rC = limitRatio(prevAspect / (pw / ph))
                            val penalty = exp((-(rC * sC - 1f) * PENALTY_K).toDouble()).toFloat()
                            pScoreGrid[idx] = if (useHanning) {
                                penalty * sc * (1f - WINDOW_INFLUENCE) + hanning[idx] * WINDOW_INFLUENCE
                            } else {
                                sc * (0.75f + 0.25f * penalty)
                            }
                        }

                        // Top-3 non-overlapping local peaks (Chebyshev dist >= 3)
                        var peakCount = 0
                        for (k in 0 until 3) {
                            var bestP = -1e9f
                            var bestI = -1
                            for (idx in 0 until GRID_N) {
                                val gx = idx % GRID
                                val gy = idx / GRID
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
                                if (pScoreGrid[idx] > bestP) {
                                    bestP = pScoreGrid[idx]
                                    bestI = idx
                                }
                            }
                            if (bestI >= 0) topIdx[peakCount++] = bestI else break
                        }

                        var chosenIdx = if (peakCount > 0) topIdx[0] else 136
                        val primaryScore = sigGrid[chosenIdx]
                        val secondPeak = if (peakCount >= 2) sigGrid[topIdx[1]] else 0f
                        val peakMargin = primaryScore - secondPeak

                        val cropLeft = searchCx - cropW * 0.5f
                        val cropTop = searchCy - cropH * 0.5f

                        // Multi-peak kinematic arbitration when a distractor rivals primary peak
                        if (useHanning && peakCount >= 2 && peakMargin < 0.16f && secondPeak >= 0.30f) {
                            val sigma = max(48f, max(refBw, refBh) * 0.90f)
                            val inv2Sig2 = 0.5f / (sigma * sigma)
                            var bestArb = -1e9f
                            for (p in 0 until peakCount) {
                                val idx = topIdx[p]
                                val candCx = cropLeft + (x1Grid[idx] + x2Grid[idx]) * 0.5f * wScale
                                val candCy = cropTop + (y1Grid[idx] + y2Grid[idx]) * 0.5f * hScale
                                val dx = candCx - expectedCx
                                val dy = candCy - expectedCy
                                val kin = exp((-(dx * dx + dy * dy) * inv2Sig2).toDouble()).toFloat()
                                val arb = sigGrid[idx] * 0.72f + kin * 0.28f
                                if (arb > bestArb) {
                                    bestArb = arb
                                    chosenIdx = idx
                                }
                            }
                        }

                        val rawScore = sigGrid[chosenIdx]
                        val effScore = when {
                            !useHanning && peakMargin < 0.14f -> rawScore * 0.65f
                            useHanning && peakMargin < 0.08f && rawScore < 0.72f -> rawScore * 0.78f
                            else -> rawScore
                        }

                        val predX1 = cropLeft + x1Grid[chosenIdx] * wScale
                        val predY1 = cropTop + y1Grid[chosenIdx] * hScale
                        val predX2 = cropLeft + x2Grid[chosenIdx] * wScale
                        val predY2 = cropTop + y2Grid[chosenIdx] * hScale

                        val newW = (predX2 - predX1).coerceIn(10f, roi.width() * 0.92f)
                        val newH = (predY2 - predY1).coerceIn(10f, roi.height() * 0.92f)
                        val newCx = ((predX1 + predX2) * 0.5f)
                            .coerceIn(roi.left + newW * 0.2f, roi.right - newW * 0.2f)
                        val newCy = ((predY1 + predY2) * 0.5f)
                            .coerceIn(roi.top + newH * 0.2f, roi.bottom - newH * 0.2f)

                        VisualTracker.Result(
                            RectF(newCx - newW * 0.5f, newCy - newH * 0.5f, newCx + newW * 0.5f, newCy + newH * 0.5f),
                            effScore, 0f, peakMargin
                        )
        }.getOrNull()
    }

    private fun squaredSize(w: Float, h: Float): Float {
        val pad = (w + h) * 0.5f
        return sqrt(((w + pad) * (h + pad)).toDouble()).toFloat().coerceAtLeast(1e-3f)
    }

    private fun limitRatio(r: Float): Float = max(r, 1f / max(1e-6f, r))

    private fun copyFloatBuf(src: FloatBuffer, dst: FloatBuffer) {
        src.rewind()
        dst.clear()
        dst.put(src)
        src.rewind()
        dst.rewind()
    }

    private fun readGpuRectNormalizedToBuf(
        gpu: GpuFrameCapture, centerX: Float, centerY: Float, cropW: Float, cropH: Float,
        outSize: Int, readBuf: ByteBuffer, fallbackBytes: ByteArray,
        eraseNormBox: RectF?, eraseBandPx: Float, dstBuf: FloatBuffer, fallbackArr: FloatArray
    ) {
        val invW = 1f / gpu.width
        val invH = 1f / gpu.height
        val u0 = (centerX - cropW * 0.5f) * invW
        val v0 = (centerY - cropH * 0.5f) * invH
        val u1 = (centerX + cropW * 0.5f) * invW
        val v1 = (centerY + cropH * 0.5f) * invH
        gpu.readRegionRgba(u0, v0, u1, v1, outSize, outSize, readBuf, eraseNormBox, eraseBandPx)
        NativePreproc.convertRgbaToNchwNorm(readBuf, dstBuf, outSize * outSize, fallbackBytes, fallbackArr)
    }

    private fun cropRectRgbBilinear(
        rgba: ByteBuffer, rowStride: Int, pixelStride: Int, roi: RectF,
        centerX: Float, centerY: Float, cropW: Float, cropH: Float, outSize: Int, dst: FloatArray
    ) {
        val x0 = centerX - cropW * 0.5f
        val y0 = centerY - cropH * 0.5f
        val stepX = cropW / outSize
        val stepY = cropH / outSize
        val plane = outSize * outSize
        val minX = roi.left.toInt()
        val maxX = max(minX, roi.right.toInt() - 1)
        val minY = roi.top.toInt()
        val maxY = max(minY, roi.bottom.toInt() - 1)
        val inv255 = 1f / 255f

        val spanStartX = (x0.toInt() - 2).coerceIn(minX, maxX)
        val spanEndX = ((x0 + cropW).toInt() + 3).coerceIn(spanStartX, maxX)
        val spanBytes = (spanEndX - spanStartX + 1) * pixelStride
        if (row0Buf.size < spanBytes) {
            row0Buf = ByteArray(spanBytes)
            row1Buf = ByteArray(spanBytes)
        }
        val dup = rgba.duplicate()
        var cachedY0 = -1
        var cachedY1 = -1

        for (oy in 0 until outSize) {
            val fy = (y0 + (oy + 0.5f) * stepY).coerceIn(minY.toFloat(), maxY.toFloat())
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
            for (ox in 0 until outSize) {
                val fx = (x0 + (ox + 0.5f) * stepX).coerceIn(minX.toFloat(), maxX.toFloat())
                val ix0 = fx.toInt()
                val ix1 = min(ix0 + 1, maxX)
                val wx = fx - ix0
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
