package com.liu233.omtracker

import android.app.Activity
import android.app.Instrumentation
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import androidx.core.graphics.withScale
import android.graphics.RectF
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min

/** Offline Android smoke test. No camera, screen capture, Bluetooth or UI required. */
class MimoReplay : Instrumentation() {
    private var sceneOnly = false
    private var motionModel: String? = null
    private var priorPrediction = false
    private var diagonal = false
    private var turns = false
    private var pointer = false
    private var clutter = false
    private var useVulkan = false
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        sceneOnly = arguments?.getString("scene") == "only"
        motionModel = arguments?.getString("scene")?.takeIf { it == "vit" || it == "fear" }
        priorPrediction = arguments?.getString("prior").toBoolean()
        diagonal = arguments?.getString("diagonal").toBoolean()
        turns = arguments?.getString("turns").toBoolean() && motionModel != null
        pointer = arguments?.getString("pointer").toBoolean() && motionModel == "vit"
        clutter = arguments?.getString("clutter").toBoolean() && motionModel == "vit"
        useVulkan = arguments?.getString("vulkan").toBoolean()
        start()
    }

    override fun onStart() {
        val report = Bundle()
        val result = runCatching {
            runOnMainSync { checkSelectionGestures() }
            report.putString("selection", "ok")
            val model = motionModel
            if (model != null) {
                report.putInt("yoloCandidates", checkDetector())
                val tracker = if (model == "fear") FearTracker(targetContext, useNpu = useVulkan)
                    else VitTrackTracker(targetContext, useNpu = useVulkan)
                try {
                    report.putString("backend", if (tracker is FearTracker) tracker.backendTag else (tracker as VitTrackTracker).backendTag)
                    if (clutter) {
                        report.putString("clutter", ClutterReplay(targetContext).run(tracker))
                        report.putString("dense", PointerReplay(targetContext).run(tracker, 56f, contrast = true, dense = true))
                        report.putString("onText", PointerReplay(targetContext).run(tracker, 74f,
                            contrast = true, dense = true, selectOnText = true))
                    } else if (pointer) {
                        val scene = PointerReplay(targetContext)
                        report.putString("tight", scene.run(tracker, 44f))
                        report.putString("loose", scene.run(tracker, 74f))
                        report.putString("contrast", scene.run(tracker, 56f, contrast = true))
                        scene.checkWeakObservation(tracker)
                        report.putString("weakObservation", "ok")
                    } else report.putString(model, runScene(tracker, drawOverlay = true))
                } finally {
                    tracker.close()
                }
                return@runCatching
            }
            val parent = targetContext.noBackupFilesDir
            if (!MimoBundle.ready(parent)) {
                val apk = File(targetContext.dataDir, "test-input.apk")
                apk.inputStream().use { MimoBundle.install(parent, it) }
                apk.delete()
            }
            val tracker = MimoTracker(targetContext.applicationContext)
            try {
                if (!sceneOnly) {
                    report.putString("forward", runSequence(tracker, 1))
                    report.putString("reverse", runSequence(tracker, -1))
                    report.putString("gpu", runGpuSequence(tracker))
                }
                report.putString("scene", runScene(tracker, drawOverlay = false))
                report.putString("overlay", runScene(tracker, drawOverlay = true))
            } finally {
                tracker.close()
            }
        }
        result.exceptionOrNull()?.let { report.putString("error", it.stackTraceToString()) }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
    }

    /** Exercise model loading, the actual tensor shape, output decoding and NMS.
     * A low threshold tests the pipeline independently of the fixture's class. */
    private fun checkDetector(): Int {
        val detector = YoloReDetector(targetContext, useNpu = false)
        val photo = targetContext.assets.open("tracking_camera.jpg").use {
            requireNotNull(BitmapFactory.decodeStream(it))
        }
        try {
            check(detector.isAvailable)
            val rgba = java.nio.ByteBuffer.allocateDirect(photo.byteCount)
            photo.copyPixelsToBuffer(rgba)
            val roi = RectF(0f, 0f, photo.width.toFloat(), photo.height.toFloat())
            val boxes = detector.detect(rgba, photo.rowBytes, 4, roi, confThresh = 0f)
            check(boxes.isNotEmpty() && boxes.all { roi.contains(it.box) && it.score in 0f..1f })
            return boxes.size
        } finally {
            photo.recycle()
            detector.close()
        }
    }

    private fun checkSelectionGestures() {
        val view = OverlayView(targetContext)
        view.layout(0, 0, 640, 480)
        view.setViewfinderRect(RectF(40f, 20f, 580f, 460f))
        val boxes = mutableListOf<RectF?>()
        view.setOnBoxSelectedListener { boxes.add(it) }
        fun touch(action: Int, x: Float, y: Float) {
            val event = MotionEvent.obtain(0L, 0L, action, x, y, 0)
            try { view.onTouchEvent(event) } finally { event.recycle() }
        }
        for (finish in listOf(MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_UP)) {
            view.setSelectMode(true)
            touch(MotionEvent.ACTION_DOWN, 10f, 30f)
            touch(MotionEvent.ACTION_MOVE, 180f, 200f)
            touch(finish, 600f, 400f)
            touch(MotionEvent.ACTION_UP, 600f, 400f)
        }
        check(boxes == listOf(null, null, RectF(40f, 30f, 580f, 400f))) { "Unexpected selections: $boxes" }
    }

    private fun runSequence(tracker: MimoTracker, direction: Int): String {
        val buf = tracker.buffer.order(ByteOrder.nativeOrder())
        val rgba = buf.asIntBuffer()
        val data = IntArray(rgba.capacity())
        val out = FloatArray(6)
        val errors = mutableListOf<Float>()
        val ages = mutableListOf<Float>()
        var firstLoss = -1
        var staleAfterLoss = 0
        fun x(i: Int) = 180 + direction * (min(i, 60 - i) * 5 - 75)
        fun y(i: Int) = 280 + i * 2
        val interval = 16_666_667L
        var next = 0L
        for (i in 0..100) {
            data.fill(0xff232323.toInt())
            if (i <= 60) {
                for (dy in -45 until 45) for (dx in -45 until 45) {
                    val c = (if (dx + dy < 0) 125 else 220) + (dx + dy + 200) / 32 % 2 * 30
                    data[(y(i) + dy) * 360 + x(i) + dx] = 0xff000000.toInt() or (c * 0x10101)
                }
            }
            rgba.position(0)
            rgba.put(data)
            if (i == 0) {
                val box = floatArrayOf(x(0) / 360f, y(0) / 640f, .25f, 90f / 640f)
                check(tracker.seed(box)) { "selection failed" }
                next = System.nanoTime()
                continue
            }
            next += interval
            val delay = next - System.nanoTime()
            if (delay > 0) Thread.sleep(delay / 1_000_000, (delay % 1_000_000).toInt())
            else next = System.nanoTime()
            when (val status = tracker.frame(out)) {
                1, 2 -> {
                    val source = i - out[5].toInt()
                    if (source <= 60) {
                        val dx = abs(out[0] * 360 - x(source))
                        val dy = abs(out[1] * 640 - y(source))
                        errors.add(kotlin.math.hypot(dx, dy))
                        ages.add(out[4])
                    } else if (firstLoss >= 0) staleAfterLoss++
                }
                0 -> Unit
                -1 -> if (firstLoss < 0 && i > 60) firstLoss = i
                else -> error("frame $i failed ($status)")
            }
        }
        tracker.stop()
        val stats = "direction=$direction boxes=${errors.size} meanErrorPx=${errors.average()} " +
            "medianModelAgeMs=${ages.sorted().getOrNull(ages.size / 2)} firstLoss=$firstLoss stale=$staleAfterLoss"
        check(errors.size >= 35 && errors.average() < 10.0 && firstLoss in 61..75 && staleAfterLoss == 0) { stats }
        return stats
    }

    /** Test the same external texture, crop, normalized box and loss gate used by TrackerService. */
    private fun runGpuSequence(tracker: MimoTracker): String {
        val available = Semaphore(0)
        val gpu = GpuFrameCapture(432, 768, Handler(Looper.getMainLooper())) { available.release() }
        val roi = RectF(36f, 64f, 396f, 704f)
        val tile = createBitmap(88, 88)
        val colors = IntArray(88 * 88)
        val errors = mutableListOf<Float>()
        var firstLost = -1
        var next = System.nanoTime()
        try {
            for (i in 0..88) {
                val x = 142 + min(i, 60 - i) * 5
                val y = 350 + i
                for (index in colors.indices) {
                    val u = index % 88
                    val v = index / 88
                    val c = 100 + (u * 9 + v * 7 + u * v / 8) % 119 + i / 3
                    colors[index] = android.graphics.Color.rgb(c, c - 20, 60 + v)
                }
                tile.setPixels(colors, 0, 88, 0, 0, 88, 88)
                val canvas = gpu.surface.lockCanvas(null)
                canvas.drawColor(0xff232323.toInt())
                if (i <= 60) canvas.drawBitmap(tile, x - 44f, y - 44f, null)
                gpu.surface.unlockCanvasAndPost(canvas)
                check(available.tryAcquire(1, TimeUnit.SECONDS)) { "GPU frame timeout" }
                gpu.updateFrame()
                if (i == 0) {
                    check(tracker.initFromGpu(gpu, RectF(x - 44f, y - 44f, x + 44f, y + 44f), roi))
                } else {
                    val res = tracker.trackFromGpu(gpu, roi)
                    if (res != null && res.score > 0 && i <= 60) {
                        errors.add(kotlin.math.hypot(res.box.centerX() - x, res.box.centerY() - y))
                    }
                    if (i > 60 && res != null && res.score == 0f && firstLost < 0) firstLost = i
                    check(!tracker.failed)
                }
                next = maxOf(System.nanoTime(), next + 16_666_667L)
                val delay = next - System.nanoTime()
                if (delay > 0) Thread.sleep(delay / 1_000_000, (delay % 1_000_000).toInt())
            }
        } finally {
            tracker.stop()
            gpu.release()
            tile.recycle()
        }
        val stats = "boxes=${errors.size} currentFrameMeanErrorPx=${errors.average()} firstLoss=$firstLost"
        check(errors.size >= 35 && errors.average() < 12 && firstLost in 61..76) { stats }
        return stats
    }

    // Composite a real object and background from the repository's camera screenshot.
    // The exact trajectory and occlusion interval are known, including the turn after the gap.
    private fun runScene(tracker: VisualTracker, drawOverlay: Boolean): String {
        val photo = targetContext.assets.open("tracking_camera.jpg").use {
            requireNotNull(BitmapFactory.decodeStream(it))
        }
        val available = Semaphore(0)
        val gpu = GpuFrameCapture(768, 432, Handler(Looper.getMainLooper())) { available.release() }
        val roi = RectF(64f, 36f, 704f, 396f)
        val overlay = if (drawOverlay) OverlayView(targetContext).apply {
            layout(0, 0, gpu.width * 3, gpu.height * 3)
        } else null
        var lastBox: RectF? = null
        val crop = Rect(371, 1341, 819, 1657)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val mask = Path()
        val before = mutableListOf<Float>()
        val after = mutableListOf<Float>()
        var loss = -1
        var back = -1
        var wrong = 0
        var next = 0L
        val motion = if (motionModel != null) MotionReplay(center = true) else null
        val reference = if (motionModel != null) MotionReplay(center = false) else null
        var sx = 0f
        var sy = 0f
        var lastX = Float.NaN
        var lastY = Float.NaN
        val searchX = SearchMotion()
        val searchY = SearchMotion()
        val localSearch = LocalSearch()
        val inference = mutableListOf<Float>()
        var missed = 0
        var offTarget = 0
        var longestLoss = 0
        var streak = 0
        var misses = 0
        try {
            for (i in 0..130) {
                // Reversals at both ends and camera bursts advancing two frames at once.
                val sample = (i - 10).coerceAtLeast(0).let { if (it % 12 == 2) it - 1 else it }
                val phase = sample % 24
                val turn = when {
                    phase < 6 -> phase
                    phase < 18 -> 12 - phase
                    else -> phase - 24
                }
                val cx = when {
                    turns -> 384f + turn * 35f
                    motion == null -> if (i < 50) 205f + i * 4f else 405f - (i - 70).coerceAtLeast(0) * 3f
                    i < 36 -> 344f + 3f * i
                    i < 48 -> 452f
                    i < 72 -> 452f - 6f * (i - 48)
                    i < 96 -> 308f + 5f * (i - 72)
                    i < 107 -> 428f - 4f * (i - 96)
                    else -> 384f
                }
                val cy = when {
                    turns -> 216f + 73f * kotlin.math.sin(sample * .38f)
                    motion == null -> 180f + min(i, 50) + (i - 70).coerceAtLeast(0) * .45f
                    diagonal -> 216f + 35f * kotlin.math.sin(i * .16f)
                    else -> 216f
                }
                val w = if (turns) 46f else 106f + min(i, 50) * .28f
                val h = w * crop.height() / crop.width()
                val target = RectF(cx - w/2, cy - h/2, cx + w/2, cy + h/2)
                val visible = motion != null || i !in 50..69
                val pan = min(i, 130 - i)
                val canvas = gpu.surface.lockCanvas(null)
                canvas.drawColor(0xff121212.toInt())
                canvas.drawBitmap(photo, Rect(pan, 360, pan + 1120, 990), roi, paint)
                if (visible) canvas.withSave {
                    mask.reset()
                    mask.addRoundRect(target, 18f, 18f, Path.Direction.CW)
                    clipPath(mask)
                    drawBitmap(photo, crop, target, paint)
                }
                // Reproduce a previous-frame green bracket in the captured image.
                val eraseBox = lastBox?.let {
                    if (overlay == null) return@let null
                    overlay.updateTracking(RectF(it.left * 3, it.top * 3, it.right * 3, it.bottom * 3), 1f, "")
                    canvas.withScale(1f / 3, 1f / 3) { overlay.draw(this) }
                    RectF(it.left / gpu.width, it.top / gpu.height, it.right / gpu.width, it.bottom / gpu.height)
                }
                gpu.surface.unlockCanvasAndPost(canvas)
                check(available.tryAcquire(1, TimeUnit.SECONDS))
                gpu.updateFrame()
                if (i == 0) {
                    check(tracker.initFromGpu(gpu, target, roi))
                    if (motion != null && !priorPrediction) localSearch.select(gpu, target)
                    motion?.guard?.select((cx - roi.left) / roi.width(), .5f, w / roi.width(), h / roi.height())
                    reference?.guard?.select((cx - roi.left) / roi.width(), .5f, w / roi.width(), h / roi.height())
                    // Match TrackerService: the bracket appears on the first model result.
                    lastBox = null
                    next = System.nanoTime()
                } else {
                    val frameTime = i * 50_000_000L
                    val res = if (motion != null && !priorPrediction) localSearch.track(
                        tracker, gpu, roi, eraseBox, 12f, misses, 1f,
                        searchX.predict(frameTime, 0f), searchY.predict(frameTime, 0f), false,
                        searchX.searchOffset(frameTime), searchY.searchOffset(frameTime)
                    ) else tracker.trackFromGpu(gpu, roi, eraseBox, 12f,
                        searchScaleMul = if (misses > 0) 1.30f else 1f,
                        predDx = if (priorPrediction) sx * .70f else searchX.predict(frameTime, 0f),
                        predDy = if (priorPrediction) sy * .70f else searchY.predict(frameTime, 0f))
                    if (res != null) lastBox = res.box.takeIf { res.score > 0f }
                    if (res != null && (motion != null || res.score > 0)) {
                        val d = kotlin.math.hypot(res.box.centerX() - cx, res.box.centerY() - cy)
                        if (motion != null) {
                            inference += res.inferMs
                            if (turns) {
                                if (res.score < .34f) missed++ else if (d > w * .45f) offTarget++
                                streak = if (res.score < .34f || d > w * .45f) streak + 1 else 0
                                longestLoss = maxOf(streak, longestLoss)
                            }
                            misses = if (res.score < .34f) misses + 1 else 0
                            if (res.score >= .34f) {
                                searchX.observe(res.box.centerX(), frameTime)
                                searchY.observe(res.box.centerY(), frameTime)
                                val k = if (res.score >= .55f) .52f else .35f
                                if (lastX.isFinite()) {
                                    sx += (res.box.centerX() - lastX - sx) * k
                                    sy += (res.box.centerY() - lastY - sy) * k
                                }
                                lastX = res.box.centerX()
                                lastY = res.box.centerY()
                            } else {
                                searchX.miss()
                                searchY.miss()
                                sx *= .8f
                                sy *= .8f
                            }
                            val x = (res.box.centerX() - roi.left) / roi.width()
                            val y = if (turns) (res.box.centerY() - roi.top) / roi.height() else .5f
                            motion.observe(i, x, y, res.score, d, localSearch.confirmedMotion)
                            reference?.observe(i, x, y, res.score, d, localSearch.confirmedMotion)
                        } else if (i < 50) before += d
                        else if (!visible) wrong++
                        else {
                            after += d
                            if (back < 0 && d < 20f) back = i
                        }
                    } else if (!visible && res != null && loss < 0) loss = i
                    check(tracker !is MimoTracker || !tracker.failed)
                }
                next = maxOf(System.nanoTime(), next + if (motion == null) 16_666_667L else 50_000_000L)
                val delay = next - System.nanoTime()
                if (delay > 0) Thread.sleep(delay / 1_000_000, (delay % 1_000_000).toInt())
            }
        } finally {
            (tracker as? MimoTracker)?.stop()
            gpu.release()
            photo.recycle()
        }
        if (motion != null) {
            val sorted = inference.drop(5).sorted()
            if (turns) {
                check(inference.size == 130 && missed <= 6 && offTarget <= 1 && longestLoss <= 3) {
                    "frames=${inference.size} missed=$missed offTarget=$offTarget longestLoss=$longestLoss"
                }
            }
            check(sorted.isNotEmpty())
            return "p50Ms=${sorted[sorted.size / 2]} p95Ms=${sorted[sorted.size * 95 / 100]} " +
                "${motion.stats()} reference=[${reference?.stats()}]" +
                if (turns) " missed=$missed offTarget=$offTarget longestLoss=$longestLoss" else ""
        }
        val stats = "before=${before.size}/49 avg=${before.average()} loss=$loss hiddenBoxes=$wrong " +
            "relock=$back after=${after.size}/61 avg=${after.average()}"
        check(before.size >= 32 && before.average() < 15 && loss in 50..56 && wrong <= 4 &&
            back in 70..90 && after.size >= 35 && after.average() < 15) { stats }
        return stats
    }

    /** Real tracker on a deterministic 20 Hz path, with no Bluetooth or motor access. */
    private class MotionReplay(private val center: Boolean) {
        val guard = VotStartGuard()
        val response = TrackingResponse()
        var velocity = 0f
        private var lastX = Float.NaN
        private var lastCommand = .5f
        private var lastDelta = 0f
        private var roughness = 0f
        private var maxStep = 0f
        private var error = 0f
        private var boxes = 0
        private var stops = 0
        private var sent = 0
        private var peak = 0f

        fun observe(i: Int, x: Float, y: Float, score: Float, distance: Float, confirmed: Boolean) {
            val t = i * 50_000_000L
            boxes++
            error += distance
            if (score >= .34f) {
                if (lastX.isFinite()) velocity += ((x - lastX) / .05f - velocity) * .52f
                lastX = x
                response.update(x, velocity, t, 12_000_000L, score, boxes, 2, 2, pan = true, center = center)
            }
            when (val action = guard.update(t, x, y, score, 1, response.command, .5f, confirmed)) {
                VotStartGuard.Action.SEND -> sent++
                VotStartGuard.Action.SKIP -> return
                VotStartGuard.Action.STOP, VotStartGuard.Action.WAIT -> {
                    if (action == VotStartGuard.Action.STOP) stops++
                    lastX = Float.NaN
                    velocity = 0f
                    response.reset()
                }
            }
            val delta = guard.x - lastCommand
            roughness += abs(delta - lastDelta)
            maxStep = maxOf(maxStep, abs(delta))
            peak = maxOf(peak, abs(guard.x - .5f))
            lastCommand = guard.x
            lastDelta = delta
        }

        fun stats(): String {
            val result = "boxes=$boxes meanErrorPx=${error / boxes} sent=$sent stops=$stops peak=$peak " +
                "meanAbsSecondDiff=${roughness / boxes} maxStep=$maxStep"
            check(boxes >= 120 && sent >= 100 && peak > .09f && error / boxes < 16f) { result }
            return result
        }
    }
}
