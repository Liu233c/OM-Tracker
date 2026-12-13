package com.liu233.omtracker

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.RectF
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Universal zero-shot deep semantic ReID using DINOv2-Small INT8 (dinov2_small_int8.onnx).
 * Extracts a 384-dim L2-normalized [CLS] visual embedding for ANY arbitrary object,
 * resilient to rotation, lighting changes, and scale shifts.
 * Runs asynchronously on ReDetectWorker / NPU so it never blocks 30fps tracking.
 */
class DeepReIdMatcher(ctx: Context, useNpu: Boolean) {
    companion object {
        private const val IN_SIZE = 224
        private const val MEAN_R = 0.485f
        private const val MEAN_G = 0.456f
        private const val MEAN_B = 0.406f
        private const val STD_R = 0.229f
        private const val STD_G = 0.224f
        private const val STD_B = 0.225f
        private const val MAX_GALLERY = 6
    }

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession?
    private val sessionLock = Any()
    private val inputName: String
    private val inputArr = FloatArray(3 * IN_SIZE * IN_SIZE)
    private val inputBuf = VitTrackTracker.allocDirectFloat(3 * IN_SIZE * IN_SIZE)
    private val gallery = ArrayList<FloatArray>(MAX_GALLERY)
    private var nextSlot = 1

    val isAvailable: Boolean get() = session != null
    val backendTag: String

    init {
        var s: OrtSession? = null
        var tag = "OFF"
        var inName = "pixel_values"
        runCatching {
            val pair = OrtBackendHelper.createSession(ctx, "mobilenetv3_small_int8.onnx", useNpu, isCnnModel = true)
            s = pair.first
            tag = pair.second
            inName = pair.first.inputInfo.keys.first()
        }
        session = s
        backendTag = tag
        inputName = inName
    }

    fun reset() {
        synchronized(gallery) {
            gallery.clear()
            nextSlot = 1
        }
    }

    fun init(rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int, box: RectF) {
        val emb = extract(rgba, imgW, imgH, rowStride, pixelStride, box) ?: return
        synchronized(gallery) {
            gallery.clear()
            nextSlot = 1
            gallery.add(emb)
        }
    }

    fun addSample(rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int, box: RectF) {
        val emb = extract(rgba, imgW, imgH, rowStride, pixelStride, box) ?: return
        synchronized(gallery) {
            if (gallery.isEmpty()) return
            if (cosine(gallery[0], emb) < 0.55f) return
            var maxExist = 0f
            for (g in gallery) maxExist = max(maxExist, cosine(g, emb))
            if (maxExist > 0.93f) return
            if (gallery.size < MAX_GALLERY) {
                gallery.add(emb)
            } else {
                gallery[nextSlot] = emb
                nextSlot = 1 + (nextSlot % (MAX_GALLERY - 1))
            }
        }
    }

    fun match(rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int, box: RectF): Float {
        synchronized(gallery) {
            if (gallery.isEmpty()) return 1f
        }
        val emb = extract(rgba, imgW, imgH, rowStride, pixelStride, box) ?: return 0f
        synchronized(gallery) {
            var best = 0f
            for (g in gallery) {
                val c = cosine(g, emb)
                if (c > best) best = c
            }
            return best
        }
    }

    private fun extract(
        rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int, box: RectF
    ): FloatArray? {
        val s = session ?: return null
        val x0 = box.left.toInt().coerceIn(0, imgW - 1)
        val x1 = box.right.toInt().coerceIn(x0 + 1, imgW)
        val y0 = box.top.toInt().coerceIn(0, imgH - 1)
        val y1 = box.bottom.toInt().coerceIn(y0 + 1, imgH)
        val bw = (x1 - x0).toFloat()
        val bh = (y1 - y0).toFloat()
        if (bw < 6f || bh < 6f) return null

        val plane = IN_SIZE * IN_SIZE
        val inv255 = 1f / 255f

        synchronized(sessionLock) {
            for (oy in 0 until IN_SIZE) {
                val sy = (y0 + (oy + 0.5f) * bh / IN_SIZE).toInt().coerceIn(y0, y1 - 1)
                val rowOff = sy * rowStride
                val dstRow = oy * IN_SIZE
                for (ox in 0 until IN_SIZE) {
                    val sx = (x0 + (ox + 0.5f) * bw / IN_SIZE).toInt().coerceIn(x0, x1 - 1)
                    val p = rowOff + sx * pixelStride
                    val r = (rgba.get(p).toInt() and 0xFF) * inv255
                    val g = (rgba.get(p + 1).toInt() and 0xFF) * inv255
                    val b = (rgba.get(p + 2).toInt() and 0xFF) * inv255
                    val idx = dstRow + ox
                    inputArr[idx] = (r - MEAN_R) / STD_R
                    inputArr[plane + idx] = (g - MEAN_G) / STD_G
                    inputArr[2 * plane + idx] = (b - MEAN_B) / STD_B
                }
            }
            inputBuf.clear(); inputBuf.put(inputArr); inputBuf.rewind()

            return runCatching {
                OnnxTensor.createTensor(env, inputBuf, longArrayOf(1, 3, IN_SIZE.toLong(), IN_SIZE.toLong())).use { t ->
                    s.run(mapOf(inputName to t)).use { res ->
                        // DINOv2 outputs: [0] last_hidden_state [1, 257, 384] or [1] pooler_output [1, 384]
                        // The first 384 floats of last_hidden_state IS the [CLS] token!
                        val outTensor = (if (res.size() > 1) res[1] else res[0]) as OnnxTensor
                        val shape = outTensor.info.shape
                        val dim = shape.last().toInt().coerceIn(64, 1024)
                        val emb = FloatArray(dim)
                        val fb = outTensor.floatBuffer
                        fb.get(emb, 0, dim)
                        var sumSq = 0f
                        for (v in emb) sumSq += v * v
                        if (sumSq < 1e-6f) return@use null
                        val inv = 1f / sqrt(sumSq)
                        for (i in emb.indices) emb[i] *= inv
                        emb
                    }
                }
            }.getOrNull()
        }
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        val n = min(a.size, b.size)
        for (i in 0 until n) dot += a[i] * b[i]
        return dot.coerceIn(0f, 1f)
    }

    fun close() {
        synchronized(sessionLock) {
            runCatching { session?.close() }
        }
    }
}
