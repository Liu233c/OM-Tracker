package com.liu233.omtracker

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

class TrackerService : Service(), GimbalBleClient.Listener {
    companion object {
        const val EXTRA_RESULT_CODE   = "result_code"
        const val EXTRA_RESULT_DATA   = "result_data"
        const val EXTRA_MODEL_TYPE    = "model_type"
        const val EXTRA_TRACK_SPEED   = "track_speed"   // 0=柔和, 1=标准, 2=灵敏
        const val EXTRA_SCENE_PRESET  = "scene_preset"  // 0=柔和稳拍, 1=日常人像, 2=运动敏捷, 3=精细小目标
        const val EXTRA_USE_NPU       = "use_npu"
        const val EXTRA_USE_DEEP_REID = "use_deep_reid"
        const val EXTRA_RECORD_ECO    = "record_eco"

        private const val CAMERA_PKG = "com.android.camera"
        private val IGNORED_TRANSIENT_PKGS = setOf(
            "com.android.systemui",
            "com.miui.securitycenter",
            "com.lbe.security.miui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.liu233.omtracker"
        )
        private const val CHANNEL_ID = "omse_tracker_ch"
        private const val NOTIF_ID = 101

        // Calibrated from Xiaomi 14 System Camera 9:16 video UI (Image 3):
        // Top black bar: 0%..12.5%, Viewfinder: 12.5%..92.5%, Bottom black bar: 92.5%..100%
        private const val VF_TOP_FRAC = 0.125f
        private const val VF_BOTTOM_FRAC = 0.925f

        private val AXIS_NAMES = arrayOf("自动", "竖A", "竖B", "横A", "横B")
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var ble: GimbalBleClient
    private lateinit var visionThread: HandlerThread
    private lateinit var visionHandler: Handler
    private lateinit var redetectThread: HandlerThread
    private lateinit var redetectHandler: Handler

    private var overlayView: OverlayView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var selectOverlayView: OverlayView? = null
    private var controlBar: LinearLayout? = null
    private var barParams: WindowManager.LayoutParams? = null
    private var btnSelect: TextView? = null
    private var btnStop: TextView? = null
    private var btnModel: TextView? = null
    private var btnAxis: TextView? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var gpuCapture: GpuFrameCapture? = null

    private var screenW = 1200
    private var screenH = 2670
    private var capW = 900
    private var capH = 2002
    private var asyncW = 450
    private var asyncH = 1001
    private var scaleX = 1f
    private var scaleY = 1f
    private val vfScreenRect = RectF()
    private val vfCapRect = RectF()
    private val vfAsyncRect = RectF()
    private val lastDrawnNormBox = RectF()

    @Volatile private var tracker: VisualTracker? = null
    @Volatile private var yoloDetector: YoloReDetector? = null
    @Volatile private var deepReId: DeepReIdMatcher? = null
    @Volatile private var activeBackendTag = "CPU"
    @Volatile private var modelType = "person" // "vit", "nano", "person" (YOLO+Vit)
    @Volatile private var trackSpeedLevel = 2  // 0=柔和, 1=标准, 2=灵敏
    @Volatile private var scenePreset = 2      // 0=柔和稳拍, 1=日常人像, 2=运动敏捷, 3=精细小目标
    @Volatile private var useNpu = true
    @Volatile private var useDeepReId = true
    @Volatile private var recordEcoMode = false
    @Volatile private var axisMode = 0 // 0=自动, 1=竖屏A, 2=竖屏B, 3=横屏A, 4=横屏B
    @Volatile private var detectedAxis = 1 // 1=竖屏A, 2=竖屏B, 3=横屏A, 4=横屏B
    @Volatile private var isLandscapePhysical = false
    @Volatile private var pendingInitScreenBox: RectF? = null
    @Volatile private var trackingActive = false
    @Volatile private var trackingSessionId = 0
    @Volatile private var overlaysVisible = true

    private var lostFrames = 0
    private var goodFramesCount = 0
    private var gridScanCursor = 0
    private var redetectPendingBox: RectF? = null
    private var redetectHits = 0
    private var initCapW = 60f
    private var initCapH = 60f
    private var lastGoodCapCx = 0f
    private var lastGoodCapCy = 0f
    @Volatile private var initYoloClassId = -1
    private var lastVotSendNs = 0L
    private var lastTrackFrameNs = 0L
    private var lastHudUpdateNs = 0L
    private var lastRoiDetectNs = 0L
    private var cachedHud = ""
    private var fpsWindowStartNs = 0L
    private var fpsCounter = 0
    private var currentFps = 0f

    // Reusable buffers (zero per-frame allocation)
    private val lastDrawnCapBox = RectF()
    private val smoothedDisplayBox = RectF()
    private val screenBoxBuf = RectF()
    private var asyncFrameBuf: ByteBuffer? = null
    private var asyncRowStride = 0
    private var asyncPixelStride = 0
    private val redetectBusy = AtomicBoolean(false)
    @Volatile private var asyncRedetectResult: VisualTracker.Result? = null
    @Volatile private var asyncYoloAssistBox: RectF? = null

    private var lastDetectedPkg: String? = CAMERA_PKG
    private var nonCameraStreak = 0
    private var serviceStartMs = 0L

    private val appearance = AppearanceMatcher()
    // Ultra-low-latency filter for gimbal 0x23/0x09 (avoids phase lag in OM SE firmware PID!)
    private val gCx = OneEuroFilter(3.2f, 0.06f, 1.0f)
    private val gCy = OneEuroFilter(3.2f, 0.06f, 1.0f)
    // Smooth visual-only filter for on-screen green box display
    private val dCx = OneEuroFilter(1.5f, 0.018f, 1.0f)
    private val dCy = OneEuroFilter(1.5f, 0.018f, 1.0f)
    private val dW  = OneEuroFilter(0.7f, 0.004f, 1.0f)
    private val dH  = OneEuroFilter(0.7f, 0.004f, 1.0f)

    private val fgMonitorTask = object : Runnable {
        override fun run() {
            // Run UsageStatsManager Binder IPC on background thread so UI/overlay never stutters!
            redetectHandler.post { checkCameraForeground() }
            uiHandler.postDelayed(this, 600)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ble = GimbalBleClient.get(this)
        ble.addListener(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        visionThread = HandlerThread("VisionTrack", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        visionHandler = Handler(visionThread.looper)
        redetectThread = HandlerThread("ReDetectWorker", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        redetectHandler = Handler(redetectThread.looper)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        if (dm.widthPixels != screenW || dm.heightPixels != screenH) {
            screenW = dm.widthPixels
            screenH = dm.heightPixels
            val ratio = if (screenW > 900) 900f / screenW else 1.0f
            capW = max(240, (screenW * ratio).roundToInt() and 1.inv())
            capH = max(240, (screenH * ratio).roundToInt() and 1.inv())
            asyncW = max(180, (capW / 2) and 1.inv())
            asyncH = max(180, (capH / 2) and 1.inv())
            scaleX = capW.toFloat() / screenW
            scaleY = capH.toFloat() / screenH
            val isScreenLand = screenW > screenH
            if (isScreenLand) {
                vfScreenRect.set(screenW * 0.08f, 0f, screenW * 0.88f, screenH.toFloat())
                vfCapRect.set(capW * 0.08f, 0f, capW * 0.88f, capH.toFloat())
                vfAsyncRect.set(asyncW * 0.08f, 0f, asyncW * 0.88f, asyncH.toFloat())
            } else {
                vfScreenRect.set(0f, screenH * VF_TOP_FRAC, screenW.toFloat(), screenH * VF_BOTTOM_FRAC)
                vfCapRect.set(0f, capH * VF_TOP_FRAC, capW.toFloat(), capH * VF_BOTTOM_FRAC)
                vfAsyncRect.set(0f, asyncH * VF_TOP_FRAC, asyncW.toFloat(), asyncH * VF_BOTTOM_FRAC)
            }
            overlayView?.setViewfinderRect(vfScreenRect)
            val dpi = dm.densityDpi
            visionHandler.post {
                gpuCapture?.release()
                val gc = GpuFrameCapture(capW, capH, visionHandler) { onGpuFrameAvailable() }
                gpuCapture = gc
                virtualDisplay?.resize(capW, capH, dpi)
                virtualDisplay?.surface = gc.surface
            }
        }
    }

    override fun onScanDevice(device: BluetoothDevice, name: String, rssi: Int, hasFff0: Boolean) {}
    override fun onStateChanged(state: String, ready: Boolean, mtu: Int) {}

    override fun onAttitude(yaw: Float, pitch: Float, roll: Float, mode: Int) {
        // Hysteresis around ±45° to detect gimbal portrait vs landscape smoothly
        val newLand = if (isLandscapePhysical) {
            abs(roll) < 53f || abs(roll) > 127f
        } else {
            abs(roll) < 37f || abs(roll) > 143f
        }
        val newDetected = when {
            !newLand && roll <= 0f -> 1 // 竖屏A (-90°)
            !newLand && roll > 0f  -> 2 // 竖屏B (+90°)
            newLand && abs(roll) < 90f -> 3 // 横屏A (0°)
            else -> 4 // 横屏B (±180°)
        }
        val changed = (newLand != isLandscapePhysical) || (newDetected != detectedAxis)
        isLandscapePhysical = newLand
        detectedAxis = newDetected
        if (changed) {
            uiHandler.post { applyBarOrientation() }
        }
    }

    private fun applyBarOrientation() {
        val bar = controlBar ?: return
        val effAxis = if (axisMode == 0) detectedAxis else axisMode
        val effLand = (effAxis == 3 || effAxis == 4)
        btnAxis?.text = if (axisMode == 0) {
            if (effLand) "横" else "竖"
        } else {
            AXIS_NAMES[axisMode]
        }

        // Keep floating bar strictly in place; rotate button content & HUD to match landscape upright
        val targetRot = when (effAxis) {
            3 -> -90f  // 横屏A (0°)
            4 -> 90f   // 横屏B (±180°)
            else -> 0f // 竖屏
        }
        overlayView?.setHudRotation(targetRot)
        for (i in 0 until bar.childCount) {
            val child = bar.getChildAt(i)
            if (child is TextView) {
                child.animate().rotation(targetRot).setDuration(200).start()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        startAsForeground()

        val resCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val resData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        intent.getStringExtra(EXTRA_MODEL_TYPE)?.let { modelType = it }
        trackSpeedLevel = intent.getIntExtra(EXTRA_TRACK_SPEED, 2).coerceIn(0, 2)
        scenePreset = intent.getIntExtra(EXTRA_SCENE_PRESET, 2).coerceIn(0, 3)
        useNpu = intent.getBooleanExtra(EXTRA_USE_NPU, true)
        useDeepReId = intent.getBooleanExtra(EXTRA_USE_DEEP_REID, true)
        recordEcoMode = intent.getBooleanExtra(EXTRA_RECORD_ECO, false)

        if (resData == null) {
            Toast.makeText(this, "未获得录屏授权", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        serviceStartMs = System.currentTimeMillis()
        lastDetectedPkg = CAMERA_PKG
        nonCameraStreak = 0
        setupCapture(resCode, resData)
        setupOverlays()
        loadTrackerAsync(modelType)

        // Launch Xiaomi System Camera AFTER foreground service & overlays are attached (prevents race!)
        uiHandler.postDelayed({ launchSystemCamera() }, 120L)

        uiHandler.removeCallbacks(fgMonitorTask)
        uiHandler.postDelayed(fgMonitorTask, 2000)
        return START_NOT_STICKY
    }

    private fun launchSystemCamera() {
        runCatching {
            val cam = packageManager.getLaunchIntentForPackage(CAMERA_PKG)
            if (cam != null) {
                cam.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(cam)
                return
            }
        }
    }

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "OM Tracker 取景框追踪", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val nb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val notif = nb
            .setContentTitle("OM Tracker 运行中")
            .setContentText("相机在前台时自动显示悬浮条，离开相机自动关闭追踪")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun hasUsageStatsPermission(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun checkCameraForeground() {
        if (!hasUsageStatsPermission()) return
        // Give the camera 2.5s to come to foreground right after launch
        if (System.currentTimeMillis() - serviceStartMs < 2500L) return

        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(now - 5000L, now)
        val ev = UsageEvents.Event()
        var latestPkg: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            val isResume = ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                @Suppress("DEPRECATION") (ev.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND)
            if (isResume && ev.packageName != null) {
                latestPkg = ev.packageName
            }
        }
        if (latestPkg != null && latestPkg !in IGNORED_TRANSIENT_PKGS) {
            lastDetectedPkg = latestPkg
        }
        val inCamera = (lastDetectedPkg == CAMERA_PKG)
        if (inCamera) {
            nonCameraStreak = 0
            if (!overlaysVisible) uiHandler.post { setOverlaysVisibility(true) }
        } else {
            nonCameraStreak++
            if (nonCameraStreak >= 3 && overlaysVisible) {
                uiHandler.post {
                    stopTrackingTarget()
                    setOverlaysVisibility(false)
                }
            }
        }
    }

    private fun setOverlaysVisibility(visible: Boolean) {
        overlaysVisible = visible
        val vis = if (visible) View.VISIBLE else View.GONE
        overlayView?.visibility = vis
        if (!visible) dismissSelectOverlay()
        controlBar?.visibility = vis
    }

    private fun setupCapture(resCode: Int, resData: Intent) {
        stopCapture()
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels
        screenH = dm.heightPixels

        // Dynamic capture width: 900px for crisp small-target detail, 640px in 4K record-eco mode (unless small-target preset)
        val targetCapW = if (recordEcoMode && scenePreset != 3) 640f else 900f
        val ratio = if (screenW > targetCapW) targetCapW / screenW else 1.0f
        capW = max(240, (screenW * ratio).roundToInt() and 1.inv())
        capH = max(240, (screenH * ratio).roundToInt() and 1.inv())
        asyncW = max(180, (capW / 2) and 1.inv())
        asyncH = max(180, (capH / 2) and 1.inv())
        scaleX = capW.toFloat() / screenW
        scaleY = capH.toFloat() / screenH

        // Viewfinder ROI based on Xiaomi 14 9:16 video layout
        vfScreenRect.set(0f, screenH * VF_TOP_FRAC, screenW.toFloat(), screenH * VF_BOTTOM_FRAC)
        vfCapRect.set(0f, capH * VF_TOP_FRAC, capW.toFloat(), capH * VF_BOTTOM_FRAC)
        vfAsyncRect.set(0f, asyncH * VF_TOP_FRAC, asyncW.toFloat(), asyncH * VF_BOTTOM_FRAC)

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpm.getMediaProjection(resCode, resData)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, uiHandler)
        }

        val dpi = dm.densityDpi
        // Create EGL/SurfaceTexture on VisionTrack thread so VirtualDisplay outputs directly into GPU VRAM!
        visionHandler.post {
            gpuCapture?.release()
            val gc = GpuFrameCapture(capW, capH, visionHandler) { onGpuFrameAvailable() }
            gpuCapture = gc
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "OmSeViewfinder",
                capW, capH, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                gc.surface, null, visionHandler
            )
        }
    }

    private fun stopCapture() {
        virtualDisplay?.release(); virtualDisplay = null
        visionHandler.post {
            gpuCapture?.release()
            gpuCapture = null
        }
        mediaProjection?.stop(); mediaProjection = null
    }

    private fun setupOverlays() {
        removeOverlays()
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }

        // Permanent pass-through drawing overlay (never toggles FLAG_NOT_TOUCHABLE -> 100% reliable on HyperOS)
        overlayView = OverlayView(this).apply {
            setViewfinderRect(vfScreenRect)
        }

        overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        wm.addView(overlayView, overlayParams)

        // Camera-native rounded glass pill, centered in bottom black bar
        val d = resources.displayMetrics.density
        val barBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 24f * d
            setColor(Color.argb(218, 20, 20, 20))
            setStroke((1f * d).roundToInt(), Color.argb(46, 255, 255, 255))
        }

        controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            background = barBg
            val ph = (8 * d).roundToInt()
            val pv = (5 * d).roundToInt()
            setPadding(ph, pv, ph, pv)
        }

        val dragHandle = DragHandleView(this).apply {
            layoutParams = LinearLayout.LayoutParams((22 * d).roundToInt(), (36 * d).roundToInt()).apply {
                marginEnd = (2 * d).roundToInt()
            }
            setOnTouchListener(object : View.OnTouchListener {
                var initX = 0; var initY = 0
                var downX = 0f; var downY = 0f
                override fun onTouch(v: View, e: MotionEvent): Boolean {
                    val bp = barParams ?: return false
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            initX = bp.x; initY = bp.y
                            downX = e.rawX; downY = e.rawY
                            return true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            bp.x = initX + (e.rawX - downX).roundToInt()
                            bp.y = initY - (e.rawY - downY).roundToInt()
                            wm.updateViewLayout(controlBar, bp)
                            return true
                        }
                    }
                    return false
                }
            })
        }
        controlBar!!.addView(dragHandle)

        btnSelect = makePillItem("框选", Color.WHITE, true).apply {
            setOnClickListener {
                openSelectOverlay()
            }
        }
        controlBar!!.addView(btnSelect)

        btnStop = makePillItem("停止", Color.argb(110, 255, 255, 255), false).apply {
            setOnClickListener { stopTrackingTarget() }
        }
        controlBar!!.addView(btnStop)

        val btnCenter = makePillItem("回中", Color.WHITE, false).apply {
            setOnClickListener {
                ble.sendReturnCenter()
                overlayView?.updateHud("云台回中（保持当前模式 M${ble.workMode}）")
            }
        }
        controlBar!!.addView(btnCenter)

        controlBar!!.addView(makeDivider())

        btnModel = makePillItem(modelShortLabel(modelType), Color.WHITE, true).apply {
            setOnClickListener {
                modelType = when (modelType) {
                    "vit" -> "nano"
                    "nano" -> "person"
                    else -> "vit"
                }
                text = modelShortLabel(modelType)
                stopTrackingTarget()
                loadTrackerAsync(modelType)
            }
        }
        controlBar!!.addView(btnModel)

        btnAxis = makePillItem(if (isLandscapePhysical) "横" else "竖", Color.argb(220, 255, 255, 255), true).apply {
            setOnClickListener {
                axisMode = (axisMode + 1) % AXIS_NAMES.size
                applyBarOrientation()
            }
        }
        controlBar!!.addView(btnAxis)

        val btnClose = makePillItem("×", Color.argb(170, 255, 255, 255), false).apply {
            textSize = 15f
            setOnClickListener {
                stopTrackingTarget()
                stopSelf()
            }
        }
        controlBar!!.addView(btnClose)

        barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 0
            y = (14 * d).roundToInt()
        }
        wm.addView(controlBar, barParams)
        overlaysVisible = true
        applyBarOrientation()
    }

    private fun makePillItem(label: String, textColor: Int, chipBg: Boolean): TextView {
        val d = resources.displayMetrics.density
        val cell = (36 * d).roundToInt()
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            maxLines = 1
            setTextColor(textColor)
            gravity = Gravity.CENTER
            if (chipBg) {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(38, 255, 255, 255))
                }
            }
            layoutParams = LinearLayout.LayoutParams(cell, cell).apply {
                val m = (2 * d).roundToInt()
                setMargins(m, 0, m, 0)
            }
        }
    }

    private fun makeDivider(): View {
        val d = resources.displayMetrics.density
        return View(this).apply {
            setBackgroundColor(Color.argb(50, 255, 255, 255))
            layoutParams = LinearLayout.LayoutParams((1 * d).roundToInt(), (14 * d).roundToInt()).apply {
                val m = (4 * d).roundToInt()
                setMargins(m, 0, m, 0)
            }
        }
    }

    private fun updateSelectHighlight(selecting: Boolean) {
        uiHandler.post {
            btnSelect?.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (selecting) Color.parseColor("#34C759") else Color.argb(38, 255, 255, 255))
            }
        }
    }

    private fun updateStopButtonState(active: Boolean) {
        uiHandler.post {
            btnStop?.setTextColor(if (active) Color.parseColor("#FF6B6B") else Color.argb(110, 255, 255, 255))
        }
    }

    private fun openSelectOverlay() {
        dismissSelectOverlay()
        if (trackingActive) {
            stopTrackingTarget()
        }
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }
        val sv = OverlayView(this).apply {
            setViewfinderRect(vfScreenRect)
            setSelectMode(true)
            setOnBoxSelectedListener { screenRect ->
                dismissSelectOverlay()
                if (screenRect != null) {
                    gCx.reset(); gCy.reset()
                    dCx.reset(); dCy.reset(); dW.reset(); dH.reset()
                    lastDrawnCapBox.setEmpty()
                    asyncRedetectResult = null
                    asyncYoloAssistBox = null
                    lostFrames = 0
                    updateStopButtonState(true)
                    // P0: Delay 90ms (~3 frames) so white selection box completely disappears from SurfaceFlinger before anchor capture!
                    val targetBox = RectF(screenRect)
                    uiHandler.postDelayed({
                        pendingInitScreenBox = targetBox
                        trackingActive = true
                    }, 90L)
                }
            }
        }
        val sp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        selectOverlayView = sv
        updateSelectHighlight(true)
        runCatching { wm.addView(sv, sp) }
    }

    private fun dismissSelectOverlay() {
        updateSelectHighlight(false)
        selectOverlayView?.let { runCatching { wm.removeView(it) } }
        selectOverlayView = null
    }

    private fun removeOverlays() {
        dismissSelectOverlay()
        overlayView?.let { runCatching { wm.removeView(it) } }; overlayView = null
        controlBar?.let { runCatching { wm.removeView(it) } }; controlBar = null
    }

    private fun modelShortLabel(type: String): String = when (type) {
        "nano" -> "Nano"
        "person" -> "Y+V"
        else -> "Vit"
    }

    private fun loadTrackerAsync(type: String) {
        overlayView?.updateHud("正在加载 ${modelShortLabel(type)}...")
        visionHandler.post {
            tracker?.close()
            tracker = null
            runCatching {
                when (type) {
                    "nano" -> {
                        val nt = NanoTrackTracker(this, useNpu)
                        tracker = nt
                        activeBackendTag = nt.backendTag
                    }
                    else -> {
                        val vt = VitTrackTracker(this, useNpu)
                        tracker = vt
                        activeBackendTag = vt.backendTag
                    }
                }
                if (yoloDetector == null) {
                    yoloDetector = YoloReDetector(this, useNpu)
                }
                if (useDeepReId && deepReId == null) {
                    redetectHandler.post {
                        if (deepReId == null) {
                            deepReId = DeepReIdMatcher(this, useNpu)
                        }
                    }
                }
                overlayView?.updateHud("${modelShortLabel(type)}[$activeBackendTag] 就绪 · 点「框选」锁定目标")
            }.onFailure { e ->
                overlayView?.updateHud("模型加载失败: ${e.message}")
            }
        }
    }

    private fun stopTrackingTarget() {
        val wasActive = trackingActive
        trackingSessionId++
        trackingActive = false
        pendingInitScreenBox = null
        asyncRedetectResult = null
        asyncYoloAssistBox = null
        lastDrawnCapBox.setEmpty()
        lostFrames = 0
        goodFramesCount = 0
        redetectPendingBox = null
        redetectHits = 0
        initYoloClassId = -1
        appearance.reset()
        deepReId?.reset()
        dismissSelectOverlay()
        updateStopButtonState(false)
        overlayView?.updateTracking(null, 0f, "${modelShortLabel(modelType)} 待机 · ${AXIS_NAMES[axisMode]}")
        if (wasActive) {
            visionHandler.post {
                repeat(5) {
                    ble.sendVotBox(false, 0.5f, 0.5f, 0.2f, 0.2f)
                    runCatching { Thread.sleep(25) }
                }
            }
        }
    }

    private fun readAsyncSnapshotFromGpu(gpu: GpuFrameCapture): ByteBuffer {
        val needed = asyncW * asyncH * 4
        var dst = asyncFrameBuf
        if (dst == null || dst.capacity() < needed) {
            dst = ByteBuffer.allocateDirect(needed)
            asyncFrameBuf = dst
        }
        gpu.readRegionRgba(0f, 0f, 1f, 1f, asyncW, asyncH, dst, null)
        asyncRowStride = asyncW * 4
        asyncPixelStride = 4
        return dst
    }

    private fun capToAsync(r: RectF): RectF {
        val sx = asyncW.toFloat() / capW
        val sy = asyncH.toFloat() / capH
        return RectF(r.left * sx, r.top * sy, r.right * sx, r.bottom * sy)
    }

    private fun asyncToCap(r: RectF): RectF {
        val sx = capW.toFloat() / asyncW
        val sy = capH.toFloat() / asyncH
        return RectF(r.left * sx, r.top * sy, r.right * sx, r.bottom * sy)
    }

    private fun autoDetectViewfinderBounds(buf: ByteBuffer, w: Int, h: Int, rowStride: Int, pixelStride: Int) {
        if (screenW > screenH) return
        val sampleCols = intArrayOf(w / 5, w * 2 / 5, w * 3 / 5, w * 4 / 5)
        fun rowAvgLuma(y: Int): Float {
            val rowOff = y * rowStride
            var sum = 0f
            for (x in sampleCols) {
                val p = rowOff + x * pixelStride
                sum += (buf.get(p).toInt() and 0xFF) +
                    (buf.get(p + 1).toInt() and 0xFF) +
                    (buf.get(p + 2).toInt() and 0xFF)
            }
            return sum / (sampleCols.size * 3f)
        }

        var topY = (h * VF_TOP_FRAC).toInt()
        for (y in (h * 0.06f).toInt()..(h * 0.30f).toInt() step 3) {
            if (rowAvgLuma(y) > 14f) { topY = y; break }
        }
        var botY = (h * VF_BOTTOM_FRAC).toInt()
        for (y in (h * 0.94f).toInt() downTo (h * 0.65f).toInt() step 3) {
            if (rowAvgLuma(y) > 14f) { botY = y; break }
        }
        if (botY - topY >= h * 0.45f) {
            val topFrac = topY.toFloat() / h
            val botFrac = botY.toFloat() / h
            vfCapRect.set(0f, capH * topFrac, capW.toFloat(), capH * botFrac)
            vfAsyncRect.set(0f, asyncH * topFrac, asyncW.toFloat(), asyncH * botFrac)
            vfScreenRect.set(0f, screenH * topFrac, screenW.toFloat(), screenH * botFrac)
            overlayView?.setViewfinderRect(vfScreenRect)
        }
    }

    private fun onGpuFrameAvailable() {
        val gpu = gpuCapture ?: return
        gpu.updateFrame()
        val t = tracker ?: return
        if (!overlaysVisible) return

        val nowNs = System.nanoTime()

        if (!trackingActive && pendingInitScreenBox == null && nowNs - lastRoiDetectNs >= 2_500_000_000L) {
            lastRoiDetectNs = nowNs
            if (redetectBusy.compareAndSet(false, true)) {
                val snap = readAsyncSnapshotFromGpu(gpu)
                autoDetectViewfinderBounds(snap, asyncW, asyncH, asyncRowStride, asyncPixelStride)
                redetectBusy.set(false)
            }
            return
        }

        if (!trackingActive && pendingInitScreenBox == null) return

        val initScreen = pendingInitScreenBox
        if (initScreen != null) {
            pendingInitScreenBox = null
            val mySession = ++trackingSessionId
            val initCap = RectF(
                initScreen.left * scaleX,
                initScreen.top * scaleY,
                initScreen.right * scaleX,
                initScreen.bottom * scaleY
            )
            if (!t.initFromGpu(gpu, initCap, vfCapRect)) {
                trackingActive = false
                updateStopButtonState(false)
                overlayView?.updateTracking(null, 0f, "${t.name} 初始化失败")
                return
            }
            if (!trackingActive || trackingSessionId != mySession) return
            initCapW = initCap.width()
            initCapH = initCap.height()
            lastGoodCapCx = initCap.centerX()
            lastGoodCapCy = initCap.centerY()
            lastDrawnCapBox.set(initCap)
            lastDrawnNormBox.set(
                initScreen.left / screenW, initScreen.top / screenH,
                initScreen.right / screenW, initScreen.bottom / screenH
            )
            initYoloClassId = -1

            if (redetectBusy.compareAndSet(false, true)) {
                val snap = readAsyncSnapshotFromGpu(gpu)
                val initAsync = capToAsync(initCap)
                val yolo = yoloDetector
                val reid = if (useDeepReId) deepReId else null
                redetectHandler.post {
                    try {
                        if (trackingSessionId == mySession) {
                            appearance.init(snap, asyncW, asyncH, asyncRowStride, asyncPixelStride, initAsync)
                            if (reid != null && reid.isAvailable) {
                                reid.init(snap, asyncW, asyncH, asyncRowStride, asyncPixelStride, initAsync)
                            }
                            if (yolo != null && yolo.isAvailable) {
                                val dets = yolo.detect(snap, asyncRowStride, asyncPixelStride, vfAsyncRect, 0.25f)
                                var bestIou = 0.28f
                                var foundCls = -1
                                for (d in dets) {
                                    val ov = rectIou(initAsync, d.box)
                                    if (ov > bestIou) { bestIou = ov; foundCls = d.classId }
                                }
                                if (trackingSessionId == mySession) initYoloClassId = foundCls
                            }
                        }
                    } finally {
                        redetectBusy.set(false)
                    }
                }
            }

            lostFrames = 0
            goodFramesCount = 0
            gridScanCursor = 0
            redetectPendingBox = null
            redetectHits = 0
            asyncRedetectResult = null
            asyncYoloAssistBox = null
            fpsWindowStartNs = nowNs
            fpsCounter = 0
            overlayView?.updateTracking(initScreen, 1.0f, "${modelShortLabel(modelType)} 已锁定")
            return
        }

        if (!trackingActive) return
        val mySession = trackingSessionId

        if (recordEcoMode && (nowNs - lastTrackFrameNs < 44_000_000L)) return
        lastTrackFrameNs = nowNs

        fpsCounter++
        if (nowNs - fpsWindowStartNs >= 1_000_000_000L) {
            currentFps = fpsCounter * 1e9f / (nowNs - fpsWindowStartNs)
            fpsCounter = 0
            fpsWindowStartNs = nowNs
        }

        if (lostFrames > 8) {
            if (nowNs - lastVotSendNs >= 60_000_000L) {
                lastVotSendNs = nowNs
                ble.sendVotBox(false, 0.5f, 0.5f, 0.2f, 0.2f)
            }
            lastDrawnCapBox.setEmpty()
            lastDrawnNormBox.setEmpty()

            val found = asyncRedetectResult
            if (found != null) {
                asyncRedetectResult = null
                t.relock(found.box)
                gCx.reset(); gCy.reset()
                dCx.reset(); dCy.reset(); dW.reset(); dH.reset()
                lostFrames = 0
                redetectPendingBox = null
                redetectHits = 0
                lastDrawnCapBox.set(found.box)
                capToScreenInto(found.box, screenBoxBuf)
                overlayView?.updateTracking(screenBoxBuf, found.score, "${modelShortLabel(modelType)} 已重新找回")
                return
            }

            if (redetectBusy.compareAndSet(false, true)) {
                val snap = readAsyncSnapshotFromGpu(gpu)
                val curLost = lostFrames
                redetectHandler.post {
                    try {
                        if (trackingActive && trackingSessionId == mySession) {
                            val res = runHybridReDetection(t, snap, asyncRowStride, asyncPixelStride, curLost)
                            if (res != null && trackingActive && trackingSessionId == mySession) {
                                asyncRedetectResult = res
                            }
                        }
                    } finally {
                        redetectBusy.set(false)
                    }
                }
            }

            lostFrames++
            if (nowNs - lastHudUpdateNs >= 200_000_000L) {
                lastHudUpdateNs = nowNs
                val bleStr = if (ble.isReady) String.format(Locale.US, "Y%+.0f P%+.0f", ble.yaw, ble.pitch) else "BLE断"
                cachedHud = "${modelShortLabel(modelType)} 寻找目标中... · $bleStr"
            }
            overlayView?.updateTracking(null, 0f, cachedHud)
            return
        }

        // State: LOCKED or short COASTING — GPU zero-copy 256KB crop + shader bracket erasure!
        val searchMul = if (lostFrames > 0) 1.30f else 1.0f
        var res = t.trackFromGpu(
            gpu, vfCapRect,
            eraseNormBox = if (lastDrawnNormBox.isEmpty) null else lastDrawnNormBox,
            searchScaleMul = searchMul,
            anchorAppSim = 0.85f
        ) ?: return
        if (!trackingActive || trackingSessionId != mySession) return

        val yoloSnapBox = asyncYoloAssistBox
        if (yoloSnapBox != null && modelType == "person") {
            asyncYoloAssistBox = null
            if (rectIou(res.box, yoloSnapBox) >= 0.30f) {
                val fused = RectF(
                    res.box.left * 0.55f + yoloSnapBox.left * 0.45f,
                    res.box.top * 0.55f + yoloSnapBox.top * 0.45f,
                    res.box.right * 0.55f + yoloSnapBox.right * 0.45f,
                    res.box.bottom * 0.55f + yoloSnapBox.bottom * 0.45f
                )
                t.relock(fused)
                res = VisualTracker.Result(fused, kotlin.math.max(res.score, 0.80f), res.inferMs, res.peakMargin)
            }
        }

        if (res.score >= 0.34f) {
            lostFrames = 0
            goodFramesCount++
            lastGoodCapCx = res.box.centerX()
            lastGoodCapCy = res.box.centerY()

            val needYolo = (modelType == "person" && (goodFramesCount % 6 == 0))
            val needApp = (res.score >= 0.78f && (goodFramesCount % 18 == 0))
            if ((needYolo || needApp) && redetectBusy.compareAndSet(false, true)) {
                val snap = readAsyncSnapshotFromGpu(gpu)
                val curAsyncBox = capToAsync(res.box)
                val yolo = yoloDetector
                redetectHandler.post {
                    try {
                        if (trackingActive && trackingSessionId == mySession) {
                            if (needApp) {
                                appearance.addSample(snap, asyncW, asyncH, asyncRowStride, asyncPixelStride, curAsyncBox)
                            }
                            if (needYolo && yolo != null && yolo.isAvailable) {
                                val dets = yolo.detect(snap, asyncRowStride, asyncPixelStride, vfAsyncRect, 0.35f)
                                val targetCls = if (initYoloClassId >= 0) initYoloClassId else 0
                                val best = dets.filter { it.classId == targetCls || it.classId == 0 || it.classId == 15 || it.classId == 16 }
                                    .maxByOrNull { rectIou(curAsyncBox, it.box) }
                                if (best != null && rectIou(curAsyncBox, best.box) >= 0.32f) {
                                    asyncYoloAssistBox = asyncToCap(best.box)
                                }
                            }
                        }
                    } finally {
                        redetectBusy.set(false)
                    }
                }
            }
        } else {
            lostFrames++
            if (lostFrames == 9) {
                ble.sendVotBox(false, 0.5f, 0.5f, 0.2f, 0.2f)
                redetectPendingBox = null
                redetectHits = 0
                asyncRedetectResult = null
            }
        }

        capToScreenInto(res.box, screenBoxBuf)

        val vfW = vfScreenRect.width()
        val vfH = vfScreenRect.height()
        val rawSx = (screenBoxBuf.centerX() - vfScreenRect.left) / vfW
        val rawSy = (screenBoxBuf.centerY() - vfScreenRect.top) / vfH
        val rawSw = screenBoxBuf.width() / vfW
        val rawSh = screenBoxBuf.height() / vfH

        val gx = gCx.filter(rawSx, nowNs)
        val gy = gCy.filter(rawSy, nowNs)

        val vx = dCx.filter(rawSx, nowNs)
        val vy = dCy.filter(rawSy, nowNs)
        val vw = dW.filter(rawSw, nowNs)
        val vh = dH.filter(rawSh, nowNs)

        if (nowNs - lastVotSendNs >= 31_000_000L) {
            lastVotSendNs = nowNs
            val deadzone = when (scenePreset) {
                0 -> 0.030f; 2 -> 0.010f; 3 -> 0.015f; else -> 0.020f
            }
            val rampFrames = when (scenePreset) {
                0 -> 35; 2 -> 10; 3 -> 15; else -> 25
            }
            val gain = when (trackSpeedLevel) {
                0 -> 0.80f; 2 -> 1.20f; else -> 1.0f
            }
            val rampK = (goodFramesCount.toFloat() / rampFrames).coerceIn(0.18f, 1.0f)
            val errX = applySoftDeadzone(gx - 0.5f, deadzone) * gain * rampK
            val errY = applySoftDeadzone(gy - 0.5f, deadzone) * gain * rampK
            val sxAdj = (0.5f + errX).coerceIn(0.02f, 0.98f)
            val syAdj = (0.5f + errY).coerceIn(0.02f, 0.98f)

            val effAxis = if (axisMode == 0) detectedAxis else axisMode
            val gcx: Float; val gcy: Float; val gw: Float; val gh: Float
            when (effAxis) {
                1 -> { gcx = syAdj; gcy = 1f - sxAdj; gw = vh; gh = vw }
                2 -> { gcx = 1f - syAdj; gcy = sxAdj; gw = vh; gh = vw }
                3 -> { gcx = sxAdj; gcy = syAdj; gw = vw; gh = vh }
                else -> { gcx = 1f - sxAdj; gcy = 1f - syAdj; gw = vw; gh = vh }
            }
            ble.sendVotBox(lostFrames <= 8, gcx, gcy, gw, gh)
        }

        if (nowNs - lastHudUpdateNs >= 200_000_000L) {
            lastHudUpdateNs = nowNs
            val bleStr = if (ble.isReady) {
                String.format(Locale.US, "Y%+.0f P%+.0f M%d", ble.yaw, ble.pitch, ble.workMode)
            } else {
                "BLE断"
            }
            cachedHud = String.format(
                Locale.US, "%s[GL+%s] %.1fms %.0ffps · %.0f%% · %s",
                modelShortLabel(modelType), activeBackendTag, res.inferMs, currentFps, res.score * 100f, bleStr
            )
        }

        val dispCx = vfScreenRect.left + vx * vfW
        val dispCy = vfScreenRect.top + vy * vfH
        val dispW = vw * vfW
        val dispH = vh * vfH
        smoothedDisplayBox.set(
            dispCx - dispW * 0.5f,
            dispCy - dispH * 0.5f,
            dispCx + dispW * 0.5f,
            dispCy + dispH * 0.5f
        )
        lastDrawnCapBox.set(
            smoothedDisplayBox.left * scaleX,
            smoothedDisplayBox.top * scaleY,
            smoothedDisplayBox.right * scaleX,
            smoothedDisplayBox.bottom * scaleY
        )
        lastDrawnNormBox.set(
            smoothedDisplayBox.left / screenW,
            smoothedDisplayBox.top / screenH,
            smoothedDisplayBox.right / screenW,
            smoothedDisplayBox.bottom / screenH
        )
        overlayView?.updateTracking(smoothedDisplayBox, res.score, cachedHud)
    }

    private fun applySoftDeadzone(err: Float, dz: Float): Float {
        val a = abs(err)
        return when {
            a <= dz -> 0f
            err > 0f -> err - dz
            else -> err + dz
        }
    }

    private fun capToScreenInto(b: RectF, out: RectF) {
        out.set(b.left / scaleX, b.top / scaleY, b.right / scaleX, b.bottom / scaleY)
    }

    private fun rectIou(a: RectF, b: RectF): Float {
        val ix1 = max(a.left, b.left)
        val iy1 = max(a.top, b.top)
        val ix2 = kotlin.math.min(a.right, b.right)
        val iy2 = kotlin.math.min(a.bottom, b.bottom)
        val inter = max(0f, ix2 - ix1) * max(0f, iy2 - iy1)
        if (inter <= 0f) return 0f
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union > 0f) inter / union else 0f
    }

    /**
     * Runs asynchronously on ReDetectWorker thread!
     * Excludes the bottom 11% camera zoom-pill UI zone from grid search to prevent false-locks.
     */
    private fun runHybridReDetection(
        t: VisualTracker, buf: ByteBuffer, rowStride: Int, pixelStride: Int, curLostFrames: Int
    ): VisualTracker.Result? {
        var bestCand: VisualTracker.Result? = null
        var bestAppSim = 0f
        var bestCombined = 0f
        var bestFromClassYolo = false

        val isSmall = (scenePreset == 3) || (kotlin.math.min(initCapW, initCapH) < 64f)
        val aScaleX = asyncW.toFloat() / capW
        val aScaleY = asyncH.toFloat() / capH
        val initAsyncW = initCapW * aScaleX
        val initAsyncH = initCapH * aScaleY
        val cleanRoi = RectF(vfAsyncRect.left, vfAsyncRect.top, vfAsyncRect.right, vfAsyncRect.top + vfAsyncRect.height() * 0.89f)

        val reid = if (useDeepReId) deepReId else null

        fun consider(probe: VisualTracker.Result?, minScore: Float, minApp: Float, classMatched: Boolean) {
            if (probe == null || probe.score < minScore) return
            val handSim = appearance.match(buf, asyncW, asyncH, rowStride, pixelStride, probe.box)
            val appSim = if (reid != null && reid.isAvailable && !isSmall) {
                val deepSim = reid.match(buf, asyncW, asyncH, rowStride, pixelStride, probe.box)
                deepSim * 0.55f + handSim * 0.45f
            } else {
                handSim
            }
            val effMinApp = if (isSmall) max(0.36f, minApp * 0.78f) else minApp
            if (appSim >= effMinApp) {
                val combined = probe.score * 0.58f + appSim * 0.42f + if (classMatched) 0.08f else 0f
                if (combined > bestCombined) {
                    bestCombined = combined
                    bestCand = VisualTracker.Result(asyncToCap(probe.box), probe.score, probe.inferMs, probe.peakMargin)
                    bestAppSim = appSim
                    bestFromClassYolo = classMatched
                }
            }
        }

        // Prong 1: Local probe at last-known position
        if (lastGoodCapCx > 0f && lastGoodCapCy > 0f) {
            val localProbe = t.probeAt(
                buf, asyncW, asyncH, rowStride, pixelStride,
                lastGoodCapCx * aScaleX, lastGoodCapCy * aScaleY, initAsyncW, initAsyncH, cleanRoi
            )
            consider(localProbe, minScore = 0.54f, minApp = 0.40f, classMatched = false)
        }

        // Prong 2: Multi-scale global grid (4x4 for small targets, 3x3 for normal)
        if (bestCand == null || (bestCand?.score ?: 0f) < 0.72f) {
            val scales = if (isSmall) floatArrayOf(1.0f, 1.25f) else floatArrayOf(1.0f, 1.45f, 0.65f)
            val cols = if (isSmall) 4 else 3
            val rows = if (isSmall) 4 else 3
            val cellsPerScale = cols * rows
            val cellsPerBatch = if (isSmall) 4 else 3
            repeat(cellsPerBatch) {
                val idx = gridScanCursor++
                val sc = scales[(idx / cellsPerScale) % scales.size]
                val cell = idx % cellsPerScale
                val gx = cell % cols
                val gy = cell / cols
                val probeCx = cleanRoi.left + cleanRoi.width() * ((gx + 0.5f) / cols)
                val probeCy = cleanRoi.top + cleanRoi.height() * ((gy + 0.5f) / rows)
                val probe = t.probeAt(
                    buf, asyncW, asyncH, rowStride, pixelStride,
                    probeCx, probeCy, initAsyncW * sc, initAsyncH * sc, cleanRoi
                )
                consider(probe, minScore = 0.54f, minApp = 0.42f, classMatched = false)
            }
        }

        // Prong 3: Class-aware full-frame NNAPI FP16 YOLOv8n
        val yolo = yoloDetector
        if ((!isSmall || initYoloClassId >= 0) &&
            (bestCand == null || (bestCand?.score ?: 0f) < 0.70f) &&
            yolo != null && yolo.isAvailable && (curLostFrames % 2 == 0)
        ) {
            val dets = yolo.detect(buf, rowStride, pixelStride, cleanRoi, 0.25f)
            val prioritized = if (initYoloClassId >= 0) {
                val sameClass = dets.filter { it.classId == initYoloClassId }
                if (sameClass.isNotEmpty()) sameClass else dets
            } else {
                dets
            }
            val topCands = prioritized.map { d ->
                d to appearance.match(buf, asyncW, asyncH, rowStride, pixelStride, d.box)
            }.sortedByDescending { it.second }.take(3)

            for ((det, _) in topCands) {
                val clsMatch = (initYoloClassId >= 0 && det.classId == initYoloClassId)
                val probe = t.probeAt(
                    buf, asyncW, asyncH, rowStride, pixelStride,
                    det.box.centerX(), det.box.centerY(), det.box.width(), det.box.height(), cleanRoi
                )
                consider(
                    probe,
                    minScore = if (clsMatch) 0.46f else 0.55f,
                    minApp = if (clsMatch) 0.30f else 0.42f,
                    classMatched = clsMatch
                )
            }
        }

        val cand = bestCand ?: return null
        if ((cand.score >= 0.78f && bestAppSim >= 0.58f) ||
            (bestFromClassYolo && cand.score >= 0.64f && bestAppSim >= 0.48f)
        ) {
            return cand
        }

        val prev = redetectPendingBox
        if (prev != null) {
            val dist = kotlin.math.hypot(
                (cand.box.centerX() - prev.centerX()).toDouble(),
                (cand.box.centerY() - prev.centerY()).toDouble()
            ).toFloat()
            if (dist < max(70f, max(initCapW, initCapH) * 1.4f)) {
                redetectHits++
            } else {
                redetectHits = 1
            }
        } else {
            redetectHits = 1
        }
        redetectPendingBox = RectF(cand.box)
        return if (redetectHits >= 2) cand else null
    }

    override fun onDestroy() {
        ble.removeListener(this)
        uiHandler.removeCallbacks(fgMonitorTask)
        trackingActive = false
        stopCapture()
        removeOverlays()
        redetectHandler.post {
            yoloDetector?.close()
            yoloDetector = null
            deepReId?.close()
            deepReId = null
        }
        visionHandler.post {
            tracker?.close()
            tracker = null
        }
        redetectThread.quitSafely()
        visionThread.quitSafely()
        super.onDestroy()
    }

    private class DragHandleView(ctx: Context) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(150, 255, 255, 255)
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width * 0.5f
            val cy = height * 0.5f
            val dx = 2.6f * d
            val dy = 4.6f * d
            val r = 1.45f * d
            for (row in -1..1) {
                canvas.drawCircle(cx - dx, cy + row * dy, r, dotPaint)
                canvas.drawCircle(cx + dx, cy + row * dy, r, dotPaint)
            }
        }
    }
}
