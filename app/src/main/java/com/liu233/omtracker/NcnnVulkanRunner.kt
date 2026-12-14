package com.liu233.omtracker

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import java.nio.FloatBuffer

/**
 * NCNN Vulkan FP16 GPU runner (bypasses deprecated Android 15+ NNAPI and offloads
 * VitTrack / FEAR-XS directly onto Adreno/Mali Vulkan compute shaders).
 */
class NcnnVulkanRunner private constructor(
    private var handle: Long,
    val isVulkan: Boolean
) {
    companion object {
        private const val TAG = "OMTrackerNCNN"

        val isNativeAvailable: Boolean
            get() = NativePreproc.isNativeLoaded

        @JvmStatic
        private external fun nativeIsVulkanAvailable(): Boolean

        @JvmStatic
        private external fun nativeLoadModel(
            assetManager: AssetManager,
            paramAsset: String,
            binAsset: String,
            useVulkan: Boolean,
            numThreads: Int
        ): Long

        @JvmStatic
        private external fun nativeIsUsingVulkan(handle: Long): Boolean

        @JvmStatic
        private external fun nativeRunVitTrack(
            handle: Long,
            tplBuf: FloatBuffer,
            searchBuf: FloatBuffer,
            out0: FloatArray,
            out1: FloatArray,
            out2: FloatArray
        ): Boolean

        @JvmStatic
        private external fun nativeRunFear(
            handle: Long,
            tplBuf: FloatBuffer,
            searchBuf: FloatBuffer,
            outBbox: FloatArray,
            outCls: FloatArray
        ): Boolean

        @JvmStatic
        private external fun nativeDestroy(handle: Long)

        fun tryLoadVulkan(
            ctx: Context,
            paramAsset: String,
            binAsset: String,
            threads: Int = 3
        ): NcnnVulkanRunner? {
            if (!isNativeAvailable) return null
            return runCatching {
                if (!nativeIsVulkanAvailable()) return null
                val h = nativeLoadModel(ctx.assets, paramAsset, binAsset, true, threads)
                if (h == 0L) return null
                val vk = nativeIsUsingVulkan(h)
                if (!vk) {
                    nativeDestroy(h)
                    return null
                }
                Log.i(TAG, "Active Vulkan FP16 GPU runner: $paramAsset")
                NcnnVulkanRunner(h, true)
            }.onFailure {
                Log.w(TAG, "Vulkan runner load failed for $paramAsset: ${it.message}")
            }.getOrNull()
        }
    }

    fun runVitTrack(
        tplBuf: FloatBuffer,
        searchBuf: FloatBuffer,
        out0: FloatArray,
        out1: FloatArray,
        out2: FloatArray
    ): Boolean {
        val h = handle
        if (h == 0L) return false
        return nativeRunVitTrack(h, tplBuf, searchBuf, out0, out1, out2)
    }

    fun runFear(
        tplBuf: FloatBuffer,
        searchBuf: FloatBuffer,
        outBbox: FloatArray,
        outCls: FloatArray
    ): Boolean {
        val h = handle
        if (h == 0L) return false
        return nativeRunFear(h, tplBuf, searchBuf, outBbox, outCls)
    }

    fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            nativeDestroy(h)
        }
    }
}
