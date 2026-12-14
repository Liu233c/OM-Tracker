package com.liu233.omtracker

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.EnumSet

/**
 * File-backed ONNX Runtime session loader:
 * - Pure CNN models (YOLOv8n, NanoTrack MobileNetV3): use NNAPI FP16 (NPU/GPU) when useNpu=true.
 * - ViT/Transformer models (VitTrack, DINOv2): always use XNNPACK ARM64 NEON directly,
 *   avoiding Android NNAPI's severe graph-partitioning overhead on LayerNorm/Gelu/Attention ops.
 */
object OrtBackendHelper {
    private const val TAG = "OMTrackerORT"

    private fun ensureModelFile(ctx: Context, assetName: String): File {
        val dir = File(ctx.filesDir, "onnx_models").apply { mkdirs() }
        val out = File(dir, assetName)
        val expectedSize = runCatching {
            ctx.assets.openFd(assetName).use { it.length }
        }.getOrDefault(-1L)
        val apkUpdateTime = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        if (out.exists() && out.length() > 0L &&
            out.lastModified() >= apkUpdateTime &&
            (expectedSize < 0L || out.length() == expectedSize)
        ) {
            return out
        }
        val tmp = File(dir, "$assetName.tmp")
        ctx.assets.open(assetName).use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                }
                output.flush()
            }
        }
        if (out.exists()) out.delete()
        tmp.renameTo(out)
        return out
    }

    fun createSession(
        ctx: Context, assetName: String, useNpu: Boolean, isCnnModel: Boolean = false, xnnThreads: Int = 3
    ): Pair<OrtSession, String> {
        val env = OrtEnvironment.getEnvironment()
        val modelPath = ensureModelFile(ctx, assetName).absolutePath
        val threadsStr = xnnThreads.coerceIn(1, 4).toString()

        // Android 15+ (API 35+) deprecated NNAPI and removed vendor NPU/GPU HAL drivers, leaving only
        // the slow single-threaded "nnapi-reference" CPU interpreter. Skip NNAPI on API 35+ and use XNNPACK!
        if (useNpu && isCnnModel && android.os.Build.VERSION.SDK_INT < 35) {
            val nnRes = runCatching {
                val nnOpts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(1)
                    addConfigEntry("session.intra_op.allow_spinning", "0")
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    // CPU_DISABLED rejects Android 15/16/17's slow single-threaded "nnapi-reference" fallback,
                    // ensuring NNAPI is only used when a genuine hardware NPU/GPU HAL driver is present!
                    addNnapi(EnumSet.of(NNAPIFlags.USE_FP16, NNAPIFlags.CPU_DISABLED))
                    runCatching { addXnnpack(mapOf("intra_op_num_threads" to threadsStr)) }
                }
                env.createSession(modelPath, nnOpts) to "NPU"
            }
            if (nnRes.isSuccess) {
                Log.i(TAG, "Loaded CNN $assetName on NNAPI-FP16")
                return nnRes.getOrThrow()
            }
            Log.w(TAG, "NNAPI FP16 failed for $assetName: ${nnRes.exceptionOrNull()?.message}")
        }

        val cpuOpts = OrtSession.SessionOptions().apply {
            // Avoid ORT vs XNNPACK dual thread-pool contention (per ORT official recommendation)
            setIntraOpNumThreads(1)
            addConfigEntry("session.intra_op.allow_spinning", "0")
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            runCatching { addXnnpack(mapOf("intra_op_num_threads" to threadsStr)) }
        }
        Log.i(TAG, "Loaded $assetName on XNNPACK INT8")
        return env.createSession(modelPath, cpuOpts) to "I8"
    }
}
