package com.liu233.omtracker

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.RectF
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Zero-GC thread-safe YOLOv8n detector (Direct FloatBuffer I/O + NNAPI/XNNPACK):
 * - Powers async background re-detection on ReDetectWorker thread (never blocks 30fps SOT!)
 * - Also powers "人像/宠物优先" detection-first mode (zero drift, zero scale blow-up!).
 */
class YoloReDetector(ctx: Context, useNpu: Boolean = true) {
    data class Det(val box: RectF, val score: Float, val classId: Int)

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession?
    private val sessionLock = Any()
    private val inputName: String
    private val inW: Int
    private val inH: Int
    private val inputArr: FloatArray
    private val inputBuf: FloatBuffer?
    private var outArr: FloatArray = FloatArray(0)

    val isAvailable: Boolean get() = session != null

    init {
        var s: OrtSession? = null
        var name = "images"
        var w = 640
        var h = 640
        runCatching {
            val (created, _) = OrtBackendHelper.createSession(ctx, "yolo11n.onnx", useNpu, isCnnModel = true, xnnThreads = 2)
            s = created
            val entry = created.inputInfo.entries.first()
            name = entry.key
            val ti = entry.value.info as? TensorInfo
            if (ti != null && ti.shape.size == 4) {
                if (ti.shape[2] > 0) h = ti.shape[2].toInt()
                if (ti.shape[3] > 0) w = ti.shape[3].toInt()
            }
        }
        session = s
        inputName = name
        inW = w
        inH = h
        inputArr = FloatArray(if (s != null) 3 * inW * inH else 0)
        inputBuf = if (s != null) VitTrackTracker.allocDirectFloat(3 * inW * inH) else null
    }

    fun detect(
        rgba: ByteBuffer, rowStride: Int, pixelStride: Int, roi: RectF, confThresh: Float = 0.28f
    ): List<Det> {
        val s = session ?: return emptyList()
        val buf = inputBuf ?: return emptyList()
        val roiW = roi.width()
        val roiH = roi.height()
        if (roiW < 16f || roiH < 16f) return emptyList()

        val scale = min(inW / roiW, inH / roiH)
        val scaledW = (roiW * scale).toInt().coerceIn(1, inW)
        val scaledH = (roiH * scale).toInt().coerceIn(1, inH)
        val padX = (inW - scaledW) / 2
        val padY = (inH - scaledH) / 2
        val plane = inW * inH
        val inv255 = 1f / 255f

        val minX = roi.left.toInt()
        val maxX = max(minX, roi.right.toInt() - 1)
        val minY = roi.top.toInt()
        val maxY = max(minY, roi.bottom.toInt() - 1)

        synchronized(sessionLock) {
            inputArr.fill(114f * inv255)
            for (dy in 0 until scaledH) {
                val sy = (roi.top + (dy + 0.5f) / scale).toInt().coerceIn(minY, maxY)
                val rowOff = sy * rowStride
                val dstRow = (padY + dy) * inW + padX
                for (dx in 0 until scaledW) {
                    val sx = (roi.left + (dx + 0.5f) / scale).toInt().coerceIn(minX, maxX)
                    val pOff = rowOff + sx * pixelStride
                    val idx = dstRow + dx
                    inputArr[idx] = (rgba.get(pOff).toInt() and 0xFF) * inv255
                    inputArr[plane + idx] = (rgba.get(pOff + 1).toInt() and 0xFF) * inv255
                    inputArr[2 * plane + idx] = (rgba.get(pOff + 2).toInt() and 0xFF) * inv255
                }
            }
            buf.clear(); buf.put(inputArr); buf.rewind()

            return runCatching {
                OnnxTensor.createTensor(env, buf, longArrayOf(1, 3, inH.toLong(), inW.toLong())).use { t ->
                    s.run(mapOf(inputName to t)).use { res ->
                        val outTensor = res[0] as OnnxTensor
                        val shape = outTensor.info.shape // [1, 84, 8400]
                        val ch = shape[1].toInt()
                        val num = shape[2].toInt()
                        val total = ch * num
                        if (outArr.size != total) outArr = FloatArray(total)
                        outTensor.floatBuffer.get(outArr)

                        val cands = ArrayList<Det>(24)
                        val numClasses = ch - 4
                        for (i in 0 until num) {
                            var bestScore = confThresh
                            var bestCls = -1
                            for (c in 0 until numClasses) {
                                val sc = outArr[(4 + c) * num + i]
                                if (sc > bestScore) {
                                    bestScore = sc
                                    bestCls = c
                                }
                            }
                            if (bestCls >= 0) {
                                val bx = outArr[i]
                                val by = outArr[num + i]
                                val bw = outArr[2 * num + i]
                                val bh = outArr[3 * num + i]
                                val x1 = ((bx - bw * 0.5f - padX) / scale + roi.left).coerceIn(roi.left, roi.right)
                                val y1 = ((by - bh * 0.5f - padY) / scale + roi.top).coerceIn(roi.top, roi.bottom)
                                val x2 = ((bx + bw * 0.5f - padX) / scale + roi.left).coerceIn(roi.left, roi.right)
                                val y2 = ((by + bh * 0.5f - padY) / scale + roi.top).coerceIn(roi.top, roi.bottom)
                                if (x2 - x1 >= 12f && y2 - y1 >= 12f) {
                                    cands.add(Det(RectF(x1, y1, x2, y2), bestScore, bestCls))
                                }
                            }
                        }
                        nms(cands, 0.45f, 12)
                    }
                }
            }.getOrDefault(emptyList())
        }
    }

    private fun nms(dets: MutableList<Det>, iouThresh: Float, maxKeep: Int): List<Det> {
        dets.sortByDescending { it.score }
        val kept = ArrayList<Det>(min(maxKeep, dets.size))
        for (d in dets) {
            if (kept.size >= maxKeep) break
            var overlap = false
            for (k in kept) {
                if (iou(d.box, k.box) > iouThresh) {
                    overlap = true
                    break
                }
            }
            if (!overlap) kept.add(d)
        }
        return kept
    }

    private fun iou(a: RectF, b: RectF): Float {
        val ix1 = max(a.left, b.left)
        val iy1 = max(a.top, b.top)
        val ix2 = min(a.right, b.right)
        val iy2 = min(a.bottom, b.bottom)
        val inter = max(0f, ix2 - ix1) * max(0f, iy2 - iy1)
        if (inter <= 0f) return 0f
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union > 0f) inter / union else 0f
    }

    fun close() {
        synchronized(sessionLock) {
            runCatching { session?.close() }
        }
    }
}
