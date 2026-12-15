package com.liu233.omtracker

import android.content.Context
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sin

/** Deterministic high-contrast pointer crossing text and colored panels, then disappearing.
 * Runs with the real GPU crop, tracker, overlay, crop prediction and VOT guard but no BLE. */
internal class PointerReplay(private val context: Context) {
    /** Inject a marginal model output to test the independent GPU measurement
     * on a large selection. An identical second patch must make it ambiguous. */
    fun checkWeakObservation(delegate: VisualTracker) {
        val available = Semaphore(0)
        val gpu = GpuFrameCapture(768, 432, Handler(Looper.getMainLooper())) { available.release() }
        val roi = RectF(0f, 0f, 768f, 432f)
        val target = RectF(320f, 152f, 448f, 280f)
        val search = LocalSearch()
        val tracker = object : VisualTracker by delegate {
            override fun trackFromGpu(
                gpu: GpuFrameCapture, roi: RectF, eraseNormBox: RectF?, eraseBandPx: Float,
                searchScaleMul: Float, anchorAppSim: Float, predDx: Float, predDy: Float, allowPboPipeline: Boolean
            ) = VisualTracker.Result(RectF(target), .30f, 12f, .18f)
        }
        val paint = Paint()
        fun draw(copies: Int) {
            val canvas = gpu.surface.lockCanvas(null)
            canvas.drawColor(0xff292929.toInt())
            repeat(copies) {
                paint.color = 0xffffd66b.toInt()
                canvas.drawRect(326f, 158f, 442f, 191f, paint)
                paint.color = 0xffacacac.toInt()
                canvas.drawCircle(383f, 224f, 23f, paint)
                canvas.translate(160f, 0f)
            }
            gpu.surface.unlockCanvasAndPost(canvas)
            check(available.tryAcquire(1, TimeUnit.SECONDS))
            gpu.updateFrame()
        }
        try {
            draw(1)
            search.select(gpu, target)
            for (copies in listOf(1, 2, 0)) {
                draw(copies)
                val res = requireNotNull(search.track(tracker, gpu, roi, null, 15f, 0, 1f, 0f, 0f,
                    pipeline = false, allowSupport = true))
                check(res.corroborated == (copies == 1)) { "copies=$copies result=$res" }
            }
        } finally {
            gpu.release()
        }
    }

    fun run(tracker: VisualTracker, size: Float, contrast: Boolean = false, dense: Boolean = false,
            selectOnText: Boolean = false): String {
        val frameReady = Semaphore(0)
        val gpu = GpuFrameCapture(768, 432, Handler(Looper.getMainLooper())) { frameReady.release() }
        val overlay = OverlayView(context).apply { layout(0, 0, gpu.width, gpu.height) }
        val roi = RectF(0f, 0f, 768f, 432f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 20f }
        val pointer = Path().apply {
            moveTo(-11f, -17f)
            lineTo(11f, 5f)
            lineTo(2f, 5f)
            lineTo(8f, 15f)
            lineTo(2f, 18f)
            lineTo(-4f, 7f)
            lineTo(-11f, 14f)
            close()
        }
        val search = LocalSearch()
        val x = SearchMotion()
        val y = SearchMotion()
        val guard = VotStartGuard()
        var last: RectF? = null
        var misses = 0
        var good = 0
        var wrong = 0
        var hidden = 0
        var stops = 0
        var driveHidden = 0
        var supported = 0
        var longest = 0
        var streak = 0
        var firstBack = -1
        val costsUs = mutableListOf<Long>()
        try {
            for (i in 0..120) {
                val t = i * 33_333_333L
                val phase = (i - 8).coerceAtLeast(0) % 48
                val cx = 384f + 16f * (12 - abs((phase + 12) % 48 - 24))
                val cy = 216f + 28f * sin(phase * .26f)
                val visible = i !in 77..80
                val canvas = gpu.surface.lockCanvas(null)
                canvas.drawColor(0xff222635.toInt())
                paint.color = if (contrast) 0xffe7eaf0.toInt() else 0xff53698a.toInt()
                canvas.drawRect(460f, 50f, 730f, 390f, paint)
                paint.color = if (contrast) 0xff9b9387.toInt() else 0xffe6dac0.toInt()
                for (row in 0..8) {
                    val top = 115f + row * 27
                    if (row != 4) canvas.drawText("Zoom 2x   frame  100%   12:30   mode auto     tracking OCR   focus", 132f - i % 26, top, paint)
                }
                if (dense && (i > 8 || selectOnText)) {
                    paint.textSize = 15f
                    for (row in 0..8) {
                        paint.color = if (row % 2 == 0) 0xff77767b.toInt() else 0xffb2b2b7.toInt()
                        canvas.drawText("  File  88%  Zoom 2.0   0:12:30   Edit   Exposure  +1.0   WB ISO 100   8-bit   X 2",
                            84f - (i * 5 % 53), 154f + row * 18, paint)
                    }
                    paint.textSize = 20f
                    paint.color = 0xffe4e4e4.toInt()
                    for (k in 0..4) canvas.drawCircle(165f + k * 95f, 245f, 9f, paint)
                }
                if (visible) {
                    canvas.translate(cx, cy)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 3f
                    paint.color = 0xff151515.toInt()
                    canvas.drawPath(pointer, paint)
                    paint.style = Paint.Style.FILL
                    paint.color = 0xfff6f6f6.toInt()
                    canvas.drawPath(pointer, paint)
                    canvas.translate(-cx, -cy)
                }
                val erase = last?.let {
                    overlay.updateTracking(it, .8f, "")
                    overlay.draw(canvas)
                    RectF(it.left / gpu.width, it.top / gpu.height, it.right / gpu.width, it.bottom / gpu.height)
                }
                gpu.surface.unlockCanvasAndPost(canvas)
                check(frameReady.tryAcquire(1, TimeUnit.SECONDS))
                gpu.updateFrame()
                if (i == 0) {
                    val drawn = RectF(cx-size/2, cy-size/2, cx+size/2, cy+size/2)
                    val box = search.refine(gpu, drawn)
                    check(tracker.initFromGpu(gpu, box, roi))
                    search.select(gpu, box)
                    guard.select(.5f, .5f, size/roi.width(), size/roi.height())
                    continue
                }
                val startNs = System.nanoTime()
                val res = requireNotNull(search.track(tracker, gpu, roi, erase, 15f, misses, 1f,
                    x.predict(t, 0f), y.predict(t, 0f), false, x.searchOffset(t), y.searchOffset(t),
                    guard.canContinue(t)))
                costsUs.add((System.nanoTime() - startNs) / 1000)
                val bx = res.box.centerX()
                val by = res.box.centerY()
                val action = guard.update(t, bx/roi.width(), by/roi.height(), res.score, 1,
                    bx/roi.width(), by/roi.height(), search.confirmedMotion, res.corroborated)
                if (!visible && action == VotStartGuard.Action.SEND) driveHidden++
                if (visible && action == VotStartGuard.Action.STOP) stops++
                val hit = hypot(bx - cx, by - cy) < 14f
                if (res.corroborated) supported++
                if (res.score >= .34f || res.corroborated) {
                    if (!visible) hidden++ else if (hit) {
                        good++
                        if (i > 80 && firstBack < 0) firstBack = i
                    } else wrong++
                    x.observe(bx, t)
                    y.observe(by, t)
                    misses = 0
                    last = res.box
                } else {
                    misses++
                    x.miss()
                    y.miss()
                    if (misses >= 3) last = null
                }
                streak = if (visible && (!hit || misses > 0)) streak + 1 else 0
                longest = maxOf(streak, longest)
            }
        } finally {
            gpu.release()
        }
        costsUs.sort()
        val stats = "hits=$good/116 wrong=$wrong hidden=$hidden driveHidden=$driveHidden stops=$stops " +
            "longest=$longest back=$firstBack supported=$supported medianUs=${costsUs[costsUs.size/2]}"
        check(good >= 110 && wrong <= 2 && hidden == 0 && driveHidden == 0 &&
            longest <= 3 && firstBack in 81..83 && stops <= 2) { stats }
        return stats
    }
}
