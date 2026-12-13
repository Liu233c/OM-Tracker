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
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Zero-GC NanoTrack v3:
 * - Direct FloatBuffer inputs & OnnxTensor.floatBuffer outputs (zero nested array allocations)
 * - In-flight green-bracket self-feedback erasure
 * - Guarded dual-template (immutable anchor + 4-guard online dynamic template)
 * - XNNPACK accelerated + thread-safe probeAt()
 */
class NanoTrackTracker(ctx: Context, useNpu: Boolean = true) : VisualTracker {
    companion object {
        private const val Z_SIZE = 127
        private const val X_SIZE = 255
        private const val SCORE_SIZE = 15
        private const val SCORE_N = SCORE_SIZE * SCORE_SIZE
        private const val STRIDE = 16
        private const val CONTEXT_AMOUNT = 0.5f
        private const val PENALTY_K = 0.148f
        private const val WINDOW_INFLUENCE = 0.455f
        private const val LR = 0.37f
        private const val DYN_UPDATE_STABLE_FRAMES = 25
    }

    private val env = OrtEnvironment.getEnvironment()
    private val backbone: OrtSession
    private val head: OrtSession
    private val sessionLock = Any()

    private val hanning = FloatArray(SCORE_N)
    private val gridX = FloatArray(SCORE_N)
    private val gridY = FloatArray(SCORE_N)

    private val zInBuf = VitTrackTracker.allocDirectFloat(3 * Z_SIZE * Z_SIZE)
    private val xInBuf = VitTrackTracker.allocDirectFloat(3 * X_SIZE * X_SIZE)
    private val probeXInBuf = VitTrackTracker.allocDirectFloat(3 * X_SIZE * X_SIZE)
    private val anchorZBuf = VitTrackTracker.allocDirectFloat(96 * 8 * 8)
    private val dynZBuf = VitTrackTracker.allocDirectFloat(96 * 8 * 8)
    private val xFeatBuf = VitTrackTracker.allocDirectFloat(96 * 16 * 16)

    private val zInArr = FloatArray(3 * Z_SIZE * Z_SIZE)
    private val xInArr = FloatArray(3 * X_SIZE * X_SIZE)
    private val probeXInArr = FloatArray(3 * X_SIZE * X_SIZE)
    private val anchorZArr = FloatArray(96 * 8 * 8)
    private val dynZArr = FloatArray(96 * 8 * 8)
    private val xFeatArr = FloatArray(96 * 16 * 16)

    private val clsArr = FloatArray(2 * SCORE_N)
    private val locArr = FloatArray(4 * SCORE_N)
    private val scoreGrid = FloatArray(SCORE_N)

    private val gpuZBuf: ByteBuffer = ByteBuffer.allocateDirect(Z_SIZE * Z_SIZE * 4)
    private val gpuXBuf: ByteBuffer = ByteBuffer.allocateDirect(X_SIZE * X_SIZE * 4)
    private val gpuZBytes = ByteArray(Z_SIZE * Z_SIZE * 4)
    private val gpuXBytes = ByteArray(X_SIZE * X_SIZE * 4)

    private var hasDynFeat = false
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
    override val name: String = "NanoTrack v3"

    init {
        val (b, tag) = OrtBackendHelper.createSession(ctx, "nanotrack_backbone_dyn.onnx", useNpu, isCnnModel = true)
        val (h, _) = OrtBackendHelper.createSession(ctx, "nanotrack_head.onnx", useNpu, isCnnModel = true)
        backbone = b
        head = h
        backendTag = tag

        val h1d = FloatArray(SCORE_SIZE) { i ->
            (0.5 - 0.5 * cos(2.0 * PI * i / (SCORE_SIZE - 1))).toFloat()
        }
        val ori = -(SCORE_SIZE / 2) * STRIDE
        for (y in 0 until SCORE_SIZE) {
            for (x in 0 until SCORE_SIZE) {
                val idx = y * SCORE_SIZE + x
                hanning[idx] = h1d[y] * h1d[x]
                gridX[idx] = (ori + x * STRIDE).toFloat()
                gridY[idx] = (ori + y * STRIDE).toFloat()
            }
        }
    }

    override fun initFromGpu(gpu: GpuFrameCapture, initBox: RectF, roi: RectF): Boolean {
        bw = max(8f, initBox.width())
        bh = max(8f, initBox.height())
        initBw = bw
        initBh = bh
        isSmallTarget = sqrt((bw * bh).toDouble()).toFloat() < 64f
        cx = initBox.centerX().coerceIn(roi.left, roi.right)
        cy = initBox.centerY().coerceIn(roi.top, roi.bottom)

        return synchronized(sessionLock) {
            if (!extractTemplateFromGpuLocked(gpu, null, cx, cy, bw, bh, anchorZArr, anchorZBuf)) {
                false
            } else {
                System.arraycopy(anchorZArr, 0, dynZArr, 0, anchorZArr.size)
                dynZBuf.clear(); dynZBuf.put(dynZArr); dynZBuf.rewind()
                hasDynFeat = false
                stableHighConfFrames = 0
                initialized = true
                true
            }
        }
    }

    private fun extractTemplateFromGpuLocked(
        gpu: GpuFrameCapture, eraseNormBox: RectF?,
        tcx: Float, tcy: Float, tbw: Float, tbh: Float, dstArr: FloatArray, dstBuf: FloatBuffer
    ): Boolean {
        val ctxAmt = if (isSmallTarget) 0.35f else CONTEXT_AMOUNT
        val wz = tbw + ctxAmt * (tbw + tbh)
        val hz = tbh + ctxAmt * (tbw + tbh)
        val sz = max(14f, round(sqrt((wz * hz).toDouble())).toFloat())
        readGpuPatchBgr255(gpu, tcx, tcy, sz, Z_SIZE, gpuZBuf, gpuZBytes, eraseNormBox, zInArr)
        zInBuf.clear(); zInBuf.put(zInArr); zInBuf.rewind()
        return runCatching {
            OnnxTensor.createTensor(env, zInBuf, longArrayOf(1, 3, Z_SIZE.toLong(), Z_SIZE.toLong())).use { t ->
                backbone.run(mapOf("input" to t)).use { res ->
                    (res[0] as OnnxTensor).floatBuffer.get(dstArr)
                    dstBuf.clear(); dstBuf.put(dstArr); dstBuf.rewind()
                    true
                }
            }
        }.getOrDefault(false)
    }

    override fun trackFromGpu(
        gpu: GpuFrameCapture, roi: RectF, eraseNormBox: RectF?, searchScaleMul: Float, anchorAppSim: Float
    ): VisualTracker.Result? {
        if (!initialized) return null
        val t0 = System.nanoTime()

        val wz = bw + CONTEXT_AMOUNT * (bw + bh)
        val hz = bh + CONTEXT_AMOUNT * (bw + bh)
        val sz = max(16f, sqrt((wz * hz).toDouble()).toFloat()) * searchScaleMul
        val sx = max(if (isSmallTarget) 140f else 32f, sz * (X_SIZE.toFloat() / Z_SIZE.toFloat()))
        val effScaleZ = X_SIZE / sx

        readGpuPatchBgr255(gpu, cx, cy, sx, X_SIZE, gpuXBuf, gpuXBytes, eraseNormBox, xInArr)

        var best: VisualTracker.Result?
        synchronized(sessionLock) {
            xInBuf.clear(); xInBuf.put(xInArr); xInBuf.rewind()
            if (!extractSearchFeatLocked(xInBuf)) return null
            val primaryFeat = if (hasDynFeat) dynZBuf else anchorZBuf
            val primaryRes = runHeadLocked(primaryFeat, cx, cy, bw, bh, effScaleZ, roi, useHanning = true)
                ?: return null
            best = primaryRes

            if (hasDynFeat && primaryRes.score < 0.62f) {
                val anchorRes = runHeadLocked(anchorZBuf, cx, cy, bw, bh, effScaleZ, roi, useHanning = true)
                if (anchorRes != null && anchorRes.score > primaryRes.score + 0.04f) {
                    best = anchorRes
                    System.arraycopy(anchorZArr, 0, dynZArr, 0, anchorZArr.size)
                    dynZBuf.clear(); dynZBuf.put(dynZArr); dynZBuf.rewind()
                    hasDynFeat = false
                    stableHighConfFrames = 0
                }
            }
        }

        val res = best ?: return null
        if (res.score >= 0.32f) {
            val jumpDist = hypot((res.box.centerX() - cx).toDouble(), (res.box.centerY() - cy).toDouble()).toFloat()
            val maxJump = if (isSmallTarget) max(110f, max(bw, bh) * 2.5f) else (max(bw, bh) * 0.85f + 24f)
            if (jumpDist <= maxJump || res.score >= 0.78f) {
                cx = res.box.centerX()
                cy = res.box.centerY()
                if (res.score >= 0.52f) {
                    val initAspect = initBw / max(1f, initBh)
                    val minScale = if (isSmallTarget) 0.75f else 0.45f
                    val maxScale = if (isSmallTarget) 1.35f else 2.1f
                    val targetW = res.box.width().coerceIn(bw * 0.93f, bw * 1.07f)
                        .coerceIn(initBw * minScale, initBw * maxScale)
                    val targetH = res.box.height().coerceIn(bh * 0.93f, bh * 1.07f)
                        .coerceIn(initBh * minScale, initBh * maxScale)
                    val candAspect = targetW / max(1f, targetH)
                    if (candAspect in (initAspect * 0.72f)..(initAspect * 1.38f)) {
                        bw = bw * 0.88f + targetW * 0.12f
                        bh = bh * 0.88f + targetH * 0.12f
                    }
                }
            }
        }

        if (!isSmallTarget && res.score >= 0.85f && res.peakMargin >= 0.24f && anchorAppSim >= 0.64f) {
            stableHighConfFrames++
            if (stableHighConfFrames >= DYN_UPDATE_STABLE_FRAMES) {
                val scaleRatio = (bw * bh) / max(1f, initBw * initBh)
                if (scaleRatio in 0.50f..2.0f) {
                    synchronized(sessionLock) {
                        if (extractTemplateFromGpuLocked(gpu, eraseNormBox, cx, cy, bw, bh, dynZArr, dynZBuf)) {
                            hasDynFeat = true
                        }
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
            res.score, ms, res.peakMargin
        )
    }

    private fun readGpuPatchBgr255(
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
        var p = 0
        for (i in 0 until plane) {
            dst[i] = (bytes[p + 2].toInt() and 0xFF).toFloat()
            dst[plane + i] = (bytes[p + 1].toInt() and 0xFF).toFloat()
            dst[2 * plane + i] = (bytes[p].toInt() and 0xFF).toFloat()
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
        isSmallTarget = sqrt((bw * bh).toDouble()).toFloat() < 64f
        cx = initBox.centerX().coerceIn(roi.left, roi.right)
        cy = initBox.centerY().coerceIn(roi.top, roi.bottom)

        val ok = synchronized(sessionLock) {
            if (!extractTemplateFeatLocked(rgba, rowStride, pixelStride, roi, null, cx, cy, bw, bh, anchorZArr, anchorZBuf)) {
                false
            } else {
                System.arraycopy(anchorZArr, 0, dynZArr, 0, anchorZArr.size)
                dynZBuf.clear(); dynZBuf.put(dynZArr); dynZBuf.rewind()
                hasDynFeat = false
                stableHighConfFrames = 0
                initialized = true
                true
            }
        }
        return ok
    }

    override fun relock(box: RectF) {
        synchronized(sessionLock) {
            cx = box.centerX()
            cy = box.centerY()
            bw = max(8f, box.width())
            bh = max(8f, box.height())
            System.arraycopy(anchorZArr, 0, dynZArr, 0, anchorZArr.size)
            dynZBuf.clear(); dynZBuf.put(dynZArr); dynZBuf.rewind()
            hasDynFeat = false
            stableHighConfFrames = 0
        }
    }

    private fun extractTemplateFeatLocked(
        rgba: ByteBuffer, rowStride: Int, pixelStride: Int, roi: RectF, eraseBox: RectF?,
        tcx: Float, tcy: Float, tbw: Float, tbh: Float, dstArr: FloatArray, dstBuf: FloatBuffer
    ): Boolean {
        val ctxAmt = if (isSmallTarget) 0.35f else CONTEXT_AMOUNT
        val wz = tbw + ctxAmt * (tbw + tbh)
        val hz = tbh + ctxAmt * (tbw + tbh)
        val sz = max(14f, round(sqrt((wz * hz).toDouble())).toFloat())
        cropBgr255Bilinear(rgba, rowStride, pixelStride, roi, eraseBox, tcx, tcy, sz, Z_SIZE, zInArr)
        zInBuf.clear(); zInBuf.put(zInArr); zInBuf.rewind()
        return runCatching {
            OnnxTensor.createTensor(env, zInBuf, longArrayOf(1, 3, Z_SIZE.toLong(), Z_SIZE.toLong())).use { t ->
                backbone.run(mapOf("input" to t)).use { res ->
                    (res[0] as OnnxTensor).floatBuffer.get(dstArr)
                    dstBuf.clear(); dstBuf.put(dstArr); dstBuf.rewind()
                    true
                }
            }
        }.getOrDefault(false)
    }

    private fun trackCpuUnused(
        rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int,
        roi: RectF, eraseOverlayBox: RectF?, searchScaleMul: Float, anchorAppSim: Float
    ): VisualTracker.Result? {
        if (!initialized) return null
        val t0 = System.nanoTime()

        val wz = bw + CONTEXT_AMOUNT * (bw + bh)
        val hz = bh + CONTEXT_AMOUNT * (bw + bh)
        val sz = max(16f, sqrt((wz * hz).toDouble()).toFloat()) * searchScaleMul
        val scaleZ = Z_SIZE / sz
        val sx = max(if (isSmallTarget) 140f else 32f, sz * (X_SIZE.toFloat() / Z_SIZE.toFloat()))
        val effScaleZ = X_SIZE / sx

        cropBgr255Bilinear(rgba, rowStride, pixelStride, roi, eraseOverlayBox, cx, cy, sx, X_SIZE, xInArr)

        var best: VisualTracker.Result?
        synchronized(sessionLock) {
            xInBuf.clear(); xInBuf.put(xInArr); xInBuf.rewind()
            if (!extractSearchFeatLocked(xInBuf)) return null
            val primaryFeat = if (hasDynFeat) dynZBuf else anchorZBuf
            val primaryRes = runHeadLocked(primaryFeat, cx, cy, bw, bh, effScaleZ, roi, useHanning = true)
                ?: return null
            best = primaryRes

            if (hasDynFeat && primaryRes.score < 0.62f) {
                val anchorRes = runHeadLocked(anchorZBuf, cx, cy, bw, bh, effScaleZ, roi, useHanning = true)
                if (anchorRes != null && anchorRes.score > primaryRes.score + 0.04f) {
                    best = anchorRes
                    System.arraycopy(anchorZArr, 0, dynZArr, 0, anchorZArr.size)
                    dynZBuf.clear(); dynZBuf.put(dynZArr); dynZBuf.rewind()
                    hasDynFeat = false
                    stableHighConfFrames = 0
                }
            }
        }

        val res = best ?: return null
        if (res.score >= 0.32f) {
            val jumpDist = hypot((res.box.centerX() - cx).toDouble(), (res.box.centerY() - cy).toDouble()).toFloat()
            val maxJump = if (isSmallTarget) max(110f, max(bw, bh) * 2.5f) else (max(bw, bh) * 0.85f + 24f)
            if (jumpDist <= maxJump || res.score >= 0.78f) {
                cx = res.box.centerX()
                cy = res.box.centerY()
                if (res.score >= 0.52f) {
                    val initAspect = initBw / max(1f, initBh)
                    val minScale = if (isSmallTarget) 0.75f else 0.45f
                    val maxScale = if (isSmallTarget) 1.35f else 2.1f
                    val targetW = res.box.width().coerceIn(bw * 0.93f, bw * 1.07f)
                        .coerceIn(initBw * minScale, initBw * maxScale)
                    val targetH = res.box.height().coerceIn(bh * 0.93f, bh * 1.07f)
                        .coerceIn(initBh * minScale, initBh * maxScale)
                    val candAspect = targetW / max(1f, targetH)
                    if (candAspect in (initAspect * 0.72f)..(initAspect * 1.38f)) {
                        bw = bw * 0.88f + targetW * 0.12f
                        bh = bh * 0.88f + targetH * 0.12f
                    }
                }
            }
        }

        // Guarded dual-template online update
        if (!isSmallTarget && res.score >= 0.85f && res.peakMargin >= 0.24f && anchorAppSim >= 0.64f) {
            stableHighConfFrames++
            if (stableHighConfFrames >= DYN_UPDATE_STABLE_FRAMES) {
                val scaleRatio = (bw * bh) / max(1f, initBw * initBh)
                if (scaleRatio in 0.50f..2.0f) {
                    synchronized(sessionLock) {
                        if (extractTemplateFeatLocked(rgba, rowStride, pixelStride, roi, eraseOverlayBox, cx, cy, bw, bh, dynZArr, dynZBuf)) {
                            hasDynFeat = true
                        }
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
            res.score, ms, res.peakMargin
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
        val wz = refW + CONTEXT_AMOUNT * (refW + refH)
        val hz = refH + CONTEXT_AMOUNT * (refW + refH)
        val sz = max(24f, sqrt((wz * hz).toDouble()).toFloat())
        val scaleZ = Z_SIZE / sz
        val sx = sz * (X_SIZE.toFloat() / Z_SIZE.toFloat())
        cropBgr255Bilinear(rgba, rowStride, pixelStride, roi, null, probeCx, probeCy, sx, X_SIZE, probeXInArr)
        val res = synchronized(sessionLock) {
            probeXInBuf.clear(); probeXInBuf.put(probeXInArr); probeXInBuf.rewind()
            if (!extractSearchFeatLocked(probeXInBuf)) null
            else runHeadLocked(anchorZBuf, probeCx, probeCy, refW, refH, scaleZ, roi, useHanning = false)
        } ?: return null
        val ms = (System.nanoTime() - t0) * 1e-6f
        return VisualTracker.Result(res.box, res.score, ms, res.peakMargin)
    }

    private fun extractSearchFeatLocked(inBuf: FloatBuffer): Boolean {
        inBuf.rewind()
        return runCatching {
            OnnxTensor.createTensor(env, inBuf, longArrayOf(1, 3, X_SIZE.toLong(), X_SIZE.toLong())).use { xt ->
                backbone.run(mapOf("input" to xt)).use { bRes ->
                    (bRes[0] as OnnxTensor).floatBuffer.get(xFeatArr)
                    xFeatBuf.clear(); xFeatBuf.put(xFeatArr); xFeatBuf.rewind()
                    true
                }
            }
        }.getOrDefault(false)
    }

    private fun runHeadLocked(
        zFeatBuf: FloatBuffer, searchCx: Float, searchCy: Float, refW: Float, refH: Float,
        scaleZ: Float, roi: RectF, useHanning: Boolean
    ): VisualTracker.Result? {
        return runCatching {
            zFeatBuf.rewind()
            xFeatBuf.rewind()
            OnnxTensor.createTensor(env, zFeatBuf, longArrayOf(1, 96, 8, 8)).use { zfT ->
                OnnxTensor.createTensor(env, xFeatBuf, longArrayOf(1, 96, 16, 16)).use { xfT ->
                    head.run(mapOf("input1" to zfT, "input2" to xfT)).use { hRes ->
                        (hRes[0] as OnnxTensor).floatBuffer.get(clsArr)
                        (hRes[1] as OnnxTensor).floatBuffer.get(locArr)

                        val curSizeScaled = szCalc(refW * scaleZ, refH * scaleZ)
                        val curRatio = refW / max(1f, refH)

                        var bestPScore = -1e9f
                        var bestScore = 0f
                        var bestPenalty = 1f
                        var bestGx = 7
                        var bestGy = 7
                        var bestPcx = 0f
                        var bestPcy = 0f
                        var bestPw = refW * scaleZ
                        var bestPh = refH * scaleZ

                        for (idx in 0 until SCORE_N) {
                            val c0 = clsArr[idx]
                            val c1 = clsArr[SCORE_N + idx]
                            val m = max(c0, c1)
                            val e0 = exp((c0 - m).toDouble()).toFloat()
                            val e1 = exp((c1 - m).toDouble()).toFloat()
                            val sc = e1 / (e0 + e1)
                            scoreGrid[idx] = sc

                            val x1 = gridX[idx] - locArr[idx]
                            val y1 = gridY[idx] - locArr[SCORE_N + idx]
                            val x2 = gridX[idx] + locArr[2 * SCORE_N + idx]
                            val y2 = gridY[idx] + locArr[3 * SCORE_N + idx]

                            val pw = max(1f, x2 - x1)
                            val ph = max(1f, y2 - y1)
                            val pcx = (x1 + x2) * 0.5f
                            val pcy = (y1 + y2) * 0.5f

                            val sC = change(szCalc(pw, ph) / curSizeScaled)
                            val rC = change(curRatio / (pw / ph))
                            val penalty = exp((-(rC * sC - 1f) * PENALTY_K).toDouble()).toFloat()
                            val psc = if (useHanning) {
                                penalty * sc * (1f - WINDOW_INFLUENCE) + hanning[idx] * WINDOW_INFLUENCE
                            } else {
                                sc * (0.7f + 0.3f * penalty)
                            }

                            if (psc > bestPScore) {
                                bestPScore = psc
                                bestScore = sc
                                bestPenalty = penalty
                                bestGx = idx % SCORE_SIZE
                                bestGy = idx / SCORE_SIZE
                                bestPcx = pcx
                                bestPcy = pcy
                                bestPw = pw
                                bestPh = ph
                            }
                        }

                        var secondPeak = 0f
                        for (y in 0 until SCORE_SIZE) {
                            for (x in 0 until SCORE_SIZE) {
                                if (abs(x - bestGx) >= 3 || abs(y - bestGy) >= 3) {
                                    val sc = scoreGrid[y * SCORE_SIZE + x]
                                    if (sc > secondPeak) secondPeak = sc
                                }
                            }
                        }
                        val peakMargin = bestScore - secondPeak
                        val effScore = when {
                            !useHanning && peakMargin < 0.14f -> bestScore * 0.65f
                            useHanning && peakMargin < 0.08f && bestScore < 0.72f -> bestScore * 0.78f
                            else -> bestScore
                        }

                        val lr = bestPenalty * bestScore * LR
                        val newW = (refW * (1f - lr) + (bestPw / scaleZ) * lr).coerceIn(10f, roi.width() * 0.92f)
                        val newH = (refH * (1f - lr) + (bestPh / scaleZ) * lr).coerceIn(10f, roi.height() * 0.92f)
                        val newCx = (searchCx + bestPcx / scaleZ).coerceIn(roi.left + newW * 0.2f, roi.right - newW * 0.2f)
                        val newCy = (searchCy + bestPcy / scaleZ).coerceIn(roi.top + newH * 0.2f, roi.bottom - newH * 0.2f)

                        VisualTracker.Result(
                            RectF(newCx - newW * 0.5f, newCy - newH * 0.5f, newCx + newW * 0.5f, newCy + newH * 0.5f),
                            effScore, 0f, peakMargin
                        )
                    }
                }
            }
        }.getOrNull()
    }

    private fun szCalc(w: Float, h: Float): Float {
        val pad = (w + h) * 0.5f
        return sqrt(((w + pad) * (h + pad)).toDouble()).toFloat()
    }

    private fun change(r: Float): Float = max(r, 1.0f / max(1e-6f, r))

    private fun cropBgr255Bilinear(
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

        val hasErase = eraseBox != null && !eraseBox.isEmpty
        val eL = eraseBox?.left ?: 0f
        val eT = eraseBox?.top ?: 0f
        val eR = eraseBox?.right ?: 0f
        val eB = eraseBox?.bottom ?: 0f
        val eBand = 8f

        for (oy in 0 until outSize) {
            val fy = (y0 + (oy + 0.5f) * step).coerceIn(minY.toFloat(), maxY.toFloat())
            val iy0 = fy.toInt()
            val iy1 = min(iy0 + 1, maxY)
            val wy = fy - iy0
            val wy0 = 1f - wy
            val row0 = iy0 * rowStride
            val row1 = iy1 * rowStride
            val dstRow = oy * outSize
            val nearVertEdge = hasErase && ((abs(fy - eT) <= eBand) || (abs(fy - eB) <= eBand))

            for (ox in 0 until outSize) {
                val fx = (x0 + (ox + 0.5f) * step).coerceIn(minX.toFloat(), maxX.toFloat())
                var ix0 = fx.toInt()
                var ix1 = min(ix0 + 1, maxX)

                if (hasErase && (nearVertEdge || abs(fx - eL) <= eBand || abs(fx - eR) <= eBand)) {
                    val pCheck = row0 + ix0 * pixelStride
                    val cr = rgba.get(pCheck).toInt() and 0xFF
                    val cg = rgba.get(pCheck + 1).toInt() and 0xFF
                    val cb = rgba.get(pCheck + 2).toInt() and 0xFF
                    if (VitTrackTracker.isOverlayBracketColor(cr, cg, cb)) {
                        val shiftX = if (fx < (eL + eR) * 0.5f) 9 else -9
                        ix0 = (ix0 + shiftX).coerceIn(minX, maxX)
                        ix1 = min(ix0 + 1, maxX)
                    }
                }

                val wx = fx - fx.toInt()
                val wx0 = 1f - wx
                val w00 = wy0 * wx0; val w01 = wy0 * wx
                val w10 = wy * wx0; val w11 = wy * wx

                val p00 = row0 + ix0 * pixelStride
                val p01 = row0 + ix1 * pixelStride
                val p10 = row1 + ix0 * pixelStride
                val p11 = row1 + ix1 * pixelStride

                val r = (rgba.get(p00).toInt() and 0xFF) * w00 +
                    (rgba.get(p01).toInt() and 0xFF) * w01 +
                    (rgba.get(p10).toInt() and 0xFF) * w10 +
                    (rgba.get(p11).toInt() and 0xFF) * w11
                val g = (rgba.get(p00 + 1).toInt() and 0xFF) * w00 +
                    (rgba.get(p01 + 1).toInt() and 0xFF) * w01 +
                    (rgba.get(p10 + 1).toInt() and 0xFF) * w10 +
                    (rgba.get(p11 + 1).toInt() and 0xFF) * w11
                val b = (rgba.get(p00 + 2).toInt() and 0xFF) * w00 +
                    (rgba.get(p01 + 2).toInt() and 0xFF) * w01 +
                    (rgba.get(p10 + 2).toInt() and 0xFF) * w10 +
                    (rgba.get(p11 + 2).toInt() and 0xFF) * w11

                val idx = dstRow + ox
                dst[idx] = b
                dst[plane + idx] = g
                dst[2 * plane + idx] = r
            }
        }
    }

    override fun close() {
        synchronized(sessionLock) {
            runCatching { backbone.close() }
            runCatching { head.close() }
        }
    }
}
