package com.liu233.omtracker

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import java.nio.ByteBuffer
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.hypot

/** Full capture, half-size worker snapshot and real neural probes. No camera or gimbal needed. */
internal class ClutterReplay(private val context: Context) {
    fun run(tracker: VisualTracker): String {
        val ready = Semaphore(0)
        val gpu = GpuFrameCapture(900, 2000, Handler(Looper.getMainLooper())) { ready.release() }
        val photo = context.assets.open("tracking_camera.jpg").use { BitmapFactory.decodeStream(it) }
        val crop = Rect(371, 1341, 819, 1657)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { textSize = 29f }
        val roi = RectF(0f, 200f, 900f, 1800f)
        val vf = RectF(0f, 100f, 450f, 900f)
        val clean = RectF(0f, 100f, 450f, 812f)
        val snapshot = ByteBuffer.allocateDirect(450 * 1000 * 4)
        val finder = RecoveryLocator()
        val gate = RecoveryGate()
        val appearance = AppearanceMatcher()
        val times = mutableListOf<Long>()
        val patches = listOf(224 to 552, 450 to 912, 668 to 1258, 764 to 1688, 108 to 1736, 304 to 738)
        fun box(x: Int, y: Int) = RectF(x-28f, y-20f, x+28f, y+20f)
        fun draw(i: Int, vararg copies: Pair<Int, Int>) {
            val canvas = gpu.surface.lockCanvas(null)
            canvas.drawColor(0xff202230.toInt())
            paint.color = 0xffd6d8d8.toInt()
            canvas.drawRect(370f + i % 4 * 36, 0f, 900f, 2000f, paint)
            for (row in 0..49) {
                val y = 40f * row
                paint.color = if (row % 2 == 0) 0xff667890.toInt() else 0xffb57563.toInt()
                canvas.drawText("File  88%  Zoom 2.0   0:12:30   Edit   Exposure  +1.0   WB ISO 100",
                    -((i + row) % 9) * 12f, y, paint)
                if (row % 3 == 0) {
                    canvas.drawCircle(42f + row % 5 * 183f, y, 19f, paint)
                }
            }
            for ((x,y) in copies) canvas.drawBitmap(photo, crop, box(x,y), paint)
            gpu.surface.unlockCanvasAndPost(canvas)
            check(ready.tryAcquire(1, TimeUnit.SECONDS))
            gpu.updateFrame()
            gpu.readRegionRgba(0f, 0f, 1f, 1f, 450, 1000, snapshot, null)
        }
        fun locate(): RecoveryLocator.Match? {
            val t = System.nanoTime()
            val match = finder.locate(snapshot, 450, 1000, 1800, 0, 100, 450, 900, 28f, 20f)
            times.add(System.nanoTime() - t)
            return match
        }
        fun probe(x: Float, y: Float, bounds: RectF) =
            tracker.probeAt(snapshot, 450, 1000, 1800, 4, x, y, 28f, 20f, bounds)
        var hits = 0
        var wrong = 0
        var grid = 0
        var confirmed = 0
        var checkedPairs = 0
        try {
            draw(0, 450 to 1000)
            check(tracker.initFromGpu(gpu, box(450, 1000), roi))
            finder.select(snapshot, 450, 1000, 1800, RecoveryLocator.Patch(225f, 500f, 28f, 20f))
            appearance.init(snapshot, 450, 1000, 1800, 4, RectF(211f, 490f, 239f, 510f))
            repeat(3) { draw(it + 1); check(locate()?.unique != true) { "false proposal during occlusion" } }
            draw(4, patches[0], patches[3])
            val twins = locate()
            check(twins?.ambiguous == true) { "duplicates: $twins" }
            for ((i, pos) in patches.withIndex()) {
                val x = pos.first / 2f
                val y = pos.second / 2f
                draw(i + 5, pos)
                // Optimistic grid baseline: choose the nearest cell with ground truth.
                val gx = (x / clean.width() * 4).toInt().coerceIn(0,3)
                val gy = ((y-clean.top) / clean.height() * 4).toInt().coerceIn(0,3)
                val old = probe((gx+.5f) * clean.width()/4, clean.top + (gy+.5f) * clean.height()/4, clean)
                if (old != null && old.score >= .54f && hypot(old.box.centerX()-x, old.box.centerY()-y) < 10f) grid++
                gate.clear()
                var accepted: RectF? = null
                for (step in 0..1) {
                    if (step == 1) draw(i + 6, (pos.first+6) to (pos.second-4))
                    val match = locate() ?: break
                    if (!match.unique) break
                    val r = requireNotNull(probe(match.patch.x, match.patch.y, vf))
                    val app = appearance.match(snapshot, 450, 1000, 1800, 4, r.box)
                    val cx = r.box.centerX()
                    val cy = r.box.centerY()
                    if (!match.agrees(cx, cy, r.score, r.peakMargin) || app < .53f) break
                    if (!gate.confirm(step * 50_000_000L, cx * 2, cy * 2, 56f, r.score, app, false)) continue
                    if (hypot(cx-x-step*3, cy-y+step*2) >= 10f) { wrong++; break }
                    if (step == 1) checkedPairs++
                    accepted = r.box
                    break
                }
                val b = accepted ?: continue
                hits++
                tracker.relock(RectF(b.left * 2, b.top * 2, b.right * 2, b.bottom * 2))
                draw(i + 7, (pos.first+12) to (pos.second-8))
                val next = tracker.trackFromGpu(gpu, roi)
                if (next != null && next.score >= .34f &&
                    hypot(next.box.centerX()-pos.first-12, next.box.centerY()-pos.second+8) < 18f) confirmed++
            }
        } finally {
            gpu.release()
            photo.recycle()
        }
        val stats = "nearestCell=$grid hits=$hits/${patches.size} next=$confirmed wrong=$wrong " +
            "medianUs=${times.sorted()[times.size/2]/1000} pairs=$checkedPairs"
        check(hits >= 5 && confirmed >= 5 && wrong == 0) { stats }
        return stats
    }
}
