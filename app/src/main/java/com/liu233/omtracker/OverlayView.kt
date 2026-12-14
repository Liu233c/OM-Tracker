package com.liu233.omtracker

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Hardware-accelerated GPU overlay (no LAYER_TYPE_SOFTWARE!).
 * Uses crisp dual-stroke (soft dark halo + bright foreground) instead of software setShadowLayer.
 */
class OverlayView(ctx: Context) : View(ctx) {

    fun interface OnBoxSelectedListener {
        fun onBoxSelected(screenRect: RectF?)
    }

    private val density = ctx.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    // Image 1: Mimo drag-selection white rounded rectangle (halo + crisp white)
    private val dragHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(4.6f)
        color = Color.argb(90, 0, 0, 0)
    }
    private val dragStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.4f)
        color = Color.WHITE
    }

    // Image 2: Mimo locked 4 rounded corner brackets (halo + bright green/yellow/red)
    private val bracketHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(5.8f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(85, 0, 0, 0)
    }
    private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3.4f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#34C759")
    }

    // Subtle HUD badge in Xiaomi top black bar
    private val hudBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(145, 16, 16, 16)
    }
    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 240, 240, 240)
        textSize = dp(10.5f)
        typeface = Typeface.MONOSPACE
    }

    private val hintBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(175, 20, 20, 20)
    }
    private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(13f)
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    // Tap-to-Track candidate proposal styling (subtle translucent box + center target dot)
    private val candBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
        color = Color.argb(170, 255, 255, 255)
    }
    private val candDotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(130, 0, 0, 0)
    }
    private val candDotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.0f)
        color = Color.argb(235, 255, 255, 255)
    }
    private val candDotCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#34C759")
    }

    // Reusable drawing geometry (zero allocations in onDraw!)
    private val bracketPath = Path()
    private val arcRect = RectF()
    private val dragRect = RectF()
    private val viewfinderRect = RectF()
    private val hudRect = RectF()
    private val bannerRect = RectF()
    private val trackBoxBuf = RectF()

    private var boxListener: OnBoxSelectedListener? = null
    private var selectMode = false
    @Volatile private var isDragging = false
    val isUserDragging: Boolean get() = isDragging
    private var downX = 0f
    private var downY = 0f

    private var hasTrackBox = false
    private var trackScore = 0f
    private var hudLine = "待机 · 点击下方「框选」锁定目标"
    private var hudRotationDeg = 0f
    private val candidateBoxes = ArrayList<RectF>()

    fun setCandidateBoxes(boxes: List<RectF>) {
        candidateBoxes.clear()
        for (b in boxes) candidateBoxes.add(RectF(b))
        postInvalidate()
    }

    fun setHudRotation(deg: Float) {
        if (hudRotationDeg != deg) {
            hudRotationDeg = deg
            postInvalidate()
        }
    }

    fun setOnBoxSelectedListener(l: OnBoxSelectedListener?) {
        boxListener = l
    }

    fun setViewfinderRect(vf: RectF) {
        viewfinderRect.set(vf)
        postInvalidate()
    }

    fun setSelectMode(enabled: Boolean) {
        selectMode = enabled
        isDragging = false
        dragRect.setEmpty()
        if (!enabled) candidateBoxes.clear()
        postInvalidate()
    }

    fun updateTracking(box: RectF?, score: Float, hud: String?) {
        if (box == null) {
            hasTrackBox = false
        } else {
            trackBoxBuf.set(box)
            hasTrackBox = true
        }
        trackScore = score
        if (hud != null) hudLine = hud
        postInvalidate()
    }

    fun updateHud(hud: String?) {
        if (hud != null) hudLine = hud
        postInvalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!selectMode) return false
        val vfTop = if (viewfinderRect.isEmpty) 0f else viewfinderRect.top
        val vfBottom = if (viewfinderRect.isEmpty) height.toFloat() else viewfinderRect.bottom
        val ex = event.x.coerceIn(0f, width.toFloat())
        val ey = event.y.coerceIn(vfTop, vfBottom)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ex
                downY = ey
                dragRect.set(downX, downY, downX, downY)
                isDragging = true
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging) {
                    dragRect.set(min(downX, ex), min(downY, ey), max(downX, ex), max(downY, ey))
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    isDragging = false
                    selectMode = false
                    val chosen = RectF(dragRect)
                    dragRect.setEmpty()
                    val isDragBox = chosen.width() >= dp(10f) && chosen.height() >= dp(10f)
                    val tapHit = if (!isDragBox && event.actionMasked == MotionEvent.ACTION_UP) {
                        findTappedCandidate(ex, ey)
                    } else {
                        null
                    }
                    candidateBoxes.clear()
                    invalidate()
                    when {
                        isDragBox -> boxListener?.onBoxSelected(chosen)
                        tapHit != null -> boxListener?.onBoxSelected(tapHit)
                        else -> boxListener?.onBoxSelected(null)
                    }
                }
                return true
            }
        }
        return false
    }

    private fun findTappedCandidate(x: Float, y: Float): RectF? {
        val slop = dp(12f)
        var best: RectF? = null
        var bestArea = Float.MAX_VALUE
        for (c in candidateBoxes) {
            if (x >= c.left - slop && x <= c.right + slop && y >= c.top - slop && y <= c.bottom + slop) {
                val area = c.width() * c.height()
                if (area < bestArea) {
                    bestArea = area
                    best = RectF(c)
                }
            }
        }
        return best
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val vfTop = if (viewfinderRect.isEmpty) height * 0.125f else viewfinderRect.top

        // Subtle HUD pill placed inside Xiaomi top black bar (or rotated on side edge in landscape)
        val tw = hudTextPaint.measureText(hudLine)
        val padH = dp(10f)
        val hudH = dp(22f)
        if (hudRotationDeg == 0f) {
            val hudBottom = max(dp(58f), vfTop - dp(6f))
            val hudTop = hudBottom - hudH
            val hudLeft = max(dp(10f), (w - tw) * 0.5f - padH)
            hudRect.set(hudLeft, hudTop, min(w - dp(10f), hudLeft + tw + padH * 2), hudBottom)
            canvas.drawRoundRect(hudRect, dp(11f), dp(11f), hudBgPaint)
            val fm = hudTextPaint.fontMetrics
            val textY = hudRect.centerY() - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(hudLine, hudRect.left + padH, textY, hudTextPaint)
        } else {
            canvas.save()
            val cx = if (hudRotationDeg < 0f) w - dp(18f) else dp(18f)
            val cy = height * 0.44f
            canvas.translate(cx, cy)
            canvas.rotate(hudRotationDeg)
            val halfW = min(height * 0.34f, tw * 0.5f + padH)
            hudRect.set(-halfW, -hudH * 0.5f, halfW, hudH * 0.5f)
            canvas.drawRoundRect(hudRect, dp(11f), dp(11f), hudBgPaint)
            val fm = hudTextPaint.fontMetrics
            canvas.drawText(hudLine, hudRect.left + padH, -(fm.ascent + fm.descent) * 0.5f, hudTextPaint)
            canvas.restore()
        }

        // Image 1: Mimo drag-selection white rounded box + Tap-to-Track candidate dots
        if (selectMode) {
            val bannerTop = vfTop + dp(14f)
            val hintMsg = if (candidateBoxes.isNotEmpty()) {
                "点击圆点快速锁定，或拖动框选任意目标"
            } else {
                "拖动框选任意目标"
            }
            val bannerHalfW = min(w * 0.46f, hintTextPaint.measureText(hintMsg) * 0.5f + dp(18f))
            bannerRect.set(w * 0.5f - bannerHalfW, bannerTop, w * 0.5f + bannerHalfW, bannerTop + dp(32f))
            canvas.drawRoundRect(bannerRect, dp(16f), dp(16f), hintBgPaint)
            val hfm = hintTextPaint.fontMetrics
            canvas.drawText(hintMsg, w * 0.5f, bannerRect.centerY() - (hfm.ascent + hfm.descent) * 0.5f, hintTextPaint)

            if (!isDragging && candidateBoxes.isNotEmpty()) {
                for (c in candidateBoxes) {
                    val cr = min(dp(12f), min(c.width(), c.height()) * 0.22f)
                    canvas.drawRoundRect(c, cr, cr, candBoxPaint)
                    val cx = c.centerX()
                    val cy = c.centerY()
                    canvas.drawCircle(cx, cy, dp(11f), candDotHaloPaint)
                    canvas.drawCircle(cx, cy, dp(9.5f), candDotRingPaint)
                    canvas.drawCircle(cx, cy, dp(4.0f), candDotCorePaint)
                }
            }

            if (isDragging && !dragRect.isEmpty) {
                val r = min(dp(14f), min(dragRect.width(), dragRect.height()) * 0.25f)
                canvas.drawRoundRect(dragRect, r, r, dragHaloPaint)
                canvas.drawRoundRect(dragRect, r, r, dragStrokePaint)
            }
        }

        // Image 2: Mimo locked 4 rounded corner brackets (GPU hardware accelerated)
        if (hasTrackBox && !trackBoxBuf.isEmpty) {
            bracketPaint.color = when {
                trackScore >= 0.45f -> Color.parseColor("#34C759")
                trackScore >= 0.28f -> Color.parseColor("#FFD600")
                else -> Color.parseColor("#FF5252")
            }
            drawRoundedBrackets(canvas, trackBoxBuf)
        }
    }

    private fun drawRoundedBrackets(canvas: Canvas, r: RectF) {
        val minDim = min(r.width(), r.height())
        val radius = min(dp(14f), minDim * 0.24f)
        val armX = min(dp(22f), r.width() * 0.32f).coerceAtLeast(radius + dp(2f))
        val armY = min(dp(22f), r.height() * 0.32f).coerceAtLeast(radius + dp(2f))
        val d = radius * 2f

        bracketPath.reset()

        // Top-left
        bracketPath.moveTo(r.left, r.top + armY)
        bracketPath.lineTo(r.left, r.top + radius)
        arcRect.set(r.left, r.top, r.left + d, r.top + d)
        bracketPath.arcTo(arcRect, 180f, 90f)
        bracketPath.lineTo(r.left + armX, r.top)

        // Top-right
        bracketPath.moveTo(r.right - armX, r.top)
        bracketPath.lineTo(r.right - radius, r.top)
        arcRect.set(r.right - d, r.top, r.right, r.top + d)
        bracketPath.arcTo(arcRect, 270f, 90f)
        bracketPath.lineTo(r.right, r.top + armY)

        // Bottom-right
        bracketPath.moveTo(r.right, r.bottom - armY)
        bracketPath.lineTo(r.right, r.bottom - radius)
        arcRect.set(r.right - d, r.bottom - d, r.right, r.bottom)
        bracketPath.arcTo(arcRect, 0f, 90f)
        bracketPath.lineTo(r.right - armX, r.bottom)

        // Bottom-left
        bracketPath.moveTo(r.left + armX, r.bottom)
        bracketPath.lineTo(r.left + radius, r.bottom)
        arcRect.set(r.left, r.bottom - d, r.left + d, r.bottom)
        bracketPath.arcTo(arcRect, 90f, 90f)
        bracketPath.lineTo(r.left, r.bottom - armY)

        canvas.drawPath(bracketPath, bracketHaloPaint)
        canvas.drawPath(bracketPath, bracketPaint)
    }
}
