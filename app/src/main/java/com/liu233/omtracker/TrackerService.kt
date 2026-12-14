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
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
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
import android.os.PowerManager
import android.os.Process
import android.provider.MediaStore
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
        const val ACTION_RESUME_AND_UPDATE = "com.liu233.omtracker.RESUME_AND_UPDATE"
        const val EXTRA_RESULT_CODE   = "result_code"
        const val EXTRA_RESULT_DATA   = "result_data"
        const val EXTRA_MODEL_TYPE    = "model_type"
        const val EXTRA_TRACK_SPEED   = "track_speed"   // 0=柔和, 1=标准, 2=灵敏
        const val EXTRA_SCENE_PRESET  = "scene_preset"  // 0=柔和稳拍, 1=日常人像, 2=运动敏捷, 3=精细小目标
        const val EXTRA_USE_NPU       = "use_npu"
        const val EXTRA_USE_DEEP_REID = "use_deep_reid"
        const val EXTRA_RECORD_ECO    = "record_eco"
        const val EXTRA_ADAPTIVE_FPS  = "adaptive_fps"
        const val EXTRA_HUD_MODE      = "hud_mode"      // 0=精简, 1=详细, 2=隐藏

        @Volatile var isProjectionActive: Boolean = false
            private set

        private const val FALLBACK_CAMERA_PKG = "com.android.camera"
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
    private var powerManager: PowerManager? = null
    @Volatile private var thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE
    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        thermalStatus = status
    }
    private lateinit var visionThread: HandlerThread
    private lateinit var visionHandler: Handler
    private lateinit var redetectThread: HandlerThread
    private lateinit var redetectHandler: Handler

    private var overlayView: OverlayView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    @Volatile private var selectOverlayView: OverlayView? = null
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

    private data class AsyncSnapshot(
        val buf: ByteBuffer,
        val w: Int,
        val h: Int,
        val rowStride: Int,
        val pixelStride: Int,
        val capW: Int,
        val capH: Int,
        val vfAsync: RectF
    )

    @Volatile private var tracker: VisualTracker? = null
    @Volatile private var yoloDetector: YoloReDetector? = null
    @Volatile private var deepReId: DeepReIdMatcher? = null
    private var loadedUseNpu: Boolean? = null
    private var loadedUseDeepReId: Boolean? = null
    @Volatile private var activeBackendTag = "CPU"
    @Volatile private var modelType = "fear_yolo" // "fear_yolo", "fear", "person" (YOLO11+Vit), "vit", "nano"
    @Volatile private var trackSpeedLevel = 2  // 0=柔和, 1=标准, 2=灵敏
    @Volatile private var scenePreset = 2      // 0=柔和稳拍, 1=日常人像, 2=运动敏捷, 3=精细小目标
    @Volatile private var useNpu = false
    @Volatile private var useDeepReId = true
    @Volatile private var recordEcoMode = false
    @Volatile private var adaptiveFps = false
    @Volatile private var hudMode = 0 // 0=精简, 1=详细, 2=隐藏
    @Volatile private var axisMode = 0 // 0=自动, 1=竖屏A, 2=竖屏B, 3=横屏A, 4=横屏B
    @Volatile private var detectedAxis = 1 // 1=竖屏A, 2=竖屏B, 3=横屏A, 4=横屏B
    @Volatile private var isLandscapePhysical = false
    @Volatile private var pendingInitScreenBox: RectF? = null
    @Volatile private var trackingActive = false
    @Volatile private var trackingSessionId = 0
    @Volatile private var overlaysVisible = true
    @Volatile private var latestAnchorAppSim = 1.0f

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
    private var highMotionHoldUntilNs = 0L
    private var cachedHud = ""
    private var fpsWindowStartNs = 0L
    private var fpsCounter = 0
    private var currentFps = 0f

    // Velocity inertia + Gimbal IMU feed-forward motion predictor (VisionTrack thread only)
    private var hasPrevMotion = false
    private var prevTrackCx = 0f
    private var prevTrackCy = 0f
    private var prevTrackNs = 0L
    private var velCapX = 0f
    private var velCapY = 0f
    private var hasPrevImu = false
    private var prevImuYaw = 0f
    private var prevImuPitch = 0f
    private var prevImuNs = 0L
    private var imuRateDegPerSec = 0f
    private var imuSignX = -1f
    private var imuSignY = 1f
    private var imuSignCalibSamples = 0

    // Reusable buffers (zero per-frame allocation)
    private val lastDrawnCapBox = RectF()
    private val smoothedDisplayBox = RectF()
    private val screenBoxBuf = RectF()
    private var asyncFrameBuf: ByteBuffer? = null
    private val redetectBusy = AtomicBoolean(false)
    @Volatile private var asyncRedetectResult: VisualTracker.Result? = null
    @Volatile private var asyncYoloAssistBox: RectF? = null

    private var resolvedCameraPkg: String = FALLBACK_CAMERA_PKG
    private val knownCameraPkgs = HashSet<String>()
    private var lastDetectedPkg: String? = FALLBACK_CAMERA_PKG
    private var nonCameraStreak = 0
    private var serviceStartMs = 0L

    private val appearance = AppearanceMatcher()
    // Normalized [0..1] OneEuroFilters: beta must be scaled for [0..1] units (not pixel units!),
    // otherwise cutoff stays stuck at minCutoff (~106ms lag!).
    // High beta gives rock-solid static hold AND <8ms tracking lag during motion.
    private val gCx = OneEuroFilter(5.0f, 22.0f, 1.5f)
    private val gCy = OneEuroFilter(5.0f, 22.0f, 1.5f)
    // Display filter for on-screen green box: zero static jitter + instantaneous motion follow!
    private val dCx = OneEuroFilter(4.5f, 18.0f, 1.5f)
    private val dCy = OneEuroFilter(4.5f, 18.0f, 1.5f)
    private val dW  = OneEuroFilter(1.8f, 4.0f, 1.0f)
    private val dH  = OneEuroFilter(1.8f, 4.0f, 1.0f)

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
        resolveSystemCameraPackages()
        ble = GimbalBleClient.get(this)
        ble.addListener(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        powerManager = getSystemService(POWER_SERVICE) as? PowerManager
        runCatching {
            thermalStatus = powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            powerManager?.addThermalStatusListener(thermalListener)
        }
        visionThread = HandlerThread("VisionTrack", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        visionHandler = Handler(visionThread.looper)
        redetectThread = HandlerThread("ReDetectWorker", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        redetectHandler = Handler(redetectThread.looper)
    }

    /**
     * Dynamically resolve the device's default system camera package(s) via MediaStore intents
     * instead of hardcoding com.android.camera, supporting Xiaomi, Pixel, Samsung, OPPO, vivo, etc.
     */
    private fun resolveSystemCameraPackages() {
        knownCameraPkgs.clear()
        knownCameraPkgs.add(FALLBACK_CAMERA_PKG)
        var primarySystemCam: String? = null
        var firstResolvedCam: String? = null
        val actions = arrayOf(
            MediaStore.INTENT_ACTION_VIDEO_CAMERA,
            MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA
        )
        for (action in actions) {
            val resolved = runCatching {
                packageManager.queryIntentActivities(Intent(action), PackageManager.MATCH_DEFAULT_ONLY)
            }.getOrDefault(emptyList())
            for (ri in resolved) {
                val ai = ri.activityInfo ?: continue
                val pkg = ai.packageName ?: continue
                if (pkg == packageName) continue
                knownCameraPkgs.add(pkg)
                if (firstResolvedCam == null) firstResolvedCam = pkg
                val isSystem = (ai.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (isSystem && primarySystemCam == null) {
                    primarySystemCam = pkg
                }
            }
        }
        resolvedCameraPkg = primarySystemCam ?: firstResolvedCam ?: FALLBACK_CAMERA_PKG
        lastDetectedPkg = resolvedCameraPkg
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        if (dm.widthPixels != screenW || dm.heightPixels != screenH) {
            val newScreenW = dm.widthPixels
            val newScreenH = dm.heightPixels
            val targetCapW = if (recordEcoMode && scenePreset != 3) 640f else 900f
            val ratio = if (newScreenW > targetCapW) targetCapW / newScreenW else 1.0f
            val newCapW = max(240, (newScreenW * ratio).roundToInt() and 1.inv())
            val newCapH = max(240, (newScreenH * ratio).roundToInt() and 1.inv())
            val newAsyncW = if (scenePreset == 3) newCapW else max(180, (newCapW / 2) and 1.inv())
            val newAsyncH = if (scenePreset == 3) newCapH else max(180, (newCapH / 2) and 1.inv())
            val isScreenLand = newScreenW > newScreenH
            val newVfScreen = if (isScreenLand) {
                RectF(newScreenW * 0.08f, 0f, newScreenW * 0.88f, newScreenH.toFloat())
            } else {
                RectF(0f, newScreenH * VF_TOP_FRAC, newScreenW.toFloat(), newScreenH * VF_BOTTOM_FRAC)
            }
            overlayView?.setViewfinderRect(newVfScreen)
            val dpi = dm.densityDpi
            // Apply all capture/geometry updates strictly on VisionTrack thread to avoid data races
            visionHandler.post {
                screenW = newScreenW
                screenH = newScreenH
                capW = newCapW
                capH = newCapH
                asyncW = newAsyncW
                asyncH = newAsyncH
                scaleX = capW.toFloat() / screenW
                scaleY = capH.toFloat() / screenH
                vfScreenRect.set(newVfScreen)
                if (isScreenLand) {
                    vfCapRect.set(capW * 0.08f, 0f, capW * 0.88f, capH.toFloat())
                    vfAsyncRect.set(asyncW * 0.08f, 0f, asyncW * 0.88f, asyncH.toFloat())
                } else {
                    vfCapRect.set(0f, capH * VF_TOP_FRAC, capW.toFloat(), capH * VF_BOTTOM_FRAC)
                    vfAsyncRect.set(0f, asyncH * VF_TOP_FRAC, asyncW.toFloat(), asyncH * VF_BOTTOM_FRAC)
                }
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

    private var pendingShootTask: Runnable? = null
    private var pendingSwitchTask: Runnable? = null
    private var lastShootBtnMs = 0L
    private var lastSwitchBtnMs = 0L

    override fun onHardwareButton(buttonCode: Int) {
        if (!overlaysVisible) return
        uiHandler.post {
            val now = System.currentTimeMillis()
            val chordWindowMs = 240L
            when (buttonCode) {
                0x01 -> {
                    if (pendingSwitchTask != null && now - lastSwitchBtnMs <= chordWindowMs) {
                        uiHandler.removeCallbacks(pendingSwitchTask!!)
                        pendingSwitchTask = null
                        lastShootBtnMs = 0L
                        lastSwitchBtnMs = 0L
                        if (trackingActive) {
                            stopTrackingTarget()
                            Toast.makeText(this, "已停止追踪", Toast.LENGTH_SHORT).show()
                        }
                        return@post
                    }
                    lastShootBtnMs = now
                    pendingShootTask?.let { uiHandler.removeCallbacks(it) }
                    val task = Runnable {
                        pendingShootTask = null
                        if (!GimbalKeyAccessibilityService.isEnabled) {
                            Toast.makeText(this, "请在 OM Tracker「设置」中开启手柄按键映射（无障碍）", Toast.LENGTH_SHORT).show()
                        } else {
                            GimbalKeyAccessibilityService.triggerShutter(screenW, screenH)
                        }
                    }
                    if (trackingActive) {
                        pendingShootTask = task
                        uiHandler.postDelayed(task, chordWindowMs)
                    } else {
                        task.run()
                    }
                }
                0x10 -> {
                    if (pendingShootTask != null && now - lastShootBtnMs <= chordWindowMs) {
                        uiHandler.removeCallbacks(pendingShootTask!!)
                        pendingShootTask = null
                        lastShootBtnMs = 0L
                        lastSwitchBtnMs = 0L
                        if (trackingActive) {
                            stopTrackingTarget()
                            Toast.makeText(this, "已停止追踪", Toast.LENGTH_SHORT).show()
                        }
                        return@post
                    }
                    lastSwitchBtnMs = now
                    pendingSwitchTask?.let { uiHandler.removeCallbacks(it) }
                    val task = Runnable {
                        pendingSwitchTask = null
                        if (!GimbalKeyAccessibilityService.isEnabled) {
                            Toast.makeText(this, "请在 OM Tracker「设置」中开启手柄按键映射（无障碍）", Toast.LENGTH_SHORT).show()
                        } else {
                            GimbalKeyAccessibilityService.triggerSwitchCamera(screenW, screenH)
                        }
                    }
                    if (trackingActive) {
                        pendingSwitchTask = task
                        uiHandler.postDelayed(task, chordWindowMs)
                    } else {
                        task.run()
                    }
                }
            }
        }
    }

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

        val prevModel = modelType
        val prevNpu = useNpu
        val prevReId = useDeepReId
        intent.getStringExtra(EXTRA_MODEL_TYPE)?.let { modelType = it }
        trackSpeedLevel = intent.getIntExtra(EXTRA_TRACK_SPEED, 2).coerceIn(0, 2)
        scenePreset = intent.getIntExtra(EXTRA_SCENE_PRESET, 2).coerceIn(0, 3)
        useNpu = intent.getBooleanExtra(EXTRA_USE_NPU, false)
        useDeepReId = intent.getBooleanExtra(EXTRA_USE_DEEP_REID, true)
        recordEcoMode = intent.getBooleanExtra(EXTRA_RECORD_ECO, false)
        adaptiveFps = intent.getBooleanExtra(EXTRA_ADAPTIVE_FPS, false)
        hudMode = intent.getIntExtra(EXTRA_HUD_MODE, 0).coerceIn(0, 2)

        // Reuse existing active MediaProjection without re-prompting the system screen-share dialog!
        if (intent.action == ACTION_RESUME_AND_UPDATE && isProjectionActive && mediaProjection != null) {
            serviceStartMs = System.currentTimeMillis()
            lastDetectedPkg = resolvedCameraPkg
            nonCameraStreak = 0
            btnModel?.text = modelShortLabel(modelType)
            if (prevModel != modelType || prevNpu != useNpu || prevReId != useDeepReId || tracker == null) {
                stopTrackingTarget()
                loadTrackerAsync(modelType)
            } else if (!trackingActive) {
                overlayView?.updateHud(formatIdleHud())
            }
            setOverlaysVisibility(true)
            uiHandler.postDelayed({ launchSystemCamera() }, 80L)
            uiHandler.removeCallbacks(fgMonitorTask)
        pendingShootTask?.let { uiHandler.removeCallbacks(it) }; pendingShootTask = null
        pendingSwitchTask?.let { uiHandler.removeCallbacks(it) }; pendingSwitchTask = null
            uiHandler.postDelayed(fgMonitorTask, 2000)
            return START_NOT_STICKY
        }

        val resCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val resData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)

        if (resData == null) {
            Toast.makeText(this, "未获得录屏授权", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        serviceStartMs = System.currentTimeMillis()
        lastDetectedPkg = resolvedCameraPkg
        nonCameraStreak = 0
        setupCapture(resCode, resData)
        setupOverlays()
        loadTrackerAsync(modelType)

        // Launch Xiaomi System Camera AFTER foreground service & overlays are attached (prevents race!)
        uiHandler.postDelayed({ launchSystemCamera() }, 120L)

        uiHandler.removeCallbacks(fgMonitorTask)
        pendingShootTask?.let { uiHandler.removeCallbacks(it) }; pendingShootTask = null
        pendingSwitchTask?.let { uiHandler.removeCallbacks(it) }; pendingSwitchTask = null
        uiHandler.postDelayed(fgMonitorTask, 2000)
        return START_NOT_STICKY
    }

    private fun launchSystemCamera() {
        runCatching {
            val cam = packageManager.getLaunchIntentForPackage(resolvedCameraPkg)
            if (cam != null) {
                cam.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(cam)
                return
            }
            val fallback = Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(fallback)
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
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        } else {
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
        val inCamera = (lastDetectedPkg in knownCameraPkgs)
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
        asyncW = if (scenePreset == 3) capW else max(180, (capW / 2) and 1.inv())
        asyncH = if (scenePreset == 3) capH else max(180, (capH / 2) and 1.inv())
        scaleX = capW.toFloat() / screenW
        scaleY = capH.toFloat() / screenH

        // Viewfinder ROI based on Xiaomi 14 9:16 video layout
        vfScreenRect.set(0f, screenH * VF_TOP_FRAC, screenW.toFloat(), screenH * VF_BOTTOM_FRAC)
        vfCapRect.set(0f, capH * VF_TOP_FRAC, capW.toFloat(), capH * VF_BOTTOM_FRAC)
        vfAsyncRect.set(0f, asyncH * VF_TOP_FRAC, asyncW.toFloat(), asyncH * VF_BOTTOM_FRAC)

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpm.getMediaProjection(resCode, resData)
        isProjectionActive = (mediaProjection != null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    isProjectionActive = false
                    stopSelf()
                }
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
        isProjectionActive = false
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
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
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
                if (hudMode != 2) {
                    overlayView?.updateHud(if (hudMode == 0) "云台已回中" else "云台回中（保持当前模式 M${ble.workMode}）")
                }
            }
        }
        controlBar!!.addView(btnCenter)

        controlBar!!.addView(makeDivider())

        btnModel = makePillItem(modelShortLabel(modelType), Color.WHITE, true).apply {
            setOnClickListener {
                modelType = when (modelType) {
                    "fear_yolo" -> "fear"
                    "fear" -> "person"
                    "person" -> "vit"
                    "vit" -> "nano"
                    else -> "fear_yolo"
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
                    asyncRedetectResult = null
                    asyncYoloAssistBox = null
                    latestAnchorAppSim = 1.0f
                    updateStopButtonState(true)
                    // Delay 90ms (~3 frames) so white selection box completely disappears from SurfaceFlinger before anchor capture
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
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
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

    private fun isYoloAssisted(type: String): Boolean =
        type == "fear_yolo" || type == "person"

    private fun modelShortLabel(type: String): String = when (type) {
        "fear_yolo" -> "Y+F"
        "fear" -> "FEAR"
        "person" -> "Y+V"
        "nano" -> "Nano"
        else -> "Vit"
    }

    private fun formatIdleHud(): String = when (hudMode) {
        2 -> ""
        0 -> {
            val bat = if (ble.isReady && ble.batteryPercent >= 0) " · ${ble.batteryPercent}%" else ""
            "${modelShortLabel(modelType)} 就绪$bat"
        }
        else -> "${modelShortLabel(modelType)}[$activeBackendTag] 就绪 · ${AXIS_NAMES[axisMode]}"
    }

    private fun loadTrackerAsync(type: String) {
        if (hudMode != 2) overlayView?.updateHud("正在加载 ${modelShortLabel(type)}...")
        val npuFlag = useNpu
        val reidFlag = useDeepReId
        // Serialize teardown/reload of worker models on ReDetectWorker so hot-switching NPU/DeepReId always takes effect cleanly
        redetectHandler.post {
            val needRebuildYolo = (yoloDetector == null) || (loadedUseNpu != npuFlag)
            val needRebuildReId = (loadedUseNpu != npuFlag) || (loadedUseDeepReId != reidFlag)
            if (needRebuildYolo) {
                yoloDetector?.close()
                yoloDetector = runCatching { YoloReDetector(this, npuFlag) }.getOrNull()
            }
            if (needRebuildReId) {
                deepReId?.close()
                deepReId = if (reidFlag) {
                    runCatching { DeepReIdMatcher(this, npuFlag) }.getOrNull()
                } else {
                    null
                }
            }
            loadedUseNpu = npuFlag
            loadedUseDeepReId = reidFlag

            visionHandler.post {
                tracker?.close()
                tracker = null
                runCatching {
                    when (type) {
                        "fear_yolo", "fear" -> {
                            val ft = FearTracker(this, npuFlag)
                            tracker = ft
                            activeBackendTag = ft.backendTag
                        }
                        "nano" -> {
                            val nt = NanoTrackTracker(this, npuFlag)
                            tracker = nt
                            activeBackendTag = nt.backendTag
                        }
                        else -> {
                            val vt = VitTrackTracker(this, npuFlag)
                            tracker = vt
                            activeBackendTag = vt.backendTag
                        }
                    }
                    overlayView?.updateHud(formatIdleHud())
                }.onFailure { e ->
                    overlayView?.updateHud("模型加载失败: ${e.message}")
                }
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
        latestAnchorAppSim = 1.0f
        initYoloClassId = -1
        appearance.reset()
        deepReId?.reset()
        dismissSelectOverlay()
        updateStopButtonState(false)
        overlayView?.updateTracking(null, 0f, formatIdleHud())
        redetectHandler.post {
            redetectPendingBox = null
            redetectHits = 0
            gridScanCursor = 0
        }
        visionHandler.post {
            lastDrawnCapBox.setEmpty()
            lastDrawnNormBox.setEmpty()
            lostFrames = 0
            goodFramesCount = 0
            hasPrevMotion = false
            velCapX = 0f; velCapY = 0f
            hasPrevImu = false
            imuRateDegPerSec = 0f
            highMotionHoldUntilNs = 0L
            gpuCapture?.resetPbo()
            gCx.reset(); gCy.reset()
            dCx.reset(); dCy.reset(); dW.reset(); dH.reset()
            if (wasActive) {
                repeat(5) {
                    ble.sendVotBox(false, 0.5f, 0.5f, 0.2f, 0.2f)
                    runCatching { Thread.sleep(25) }
                }
            }
        }
    }

    private fun readAsyncSnapshotFromGpu(gpu: GpuFrameCapture): AsyncSnapshot {
        val aw = asyncW
        val ah = asyncH
        val needed = aw * ah * 4
        var dst = asyncFrameBuf
        if (dst == null || dst.capacity() < needed) {
            dst = ByteBuffer.allocateDirect(needed)
            asyncFrameBuf = dst
        }
        gpu.readRegionRgba(0f, 0f, 1f, 1f, aw, ah, dst, null)
        return AsyncSnapshot(dst, aw, ah, aw * 4, 4, capW, capH, RectF(vfAsyncRect))
    }

    private fun capToAsync(r: RectF, snap: AsyncSnapshot): RectF {
        val sx = snap.w.toFloat() / snap.capW
        val sy = snap.h.toFloat() / snap.capH
        return RectF(r.left * sx, r.top * sy, r.right * sx, r.bottom * sy)
    }

    private fun asyncToCap(r: RectF, snap: AsyncSnapshot): RectF {
        val sx = snap.capW.toFloat() / snap.w
        val sy = snap.capH.toFloat() / snap.h
        return RectF(r.left * sx, r.top * sy, r.right * sx, r.bottom * sy)
    }

    private fun autoDetectViewfinderBounds(buf: ByteBuffer, w: Int, h: Int, rowStride: Int, pixelStride: Int) {
        if (screenW > screenH) return
        val topSampleCols = intArrayOf(w / 5, w * 2 / 5, w * 3 / 5, w * 4 / 5)
        // Sample near left/right outer edges for bottom bound so the center white shutter button & gallery icon
        // in 3:4 Photo mode never bias the viewfinder bottom downward!
        val botSampleCols = intArrayOf((w * 0.04f).toInt().coerceAtLeast(2), (w * 0.96f).toInt().coerceAtMost(w - 3))
        fun rowAvgLuma(y: Int, cols: IntArray): Float {
            val rowOff = y * rowStride
            var sum = 0f
            for (x in cols) {
                val p = rowOff + x * pixelStride
                sum += (buf.get(p).toInt() and 0xFF) +
                    (buf.get(p + 1).toInt() and 0xFF) +
                    (buf.get(p + 2).toInt() and 0xFF)
            }
            return sum / (cols.size * 3f)
        }

        var topY = (h * VF_TOP_FRAC).toInt()
        // Scan strictly between 9:16 Video top (11.5%) and 3:4 Photo top (16.5%) so dark scenes never overshoot
        for (y in (h * 0.115f).toInt()..(h * 0.165f).toInt() step 2) {
            if (rowAvgLuma(y, topSampleCols) > 16f && rowAvgLuma(minOf(h - 1, y + 3), topSampleCols) > 16f) {
                topY = y
                break
            }
        }
        var botY = (h * VF_BOTTOM_FRAC).toInt()
        for (y in (h * 0.94f).toInt() downTo (h * 0.65f).toInt() step 2) {
            if (rowAvgLuma(y, botSampleCols) > 16f && rowAvgLuma(maxOf(0, y - 3), botSampleCols) > 16f) {
                botY = y
                break
            }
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

        if (!trackingActive && pendingInitScreenBox == null && nowNs - lastRoiDetectNs >= 500_000_000L) {
            lastRoiDetectNs = nowNs
            if (redetectBusy.compareAndSet(false, true)) {
                val snap = readAsyncSnapshotFromGpu(gpu)
                autoDetectViewfinderBounds(snap.buf, snap.w, snap.h, snap.rowStride, snap.pixelStride)
                redetectBusy.set(false)
            }
            return
        }

        if (!trackingActive && pendingInitScreenBox == null) return

        val initScreen = pendingInitScreenBox
        if (initScreen != null) {
            pendingInitScreenBox = null
            val mySession = ++trackingSessionId
            gCx.reset(); gCy.reset()
            dCx.reset(); dCy.reset(); dW.reset(); dH.reset()
            lastDrawnCapBox.setEmpty()
            lastDrawnNormBox.setEmpty()
            latestAnchorAppSim = 1.0f
            hasPrevMotion = false
            velCapX = 0f; velCapY = 0f
            hasPrevImu = false
            imuRateDegPerSec = 0f
            imuSignCalibSamples = 0
            highMotionHoldUntilNs = nowNs + 650_000_000L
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
                val initAsync = capToAsync(initCap, snap)
                val yolo = yoloDetector
                val reid = if (useDeepReId) deepReId else null
                redetectHandler.post {
                    try {
                        if (trackingSessionId == mySession) {
                            gridScanCursor = 0
                            redetectPendingBox = null
                            redetectHits = 0
                            appearance.init(snap.buf, snap.w, snap.h, snap.rowStride, snap.pixelStride, initAsync)
                            if (reid != null && reid.isAvailable) {
                                reid.init(snap.buf, snap.w, snap.h, snap.rowStride, snap.pixelStride, initAsync)
                            }
                            if (yolo != null && yolo.isAvailable) {
                                val dets = yolo.detect(snap.buf, snap.rowStride, snap.pixelStride, snap.vfAsync, 0.25f)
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
            asyncRedetectResult = null
            asyncYoloAssistBox = null
            fpsWindowStartNs = nowNs
            fpsCounter = 0
            overlayView?.updateTracking(initScreen, 1.0f, "${modelShortLabel(modelType)} 已锁定")
            return
        }

        if (!trackingActive) return
        val mySession = trackingSessionId

        // Measure live gimbal IMU delta & angular rate for feed-forward compensation and adaptive FPS
        var dImuScreenX = 0f
        var dImuScreenY = 0f
        if (ble.isReady && ble.hasAttitude) {
            val curYaw = ble.yaw
            val curPitch = ble.pitch
            if (hasPrevImu) {
                val dYaw = wrapAngleDeg(curYaw - prevImuYaw)
                val dPitch = wrapAngleDeg(curPitch - prevImuPitch)
                val dtImu = ((nowNs - prevImuNs) * 1e-9f).coerceIn(0.008f, 0.25f)
                val instRate = kotlin.math.hypot(dYaw.toDouble(), dPitch.toDouble()).toFloat() / dtImu
                imuRateDegPerSec = imuRateDegPerSec * 0.70f + instRate * 0.30f

                // Approximate camera angular pixel scale (~60 deg horizontal FoV across viewfinder)
                val pxPerDeg = max(6f, vfCapRect.width() / 60f)
                val effAxis = if (axisMode == 0) detectedAxis else axisMode
                val rawShiftX: Float
                val rawShiftY: Float
                when (effAxis) {
                    1 -> { rawShiftX = dYaw * pxPerDeg; rawShiftY = dPitch * pxPerDeg }
                    2 -> { rawShiftX = -dYaw * pxPerDeg; rawShiftY = -dPitch * pxPerDeg }
                    3 -> { rawShiftX = dPitch * pxPerDeg; rawShiftY = dYaw * pxPerDeg }
                    else -> { rawShiftX = -dPitch * pxPerDeg; rawShiftY = -dYaw * pxPerDeg }
                }
                dImuScreenX = (rawShiftX * imuSignX).coerceIn(-42f, 42f)
                dImuScreenY = (rawShiftY * imuSignY).coerceIn(-42f, 42f)
            }
            prevImuYaw = curYaw
            prevImuPitch = curPitch
            prevImuNs = nowNs
            hasPrevImu = true
        } else {
            hasPrevImu = false
            imuRateDegPerSec = 0f
        }

        // Smart thermal protection + adaptive 30/60 fps pacing:
        // Runs unrestricted (60 fps) when cool/warm; only steps down smoothly at SEVERE/CRITICAL thermal status
        // and auto-recovers as soon as device cools down.
        val thermalSevere = thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        val thermalCritical = thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL
        if (recordEcoMode && (nowNs - lastTrackFrameNs < 44_000_000L)) return
        if (thermalCritical && (nowNs - lastTrackFrameNs < 48_000_000L)) return
        if (thermalSevere && (nowNs - lastTrackFrameNs < 32_000_000L)) return
        val normSpeed = kotlin.math.hypot(velCapX.toDouble(), velCapY.toDouble()).toFloat() / max(1f, vfCapRect.width())
        val isFastMotion = (normSpeed > 0.06f) || (imuRateDegPerSec > 8f) || (lostFrames > 0) || (goodFramesCount < 15)
        if (isFastMotion) {
            highMotionHoldUntilNs = nowNs + 650_000_000L
        }
        val inSlow30Fps = !recordEcoMode && adaptiveFps && (nowNs > highMotionHoldUntilNs)
        if (inSlow30Fps && (nowNs - lastTrackFrameNs < 31_000_000L)) return
        lastTrackFrameNs = nowNs

        fpsCounter++
        if (nowNs - fpsWindowStartNs >= 1_000_000_000L) {
            currentFps = fpsCounter * 1e9f / (nowNs - fpsWindowStartNs)
            fpsCounter = 0
            fpsWindowStartNs = nowNs
        }

        if (lostFrames > 8) {
            // Keep predicting world-space re-emergence center when gimbal pans during occlusion
            if (lastGoodCapCx > 0f && lastGoodCapCy > 0f) {
                lastGoodCapCx = (lastGoodCapCx + dImuScreenX * 0.75f).coerceIn(vfCapRect.left, vfCapRect.right)
                lastGoodCapCy = (lastGoodCapCy + dImuScreenY * 0.75f).coerceIn(vfCapRect.top, vfCapRect.bottom)
            }
            if (nowNs - lastVotSendNs >= 60_000_000L) {
                lastVotSendNs = nowNs
                ble.sendVotBox(false, 0.5f, 0.5f, 0.2f, 0.2f)
            }
            lastDrawnCapBox.setEmpty()
            lastDrawnNormBox.setEmpty()

            val found = asyncRedetectResult
            if (found != null) {
                asyncRedetectResult = null
                gpu.resetPbo()
                t.relock(found.box)
                gCx.reset(); gCy.reset()
                dCx.reset(); dCy.reset(); dW.reset(); dH.reset()
                hasPrevMotion = false
                velCapX = 0f; velCapY = 0f
                lostFrames = 0
                latestAnchorAppSim = 1.0f
                highMotionHoldUntilNs = nowNs + 650_000_000L
                lastDrawnCapBox.set(found.box)
                capToScreenInto(found.box, screenBoxBuf)
                overlayView?.updateTracking(screenBoxBuf, found.score, "${modelShortLabel(modelType)} 已重新找回")
                return
            }

            if (redetectBusy.compareAndSet(false, true)) {
                val snap = readAsyncSnapshotFromGpu(gpu)
                val curLost = lostFrames
                val refCapCx = lastGoodCapCx
                val refCapCy = lastGoodCapCy
                val refInitW = initCapW
                val refInitH = initCapH
                val refVelX = velCapX
                val refVelY = velCapY
                redetectHandler.post {
                    try {
                        if (trackingActive && trackingSessionId == mySession) {
                            val res = runHybridReDetection(
                                t, snap, curLost, refCapCx, refCapCy, refInitW, refInitH, refVelX, refVelY
                            )
                            if (res != null && trackingActive && trackingSessionId == mySession) {
                                redetectPendingBox = null
                                redetectHits = 0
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
                cachedHud = when (hudMode) {
                    2 -> ""
                    0 -> "寻找目标中..."
                    else -> {
                        val bleStr = if (ble.isReady) String.format(Locale.US, "Y%+.0f P%+.0f", ble.yaw, ble.pitch) else "BLE断"
                        "${modelShortLabel(modelType)} 寻找目标中... · $bleStr"
                    }
                }
            }
            overlayView?.updateTracking(null, 0f, cachedHud)
            return
        }

        // State: LOCKED or short COASTING — GLES3 Dual-PBO + ARM64 NEON + IMU feed-forward + Multi-peak gating
        val searchMul = if (lostFrames > 0) 1.30f else 1.0f
        val eraseBandPx = max(12f, 7.5f * resources.displayMetrics.density * scaleX)
        val dtPred = if (hasPrevMotion) ((nowNs - prevTrackNs) * 1e-9f).coerceIn(0.010f, 0.060f) else 0f
        val predDx = (velCapX * dtPred * 0.45f + dImuScreenX * 0.55f).coerceIn(-48f, 48f)
        val predDy = (velCapY * dtPred * 0.45f + dImuScreenY * 0.55f).coerceIn(-48f, 48f)
        var res = t.trackFromGpu(
            gpu, vfCapRect,
            eraseNormBox = if (lastDrawnNormBox.isEmpty) null else lastDrawnNormBox,
            eraseBandPx = eraseBandPx,
            searchScaleMul = searchMul,
            anchorAppSim = latestAnchorAppSim,
            predDx = predDx,
            predDy = predDy,
            allowPboPipeline = !inSlow30Fps && !recordEcoMode && !thermalSevere
        ) ?: return
        if (!trackingActive || trackingSessionId != mySession) return

        val yoloSnapBox = asyncYoloAssistBox
        if (yoloSnapBox != null && isYoloAssisted(modelType) && initYoloClassId >= 0) {
            asyncYoloAssistBox = null
            if (rectIou(res.box, yoloSnapBox) >= 0.34f) {
                // Gentle fusion + softAdjust preserves dynamic template & avoids temporal lag pullback
                val fused = RectF(
                    res.box.left * 0.72f + yoloSnapBox.left * 0.28f,
                    res.box.top * 0.72f + yoloSnapBox.top * 0.28f,
                    res.box.right * 0.72f + yoloSnapBox.right * 0.28f,
                    res.box.bottom * 0.72f + yoloSnapBox.bottom * 0.28f
                )
                t.softAdjust(fused)
                res = VisualTracker.Result(fused, max(res.score, 0.78f), res.inferMs, res.peakMargin)
            }
        }

        if (res.score >= 0.34f) {
            lostFrames = 0
            goodFramesCount++
            val curCx = res.box.centerX()
            val curCy = res.box.centerY()
            if (hasPrevMotion) {
                val dt = ((nowNs - prevTrackNs) * 1e-9f).coerceIn(0.010f, 0.20f)
                val obsDx = curCx - prevTrackCx
                val obsDy = curCy - prevTrackCy
                velCapX = velCapX * 0.65f + (obsDx / dt) * 0.35f
                velCapY = velCapY * 0.65f + (obsDy / dt) * 0.35f

                // Self-verify IMU feed-forward sign during clear high-confidence gimbal pans
                if (res.score >= 0.72f && imuSignCalibSamples < 20) {
                    if (abs(dImuScreenX) > 4f && abs(obsDx) > 3f) {
                        if (dImuScreenX * obsDx < 0f && abs(obsDx) > abs(dImuScreenX) * 0.6f) {
                            imuSignX = -imuSignX
                        }
                        imuSignCalibSamples++
                    }
                    if (abs(dImuScreenY) > 4f && abs(obsDy) > 3f) {
                        if (dImuScreenY * obsDy < 0f && abs(obsDy) > abs(dImuScreenY) * 0.6f) {
                            imuSignY = -imuSignY
                        }
                        imuSignCalibSamples++
                    }
                }
            }
            prevTrackCx = curCx
            prevTrackCy = curCy
            prevTrackNs = nowNs
            hasPrevMotion = true
            lastGoodCapCx = curCx
            lastGoodCapCy = curCy

            val yoloStep = if (thermalSevere) 24 else 12
            val needYolo = !thermalCritical && (isYoloAssisted(modelType) && initYoloClassId >= 0 && (goodFramesCount % yoloStep == 0))
            val needAnchorCheck = (goodFramesCount % 12 == 0)
            val needApp = (res.score >= 0.78f && (goodFramesCount % 18 == 0))
            val needReId = !thermalCritical && (useDeepReId && res.score >= 0.80f && (goodFramesCount % 36 == 0))
            if ((needYolo || needAnchorCheck || needApp || needReId) && redetectBusy.compareAndSet(false, true)) {
                val snap = readAsyncSnapshotFromGpu(gpu)
                val curAsyncBox = capToAsync(res.box, snap)
                val yolo = yoloDetector
                val reid = if (useDeepReId) deepReId else null
                val targetCls = initYoloClassId
                redetectHandler.post {
                    try {
                        if (trackingActive && trackingSessionId == mySession) {
                            val anchorSim = appearance.matchAnchorOnly(
                                snap.buf, snap.w, snap.h, snap.rowStride, snap.pixelStride, curAsyncBox
                            )
                            latestAnchorAppSim = anchorSim
                            if (needApp && anchorSim >= 0.56f) {
                                appearance.addSample(
                                    snap.buf, snap.w, snap.h, snap.rowStride, snap.pixelStride, curAsyncBox
                                )
                            }
                            if (needReId && anchorSim >= 0.62f && reid != null && reid.isAvailable) {
                                reid.addSample(
                                    snap.buf, snap.w, snap.h, snap.rowStride, snap.pixelStride, curAsyncBox
                                )
                            }
                            if (needYolo && targetCls >= 0 && yolo != null && yolo.isAvailable) {
                                val dets = yolo.detect(snap.buf, snap.rowStride, snap.pixelStride, snap.vfAsync, 0.35f)
                                val best = dets.filter { it.classId == targetCls }
                                    .maxByOrNull { rectIou(curAsyncBox, it.box) }
                                if (best != null && rectIou(curAsyncBox, best.box) >= 0.34f) {
                                    val candSim = appearance.match(
                                        snap.buf, snap.w, snap.h, snap.rowStride, snap.pixelStride, best.box
                                    )
                                    if (candSim >= 0.45f) {
                                        asyncYoloAssistBox = asyncToCap(best.box, snap)
                                    }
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
            velCapX *= 0.80f
            velCapY *= 0.80f
            if (lostFrames == 9) {
                ble.sendVotBox(false, 0.5f, 0.5f, 0.2f, 0.2f)
                asyncRedetectResult = null
                redetectHandler.post {
                    redetectPendingBox = null
                    redetectHits = 0
                }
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

        if (nowNs - lastVotSendNs >= 22_000_000L) {
            lastVotSendNs = nowNs
            val deadzone = when (scenePreset) {
                0 -> 0.030f; 2 -> 0.006f; 3 -> 0.015f; else -> 0.020f
            }
            val rampFrames = when (scenePreset) {
                0 -> 35; 2 -> 4; 3 -> 15; else -> 20
            }
            val rampMin = if (scenePreset == 2) 0.35f else 0.18f
            val gain = when (trackSpeedLevel) {
                0 -> 0.80f; 2 -> 1.45f; else -> 1.05f
            }
            val leadSec = when {
                scenePreset == 0 -> 0f
                trackSpeedLevel == 2 -> 0.042f
                trackSpeedLevel == 1 -> 0.024f
                else -> 0.012f
            }
            val normVx = (velCapX / max(1f, vfCapRect.width())).coerceIn(-1.5f, 1.5f)
            val normVy = (velCapY / max(1f, vfCapRect.height())).coerceIn(-1.5f, 1.5f)
            val leadX = if (abs(normVx) > 0.05f) (normVx * leadSec).coerceIn(-0.06f, 0.06f) else 0f
            val leadY = if (abs(normVy) > 0.05f) (normVy * leadSec).coerceIn(-0.06f, 0.06f) else 0f

            val rampK = (goodFramesCount.toFloat() / rampFrames).coerceIn(rampMin, 1.0f)
            val rawErrX = applySoftDeadzone((gx + leadX) - 0.5f, deadzone)
            val rawErrY = applySoftDeadzone((gy + leadY) - 0.5f, deadzone)
            val nlBoostX = if (trackSpeedLevel == 2) (1f + 0.35f * kotlin.math.min(0.5f, abs(rawErrX))) else 1f
            val nlBoostY = if (trackSpeedLevel == 2) (1f + 0.35f * kotlin.math.min(0.5f, abs(rawErrY))) else 1f
            val errX = rawErrX * gain * nlBoostX * rampK
            val errY = rawErrY * gain * nlBoostY * rampK
            val sxAdj = (0.5f + errX).coerceIn(0.02f, 0.98f)
            val syAdj = (0.5f + errY).coerceIn(0.02f, 0.98f)

            val effAxis = if (axisMode == 0) detectedAxis else axisMode
            val isScreenLand = screenW > screenH
            val gcx: Float; val gcy: Float; val gw: Float; val gh: Float
            if (!isScreenLand) {
                // System camera locks its display buffer to portrait (W < H) even when the gimbal rotates
                // physically to landscape:
                // - effAxis 1 (roll ≈ -90°, portrait upright): gcx = sy, gcy = 1-sx (hardware verified)
                // - effAxis 3 (roll ≈ 0°, phone rotated 90° CW, top on RIGHT, targetRot = -90°):
                //     world-right = 1-sy, world-down = sx -> gcx = 1-sy, gcy = sx
                // - effAxis 4 (roll ≈ ±180°, phone rotated 90° CCW, top on LEFT, targetRot = +90°):
                //     world-right = sy, world-down = 1-sx -> gcx = sy, gcy = 1-sx
                when (effAxis) {
                    1, 4 -> { gcx = syAdj; gcy = 1f - sxAdj; gw = vh; gh = vw }
                    else -> { gcx = 1f - syAdj; gcy = sxAdj; gw = vh; gh = vw }
                }
            } else {
                when (effAxis) {
                    1 -> { gcx = syAdj; gcy = 1f - sxAdj; gw = vh; gh = vw }
                    2 -> { gcx = 1f - syAdj; gcy = sxAdj; gw = vh; gh = vw }
                    3 -> { gcx = sxAdj; gcy = syAdj; gw = vw; gh = vh }
                    else -> { gcx = 1f - sxAdj; gcy = 1f - syAdj; gw = vw; gh = vh }
                }
            }
            ble.sendVotBox(lostFrames <= 8, gcx, gcy, gw, gh)
        }

        if (nowNs - lastHudUpdateNs >= 200_000_000L) {
            lastHudUpdateNs = nowNs
            cachedHud = when (hudMode) {
                2 -> ""
                0 -> {
                    val batStr = if (ble.isReady && ble.batteryPercent >= 0) " · ${ble.batteryPercent}%" else ""
                    String.format(Locale.US, "%s · %.0ffps%s", modelShortLabel(modelType), currentFps, batStr)
                }
                else -> {
                    val bleStr = if (ble.isReady) {
                        val batStr = if (ble.batteryPercent >= 0) " ${ble.batteryPercent}%" else ""
                        String.format(Locale.US, "Y%+.0f P%+.0f M%d%s", ble.yaw, ble.pitch, ble.workMode, batStr)
                    } else {
                        "BLE断"
                    }
                    val glTag = if (gpu.isGles3) "GL3" else "GL2"
                    val thTag = if (thermalSevere) " 温控" else ""
                    String.format(
                        Locale.US, "%s[%s+%s] %.1fms %.0ffps%s · %.0f%% · %s",
                        modelShortLabel(modelType), glTag, activeBackendTag, res.inferMs, currentFps, thTag, res.score * 100f, bleStr
                    )
                }
            }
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

    private fun wrapAngleDeg(deg: Float): Float {
        var d = deg % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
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
        t: VisualTracker,
        snap: AsyncSnapshot,
        curLostFrames: Int,
        refCapCx: Float,
        refCapCy: Float,
        refInitW: Float,
        refInitH: Float,
        refVelCapX: Float,
        refVelCapY: Float
    ): VisualTracker.Result? {
        var bestCand: VisualTracker.Result? = null
        var bestAppSim = 0f
        var bestCombined = 0f
        var bestFromClassYolo = false

        val buf = snap.buf
        val aw = snap.w
        val ah = snap.h
        val rowStride = snap.rowStride
        val pixelStride = snap.pixelStride

        val isSmall = (scenePreset == 3) || (kotlin.math.min(refInitW, refInitH) < 64f)
        val aScaleX = aw.toFloat() / snap.capW
        val aScaleY = ah.toFloat() / snap.capH
        val initAsyncW = refInitW * aScaleX
        val initAsyncH = refInitH * aScaleY
        val vfA = snap.vfAsync
        val cleanRoi = RectF(vfA.left, vfA.top, vfA.right, vfA.top + vfA.height() * 0.89f)

        val reid = if (useDeepReId) deepReId else null

        fun consider(probe: VisualTracker.Result?, minScore: Float, minApp: Float, classMatched: Boolean) {
            if (probe == null || probe.score < minScore) return
            val handSim = appearance.match(buf, aw, ah, rowStride, pixelStride, probe.box)
            val appSim = if (reid != null && reid.isAvailable && !isSmall) {
                val deepSim = reid.match(buf, aw, ah, rowStride, pixelStride, probe.box)
                deepSim * 0.55f + handSim * 0.45f
            } else {
                handSim
            }
            val effMinApp = if (isSmall) max(0.36f, minApp * 0.78f) else minApp
            if (appSim >= effMinApp) {
                val combined = probe.score * 0.58f + appSim * 0.42f + if (classMatched) 0.08f else 0f
                if (combined > bestCombined) {
                    bestCombined = combined
                    bestCand = VisualTracker.Result(asyncToCap(probe.box, snap), probe.score, probe.inferMs, probe.peakMargin)
                    bestAppSim = appSim
                    bestFromClassYolo = classMatched
                }
            }
        }

        // Prong 1: Local + directional motion / edge-reentry priority probe before global scan
        val refAsyncCx = refCapCx * aScaleX
        val refAsyncCy = refCapCy * aScaleY
        if (refCapCx > 0f && refCapCy > 0f) {
            val localProbe = t.probeAt(
                buf, aw, ah, rowStride, pixelStride,
                refAsyncCx, refAsyncCy, initAsyncW, initAsyncH, cleanRoi
            )
            consider(localProbe, minScore = 0.54f, minApp = 0.40f, classMatched = false)

            if (bestCand == null || bestCand!!.score < 0.72f) {
                val velAsyncX = refVelCapX * aScaleX
                val velAsyncY = refVelCapY * aScaleY
                val speed = kotlin.math.hypot(velAsyncX.toDouble(), velAsyncY.toDouble()).toFloat()
                if (speed > 18f) {
                    val dirX = velAsyncX / speed
                    val dirY = velAsyncY / speed
                    val step = max(cleanRoi.width() * 0.22f, max(initAsyncW, initAsyncH) * 1.15f)
                    val padX = minOf(cleanRoi.width() * 0.25f, initAsyncW * 0.45f)
                    val padY = minOf(cleanRoi.height() * 0.25f, initAsyncH * 0.45f)
                    val fwdCx = (refAsyncCx + dirX * step).coerceIn(cleanRoi.left + padX, cleanRoi.right - padX)
                    val fwdCy = (refAsyncCy + dirY * step).coerceIn(cleanRoi.top + padY, cleanRoi.bottom - padY)
                    val fwdProbe = t.probeAt(
                        buf, aw, ah, rowStride, pixelStride,
                        fwdCx, fwdCy, initAsyncW, initAsyncH, cleanRoi
                    )
                    consider(fwdProbe, minScore = 0.54f, minApp = 0.40f, classMatched = false)
                }
            }
        }

        // Prong 2: Multi-scale global grid (4x4 for small targets, 3x3 for normal)
        if (bestCand == null || bestCand.score < 0.72f) {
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
                    buf, aw, ah, rowStride, pixelStride,
                    probeCx, probeCy, initAsyncW * sc, initAsyncH * sc, cleanRoi
                )
                consider(probe, minScore = 0.54f, minApp = 0.42f, classMatched = false)
            }
        }

        // Prong 3: Class-aware full-frame NNAPI FP16 YOLOv8n
        val yolo = yoloDetector
        if ((!isSmall || initYoloClassId >= 0) &&
            (bestCand == null || bestCand.score < 0.70f) &&
            yolo != null && yolo.isAvailable && (curLostFrames % 2 == 0)
        ) {
            val dets = yolo.detect(buf, rowStride, pixelStride, cleanRoi, 0.25f)
            val prioritized = if (initYoloClassId >= 0) {
                val sameClass = dets.filter { it.classId == initYoloClassId }
                if (sameClass.isNotEmpty()) sameClass else dets
            } else {
                dets
            }
            val roiDiag = max(1f, kotlin.math.hypot(cleanRoi.width().toDouble(), cleanRoi.height().toDouble()).toFloat())
            val topCands = prioritized.map { d ->
                val app = appearance.match(buf, aw, ah, rowStride, pixelStride, d.box)
                val proxBonus = if (refCapCx > 0f && refCapCy > 0f) {
                    val dist = kotlin.math.hypot(
                        (d.box.centerX() - refAsyncCx).toDouble(),
                        (d.box.centerY() - refAsyncCy).toDouble()
                    ).toFloat()
                    0.12f * (1f - (dist / roiDiag).coerceIn(0f, 1f))
                } else 0f
                d to (app + proxBonus)
            }.sortedByDescending { it.second }.take(3)

            for ((det, _) in topCands) {
                val clsMatch = (initYoloClassId >= 0 && det.classId == initYoloClassId)
                val probe = t.probeAt(
                    buf, aw, ah, rowStride, pixelStride,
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
            if (dist < max(70f, max(refInitW, refInitH) * 1.4f)) {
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
        isProjectionActive = false
        runCatching { powerManager?.removeThermalStatusListener(thermalListener) }
        ble.removeListener(this)
        uiHandler.removeCallbacks(fgMonitorTask)
        pendingShootTask?.let { uiHandler.removeCallbacks(it) }; pendingShootTask = null
        pendingSwitchTask?.let { uiHandler.removeCallbacks(it) }; pendingSwitchTask = null
        trackingSessionId++
        trackingActive = false
        pendingInitScreenBox = null
        virtualDisplay?.release(); virtualDisplay = null
        mediaProjection?.stop(); mediaProjection = null
        removeOverlays()
        // Drain ReDetectWorker BEFORE closing tracker on VisionTrack so probeAt() never races tracker.close()
        redetectHandler.post {
            yoloDetector?.close()
            yoloDetector = null
            deepReId?.close()
            deepReId = null
            visionHandler.post {
                gpuCapture?.release()
                gpuCapture = null
                tracker?.close()
                tracker = null
                visionThread.quitSafely()
            }
            redetectThread.quitSafely()
        }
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
