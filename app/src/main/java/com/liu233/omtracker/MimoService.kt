package com.liu233.omtracker

import android.app.Service
import android.content.Intent
import android.os.SharedMemory
import java.io.File
import java.nio.ByteBuffer

internal object MimoNative {
    const val WIDTH = 360
    const val HEIGHT = 640
    const val SIZE = WIDTH * HEIGHT * 4
    external fun open(path: String): Boolean
    external fun seed(pixels: ByteBuffer, box: FloatArray): Boolean
    external fun frame(pixels: ByteBuffer, result: FloatArray): Int
    external fun stop()
    external fun release()
}

/** Private process. Only the pixel buffer crosses Binder, never a library path or an APK. */
class MimoService : Service() {
    private var pixels: ByteBuffer? = null
    private val root get() = MimoBundle.dir(noBackupFilesDir)
    private val binder = object : IMimo.Stub() {
        @Synchronized override fun open(memory: SharedMemory): Boolean = memory.use {
            if (pixels != null || it.size != MimoNative.SIZE || !MimoBundle.ready(noBackupFilesDir) ||
                !NativePreproc.isNativeLoaded) return false
            val logs = File(root, "storage")
            logs.deleteRecursively()
            if (!logs.mkdirs()) return false
            pixels = it.mapReadOnly()
            if (MimoNative.open(root.absolutePath)) return true
            release()
            false
        }

        @Synchronized override fun seed(box: FloatArray) =
            pixels?.let { MimoNative.seed(it, box) } ?: false

        @Synchronized override fun frame(result: FloatArray) =
            pixels?.let { MimoNative.frame(it, result) } ?: -2

        @Synchronized override fun stopTracking() {
            if (pixels != null) MimoNative.stop()
        }

        @Synchronized override fun release() {
            pixels?.let {
                MimoNative.release()
                SharedMemory.unmap(it)
                pixels = null
                File(root, "storage").deleteRecursively()
            }
        }
    }

    override fun onBind(intent: Intent) = binder
    override fun onDestroy() {
        binder.release()
        super.onDestroy()
    }
}
