package com.liu233.omtracker

import java.nio.ByteBuffer
import java.nio.FloatBuffer

/**
 * Hardware ARM64 NEON JNI preprocessor (direct ByteBuffer -> direct FloatBuffer, zero copy).
 * Falls back transparently to Kotlin if native library is unavailable.
 */
object NativePreproc {
    val isNativeLoaded: Boolean = runCatching {
        runCatching { System.loadLibrary("ncnn") }
        System.loadLibrary("ompreproc")
        true
    }.onFailure {
        android.util.Log.e("OMTrackerNCNN", "Failed to load native library: ${it.message}", it)
    }.getOrDefault(false)

    @JvmStatic
    private external fun rgbaToNchwNorm(srcRgba: ByteBuffer, dstNchw: FloatBuffer, pixelCount: Int)

    @JvmStatic
    private external fun rgbaToNchwBgr255(srcRgba: ByteBuffer, dstNchw: FloatBuffer, pixelCount: Int)

    fun convertRgbaToNchwNorm(
        srcRgba: ByteBuffer, dstNchw: FloatBuffer, pixelCount: Int,
        fallbackBytes: ByteArray, fallbackFloats: FloatArray
    ) {
        if (isNativeLoaded && srcRgba.isDirect && dstNchw.isDirect) {
            rgbaToNchwNorm(srcRgba, dstNchw, pixelCount)
            dstNchw.position(0)
            return
        }
        srcRgba.position(0)
        srcRgba.get(fallbackBytes, 0, pixelCount * 4)
        val inv255 = 1f / 255f
        var p = 0
        for (i in 0 until pixelCount) {
            val r = (fallbackBytes[p].toInt() and 0xFF) * inv255
            val g = (fallbackBytes[p + 1].toInt() and 0xFF) * inv255
            val b = (fallbackBytes[p + 2].toInt() and 0xFF) * inv255
            fallbackFloats[i] = (r - 0.485f) / 0.229f
            fallbackFloats[pixelCount + i] = (g - 0.456f) / 0.224f
            fallbackFloats[2 * pixelCount + i] = (b - 0.406f) / 0.225f
            p += 4
        }
        dstNchw.clear()
        dstNchw.put(fallbackFloats, 0, pixelCount * 3)
        dstNchw.rewind()
    }

    fun convertRgbaToNchwBgr255(
        srcRgba: ByteBuffer, dstNchw: FloatBuffer, pixelCount: Int,
        fallbackBytes: ByteArray, fallbackFloats: FloatArray
    ) {
        if (isNativeLoaded && srcRgba.isDirect && dstNchw.isDirect) {
            rgbaToNchwBgr255(srcRgba, dstNchw, pixelCount)
            dstNchw.position(0)
            return
        }
        srcRgba.position(0)
        srcRgba.get(fallbackBytes, 0, pixelCount * 4)
        var p = 0
        for (i in 0 until pixelCount) {
            fallbackFloats[i] = (fallbackBytes[p + 2].toInt() and 0xFF).toFloat()
            fallbackFloats[pixelCount + i] = (fallbackBytes[p + 1].toInt() and 0xFF).toFloat()
            fallbackFloats[2 * pixelCount + i] = (fallbackBytes[p].toInt() and 0xFF).toFloat()
            p += 4
        }
        dstNchw.clear()
        dstNchw.put(fallbackFloats, 0, pixelCount * 3)
        dstNchw.rewind()
    }
}
