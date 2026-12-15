package com.liu233.omtracker

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.RectF
import android.os.IBinder
import android.os.SharedMemory
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Called only from VisionTrack. The main thread delivers ServiceConnection callbacks. */
internal class MimoTracker(private val context: Context) : VisualTracker {
    override val name = "Mimo"
    private val ready = CountDownLatch(1)
    private val shared = SharedMemory.create("om-frame", MimoNative.SIZE)
    internal val buffer = shared.mapReadWrite()
    private val output = FloatArray(6)
    private val gate = MimoFrameGate()
    private var bound = false
    @Volatile private var remote: IMimo? = null
    var failed = false
        private set
    var modelAgeMs = 0f
        private set
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            remote = IMimo.Stub.asInterface(binder)
            ready.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            remote = null
            ready.countDown()
        }
    }

    init {
        try {
            bound = context.bindService(Intent(context, MimoService::class.java), connection, Context.BIND_AUTO_CREATE)
            check(bound && ready.await(5, TimeUnit.SECONDS) && remote?.open(shared) == true)
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    private fun capture(gpu: GpuFrameCapture, roi: RectF, erase: RectF?, band: Float) {
        gpu.readRegionRgba(
            roi.left / gpu.width, roi.top / gpu.height, roi.right / gpu.width, roi.bottom / gpu.height,
            MimoNative.WIDTH, MimoNative.HEIGHT, buffer, erase, band,
            rotateClockwise = roi.width() > roi.height()
        )
    }

    override fun initFromGpu(gpu: GpuFrameCapture, initBox: RectF, roi: RectF): Boolean {
        val clipped = RectF(initBox)
        if (!clipped.intersect(roi) || clipped.isEmpty) return false
        val x = (clipped.centerX() - roi.left) / roi.width()
        val y = (clipped.centerY() - roi.top) / roi.height()
        val w = clipped.width() / roi.width()
        val h = clipped.height() / roi.height()
        // The native graph has a fixed portrait input. Rotate the selection with the crop.
        val box = if (roi.width() > roi.height()) floatArrayOf(1f - y, x, h, w)
            else floatArrayOf(x, y, w, h)
        capture(gpu, roi, null, 0f)
        return seed(box)
    }

    internal fun seed(box: FloatArray): Boolean {
        val selected = runCatching { remote?.seed(box) == true }.getOrDefault(false)
        gate.reset(System.nanoTime())
        failed = !selected
        return selected
    }

    internal fun frame(out: FloatArray) = runCatching { remote?.frame(out) ?: -2 }.getOrDefault(-2)

    override fun trackFromGpu(
        gpu: GpuFrameCapture, roi: RectF, eraseNormBox: RectF?, eraseBandPx: Float,
        searchScaleMul: Float, anchorAppSim: Float, predDx: Float, predDy: Float, allowPboPipeline: Boolean
    ): VisualTracker.Result? {
        capture(gpu, roi, eraseNormBox, eraseBandPx)
        val status = frame(output)
        val state = gate.accept(status, output, System.nanoTime())
        if (state == MimoFrameGate.State.PENDING) return null
        failed = state == MimoFrameGate.State.FAILED
        val lost = VisualTracker.Result(RectF(), 0f, 0f)
        if (state != MimoFrameGate.State.TRACKED) return lost
        val rotated = roi.width() > roi.height()
        val cx = roi.left + (if (rotated) output[1] else output[0]) * roi.width()
        val cy = roi.top + (if (rotated) 1f - output[0] else output[1]) * roi.height()
        val hw = (if (rotated) output[3] else output[2]) * roi.width() / 2
        val hh = (if (rotated) output[2] else output[3]) * roi.height() / 2
        val rect = RectF(cx - hw, cy - hh, cx + hw, cy + hh)
        if (!rect.intersect(roi)) return lost
        // Mimo reports a discrete lock state. Do not treat the target ID as confidence.
        modelAgeMs = output[4]
        return VisualTracker.Result(rect, 1f, if (status == 2) 0f else output[4])
    }

    // Re-identification runs in the native graph. The external detector must not reseed it.
    override fun probeAt(
        rgba: ByteBuffer, imgW: Int, imgH: Int, rowStride: Int, pixelStride: Int,
        probeCx: Float, probeCy: Float, probeW: Float, probeH: Float, roi: RectF
    ): VisualTracker.Result? = null

    override fun relock(box: RectF) = Unit
    override fun softAdjust(box: RectF) = Unit

    fun stop() { runCatching { remote?.stopTracking() } }

    override fun close() {
        runCatching { remote?.release() }
        if (bound) context.unbindService(connection)
        bound = false
        remote = null
        SharedMemory.unmap(buffer)
        shared.close()
    }
}
