package com.liu233.omtracker

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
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
import android.util.Log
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
            BuildConfig.APPLICATION_ID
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
    private lateinit var phoneOrientation: PhoneOrientation
    private lateinit var redetectThread: HandlerThread
    private lateinit var redetectHandler: Handler

    private var overlayView: OverlayView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    @Volatile private var selectOverlayView: OverlayView? = null
    private var controlBar: LinearLayout? = null
    private var barParams: WindowManager.LayoutParams? = null
    private var btnSelect: TextView? = null
    private var btnStop: TextView? = null
    private var btnRotate: TextView? = null
    private var btnModel: TextView? = null
    private var btnAxis: TextView? = null
    private var btnZoom: TextView? = null
    private val zoomStops = floatArrayOf(0f, 1f, 2f, 3.2f, 5f, 10f, 20f, 30f)
    @Volatile private var zoomIndex = 0
    @Volatile private var autoZoom = 1f
    private val cameraZoom = CameraZoom()
    private val zoomStrip = ByteBuffer.allocateDirect(CameraZoom.W * CameraZoom.H * 4)
    private var lastZoomSampleNs = 0L
    private var lastTrackingZoom = 1f

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var gpuCapture: GpuFrameCapture? = null

    private var screenW = 1200
    private var screenH = 2670
    @Volatile private var displayRotation = 0
    private var capW = 900
    private var capH = 2002
    private var asyncW = 450
    private var asyncH = 1001
    private var scaleX = 1f
    private var scaleY = 1f
    private val vfScreenRect = RectF()
    private val vfCapRect = RectF()
    private val vfAsyncRect = RectF()
    private var stabilizedVideo = false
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
    @Volatile private var modelType = "fear_yolo"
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
    private val selectionToken = Any()
    @Volatile private var trackingActive = false
    @Volatile private var selectedConnection: ConnectionState? = null
    @Volatile private var trackingSessionId = 0
    @Volatile private var overlaysVisible = true
    @Volatile private var latestAnchorAppSim = 1.0f

    private var lostFrames = 0
    private var goodFramesCount = 0
    private var gridScanCursor = 0
    private val recoveryLocator = RecoveryLocator()
    private val recoveryGate = RecoveryGate()
    private val localSearch = LocalSearch()
    private var lastGoodCapW = 60f
    private var lastGoodCapH = 60f
    private var searching = false
    private var firstMissNs = 0L
    private var lastGoodCapCx = 0f
    private var lastGoodCapCy = 0f
    private val searchX = SearchMotion()
    private val searchY = SearchMotion()
    // Keep the last trusted direction for re-detection while the short-term estimate decays.
    private var searchVelocityX = 0f
    private var searchVelocityY = 0f
    @Volatile private var initYoloClassId = -1
    private val votPacer = VotPacer()
    private val votStart = VotStartGuard()
    private var votConnection: ConnectionState? = null
    private var lastStopNs = 0L
    private var lastTrackFrameNs = 0L
    private val ecoPacer = EcoPacer()
    private var lastHudUpdateNs = 0L
    private var lastRoiDetectNs = 0L
    @Volatile private var selectionFinishedNs = 0L
    @Volatile private var lastPreviewNs = 0L
    private var lastPanLogNs = 0L
    private val checkPreview = object : Runnable {
        override fun run() {
            if (!trackingActive || !isProjectionActive) return
            if (previewExpired(System.nanoTime())) {
                stopTrackingTarget()
                overlayView?.updateHud("取景中断，已停止跟随，请重新框选")
                if (BuildConfig.DEBUG) Log.w("OmGimbal", "Stopped stale preview session")
            } else uiHandler.postDelayed(this, 200L)
        }
    }

    private fun previewExpired(now: Long) =
        now - maxOf(lastPreviewNs, selectionFinishedNs) > 500_000_000L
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
    private data class Recovery(val result: VisualTracker.Result, val frameNs: Long, val session: Int)
    @Volatile private var asyncRedetectResult: Recovery? = null
    private data class DetectionCorrection(
        val box: RectF, val sourceX: Float, val sourceY: Float, val frameNs: Long, val session: Int
    )
    @Volatile private var asyncYoloAssistBox: DetectionCorrection? = null

    private var resolvedCameraPkg: String = FALLBACK_CAMERA_PKG
    private val knownCameraPkgs = HashSet<String>()
    private var lastDetectedPkg: String? = FALLBACK_CAMERA_PKG
    private var nonCameraStreak = 0
    private var serviceStartMs = 0L

    private val appearance = AppearanceMatcher()
    private val responseX = TrackingResponse()
    private val responseY = TrackingResponse()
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
        phoneOrientation = PhoneOrientation(this, visionHandler)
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

    private fun setDefaultViewfinder() {
        stabilizedVideo = false
        fun set(rect: RectF, w: Int, h: Int) {
            if (screenW > screenH) rect.set(w * 0.08f, 0f, w * 0.88f, h.toFloat())
            else rect.set(0f, h * VF_TOP_FRAC, w.toFloat(), h * VF_BOTTOM_FRAC)
        }
        set(vfScreenRect, screenW, screenH)
        set(vfCapRect, capW, capH)
        set(vfAsyncRect, asyncW, asyncH)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isProjectionActive) return
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        @Suppress("DEPRECATION")
        val rotation = wm.defaultDisplay.rotation
        if (dm.widthPixels != screenW || dm.heightPixels != screenH || rotation != displayRotation) {
            val newScreenW = dm.widthPixels
            val newScreenH = dm.heightPixels
            val targetCapW = if (recordEcoMode && scenePreset != 3) 640f else 900f
            val ratio = if (newScreenW > targetCapW) targetCapW / newScreenW else 1.0f
            val newCapW = max(240, (newScreenW * ratio).roundToInt() and 1.inv())
            val newCapH = max(240, (newScreenH * ratio).roundToInt() and 1.inv())
            val newAsyncW = if (scenePreset == 3) newCapW else max(180, (newCapW / 2) and 1.inv())
            val newAsyncH = if (scenePreset == 3) newCapH else max(180, (newCapH / 2) and 1.inv())
            // Invalidate callbacks, coasting and any delayed box selection in the old geometry.
            val wasTracking = trackingActive
            stopTrackingTarget()
            if (wasTracking) overlayView?.updateHud("取景方向已改变，请重新框选")
            val dpi = dm.densityDpi
            // Apply all capture/geometry updates strictly on VisionTrack thread to avoid data races
            visionHandler.post {
                displayRotation = rotation
                screenW = newScreenW
                screenH = newScreenH
                capW = newCapW
                capH = newCapH
                asyncW = newAsyncW
                asyncH = newAsyncH
                scaleX = capW.toFloat() / screenW
                scaleY = capH.toFloat() / screenH
                setDefaultViewfinder()
                overlayView?.setViewfinderRect(vfScreenRect)
                lastRoiDetectNs = 0L
                gpuCapture?.release()
                val gc = GpuFrameCapture(capW, capH, visionHandler) { onGpuFrameAvailable() }
                gpuCapture = gc
                virtualDisplay?.resize(capW, capH, dpi)
                virtualDisplay?.surface = gc.surface
            }
        }
    }


    private var pendingButtonTask: Runnable? = null
    private var pendingButtonCode = 0

    private fun cancelPendingButton() {
        pendingButtonTask?.let { uiHandler.removeCallbacks(it) }
        pendingButtonTask = null
    }

    override fun onHardwareButton(buttonCode: Int) {
        if (!overlaysVisible || (buttonCode != 0x01 && buttonCode != 0x10)) return
        val connection = ble.state
        val session = trackingSessionId
        uiHandler.post {
            fun stillCurrent() = isProjectionActive && overlaysVisible && session == trackingSessionId &&
                connection === ble.state && connection.ready && selectOverlayView == null
            if (!stillCurrent()) return@post
            // While tracking, give the other key 240 ms to turn this into a stop.
            // The chord works independently of the accessibility camera actions.
            val chord = trackingActive && pendingButtonTask != null && pendingButtonCode != buttonCode
            cancelPendingButton()
            if (chord) {
                stopTrackingTarget()
                Toast.makeText(this, "已停止追踪", Toast.LENGTH_SHORT).show()
                return@post
            }
            val task = Runnable {
                pendingButtonTask = null
                if (!stillCurrent()) return@Runnable
                if (!GimbalKeyAccessibilityService.isEnabled) {
                    Toast.makeText(this, "请在 OM Tracker「设置」中开启手柄按键映射（无障碍）", Toast.LENGTH_SHORT).show()
                    return@Runnable
                }
                // A delayed tap must never land in another app or on a selection overlay.
                val activePackage = GimbalKeyAccessibilityService.instance?.rootInActiveWindow?.packageName
                if (activePackage?.toString() !in knownCameraPkgs) return@Runnable
                if (buttonCode == 0x01) GimbalKeyAccessibilityService.triggerShutter(screenW, screenH)
                else GimbalKeyAccessibilityService.triggerSwitchCamera(screenW, screenH)
            }
            if (trackingActive) {
                pendingButtonCode = buttonCode
                pendingButtonTask = task
                uiHandler.postDelayed(task, 240L)
            } else task.run()
        }
    }

    override fun onStateChanged(state: ConnectionState) {
        val selected = selectedConnection
        uiHandler.post {
            if (controlBar == null) return@post
            if (selected != null && selected !== state && selectedConnection === selected) {
                stopTrackingTarget()
                if (hudMode != 2) overlayView?.updateHud(
                    if (state.ready && !state.canTrack) state.message else "云台连接变化，请重新框选"
                )
            }
            if (state.switchingTo != null) {
                // A manual axis override for the old mounting direction may now point the wrong way.
                axisMode = 0
                if (hudMode != 2) overlayView?.updateHud(state.message)
            }
            applyBarOrientation()
        }
    }

    override fun onOrientationResult(message: String) {
        uiHandler.post {
            if (!overlaysVisible || controlBar == null) return@post
            if (hudMode != 2) overlayView?.updateHud(message)
            else Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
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
        val link = ble.state
        val rotating = link.switchingTo != null
        btnRotate?.apply {
            val canSwitchOrient = link.ready && link.target?.model.let {
                it != null && it != GimbalModel.UNKNOWN && it != GimbalModel.OMSE
            }
            visibility = if (canSwitchOrient) View.VISIBLE else View.GONE
            text = if (rotating) "转动" else if (isLandscapePhysical) "转竖" else "转横"
            contentDescription = if (rotating) link.message else "旋转手机夹，${text}拍"
            isEnabled = !rotating
        }
        btnSelect?.isEnabled = !rotating
        btnAxis?.isEnabled = !rotating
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
        overlayView?.hudVisible = hudMode != 2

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
            cancelPendingButton()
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
        cancelPendingButton()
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
        @Suppress("DEPRECATION")
        displayRotation = wm.defaultDisplay.rotation

        // Dynamic capture width: 900px for crisp small-target detail, 640px in 4K record-eco mode (unless small-target preset)
        val targetCapW = if (recordEcoMode && scenePreset != 3) 640f else 900f
        val ratio = if (screenW > targetCapW) targetCapW / screenW else 1.0f
        capW = max(240, (screenW * ratio).roundToInt() and 1.inv())
        capH = max(240, (screenH * ratio).roundToInt() and 1.inv())
        asyncW = if (scenePreset == 3) capW else max(180, (capW / 2) and 1.inv())
        asyncH = if (scenePreset == 3) capH else max(180, (capH / 2) and 1.inv())
        scaleX = capW.toFloat() / screenW
        scaleY = capH.toFloat() / screenH

        setDefaultViewfinder()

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
            hudVisible = hudMode != 2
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
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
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
                if (ble.state.switchingTo != null) return@setOnClickListener
                ble.sendReturnCenter()
                if (hudMode != 2) {
                    overlayView?.updateHud(if (hudMode == 0) "已请求回中" else "已请求回中（保持当前模式 M${ble.workMode}）")
                }
            }
        }
        controlBar!!.addView(btnCenter)

        btnRotate = makePillItem("转向", Color.WHITE, true).apply {
            setOnClickListener { ble.switchOrientation() }
        }
        controlBar!!.addView(btnRotate)

        controlBar!!.addView(makeDivider())

        btnModel = makePillItem(modelShortLabel(modelType), Color.WHITE, true).apply {
            setOnClickListener {
                modelType = when (modelType) {
                    "fear_yolo" -> "fear"
                    "fear" -> "person"
                    "person" -> "vit"
                    "vit" -> "nano"
                    "nano" -> if (MimoBundle.ready(noBackupFilesDir)) "mimo" else "fear_yolo"
                    else -> "fear_yolo"
                }
                text = modelShortLabel(modelType)
                stopTrackingTarget()
                loadTrackerAsync(modelType)
            }
        }
        controlBar!!.addView(btnModel)

        btnZoom = makePillItem("", Color.WHITE, true).apply {
            textSize = 10f
            setOnClickListener {
                zoomIndex = (zoomIndex + 1) % zoomStops.size
                updateZoomButton()
                val status = if (zoomIndex == 0) "自动识别倍率" else "手动补偿 $text，长按恢复自动"
                android.widget.Toast.makeText(this@TrackerService, status, android.widget.Toast.LENGTH_SHORT).show()
            }
            setOnLongClickListener {
                zoomIndex = 0
                updateZoomButton()
                android.widget.Toast.makeText(this@TrackerService, "自动识别倍率", android.widget.Toast.LENGTH_SHORT).show()
                true
            }
        }
        controlBar!!.addView(btnZoom)
        updateZoomButton()

        btnAxis = makePillItem(if (isLandscapePhysical) "横" else "竖", Color.argb(220, 255, 255, 255), true).apply {
            contentDescription = "调整追踪坐标轴"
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
        // Reserve space for the drag handle, separator, bar padding and eight pairs of margins.
        val cell = minOf((36 * d).roundToInt(), (minOf(screenW, screenH) - (84 * d).roundToInt()) / 8)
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
        } else {
            updateStopButtonState(false)
        }
        // A virtual display may remain registered after it stopped delivering camera frames.
        // Reattach only our existing surface within the user's active projection.
        if (System.nanoTime() - lastPreviewNs > 500_000_000L) {
            visionHandler.post {
                val display = virtualDisplay ?: return@post
                val surface = gpuCapture?.surface ?: return@post
                if (isProjectionActive && surface.isValid && System.nanoTime() - lastPreviewNs > 500_000_000L) {
                    runCatching {
                        display.surface = null
                        display.surface = surface
                    }.onFailure { Log.w("OmGimbal", "Could not reattach preview", it) }
                }
            }
        }
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }
        val sv = OverlayView(this).apply {
            hudVisible = false
            setViewfinderRect(vfScreenRect)
            setSelectMode(true)
            setOnBoxSelectedListener { screenRect ->
                dismissSelectOverlay()
                if (screenRect != null) {
                    asyncRedetectResult = null
                    asyncYoloAssistBox = null
                    latestAnchorAppSim = 1.0f
                    updateStopButtonState(true)
                    // Wait for the selection overlay to leave the captured image.
                    val selectionSession = ++trackingSessionId
                    selectedConnection = ble.state
                    selectionFinishedNs = System.nanoTime()
                    val targetBox = RectF(screenRect)
                    uiHandler.postDelayed({
                        if (trackingSessionId != selectionSession || !overlaysVisible) return@postDelayed
                        pendingInitScreenBox = targetBox
                        trackingActive = true
                        uiHandler.removeCallbacks(checkPreview)
                        uiHandler.postDelayed(checkPreview, 500L)
                    }, selectionToken, 90L)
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
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        selectOverlayView = sv
        updateSelectHighlight(true)
        runCatching { wm.addView(sv, sp) }
    }

    private fun dismissSelectOverlay() {
        uiHandler.removeCallbacksAndMessages(selectionToken)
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
        "mimo" -> "Mimo"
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

    private fun fallbackFromMimo() {
        uiHandler.post {
            if (modelType != "mimo" || !isProjectionActive) return@post
            stopTrackingTarget()
            modelType = "vit"
            btnModel?.text = modelShortLabel(modelType)
            android.widget.Toast.makeText(this, "Mimo 不可用，已切换至 VitTrack，请重新框选",
                android.widget.Toast.LENGTH_LONG).show()
            loadTrackerAsync(modelType)
        }
    }

    private fun loadTrackerAsync(type: String) {
        if (hudMode != 2) overlayView?.updateHud("正在加载 ${modelShortLabel(type)}...")
        val npuFlag = useNpu
        val reidFlag = useDeepReId && type != "mimo"
        // Serialize teardown/reload of worker models on ReDetectWorker so hot-switching NPU/DeepReId always takes effect cleanly
        redetectHandler.post {
            val needsYolo = type != "mimo"
            val needRebuildYolo = needsYolo != (yoloDetector != null) || loadedUseNpu != npuFlag
            val needRebuildReId = (loadedUseNpu != npuFlag) || (loadedUseDeepReId != reidFlag)
            if (needRebuildYolo) {
                yoloDetector?.close()
                yoloDetector = if (needsYolo) runCatching { YoloReDetector(this, npuFlag) }.getOrNull() else null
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

            visionHandler.post load@{
                if (type != modelType) return@load
                tracker?.close()
                tracker = null
                runCatching {
                    when (type) {
                        "mimo" -> {
                            tracker = MimoTracker(applicationContext)
                            activeBackendTag = "本地"
                        }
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
                    if (type == "mimo") fallbackFromMimo()
                }
            }
        }
    }

    private fun resetResponse() {
        searchX.reset()
        searchY.reset()
        searchVelocityX = 0f
        searchVelocityY = 0f
        responseX.reset()
        responseY.reset()
        dW.reset()
        dH.reset()
        votPacer.reset()
        votStart.restart()
        lastStopNs = 0L
        goodFramesCount = 0
    }

    private fun stopTrackingTarget() {
        uiHandler.removeCallbacks(checkPreview)
        cancelPendingButton()
        val wasActive = trackingActive
        val endedSession = ++trackingSessionId
        trackingActive = false
        selectedConnection = null
        if (wasActive) {
            val connection = ble.state
            ble.sendVotBox(false, 0.5f, 0.5f, 0.2f, 0.2f)
            // Repeat an unacknowledged stop without blocking capture or hitting a new session.
            for (i in 1..4) {
                uiHandler.postDelayed({
                    if (trackingSessionId == endedSession && !trackingActive && connection === ble.state) {
                        ble.sendVotBox(false, 0.5f, 0.5f, 0.2f, 0.2f)
                    }
                }, i * 25L)
            }
        }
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
            recoveryGate.clear()
            gridScanCursor = 0
        }
        visionHandler.post {
            phoneOrientation.stop()
            votConnection = null
            (tracker as? MimoTracker)?.stop()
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
            resetResponse()
        }
    }

    private fun readAsyncSnapshotFromGpu(gpu: GpuFrameCapture, privateCopy: Boolean = false): AsyncSnapshot {
        val aw = asyncW
        val ah = asyncH
        val needed = aw * ah * 4
        var dst = if (privateCopy) null else asyncFrameBuf
        if (dst == null || dst.capacity() < needed) {
            dst = ByteBuffer.allocateDirect(needed)
            if (!privateCopy) asyncFrameBuf = dst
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

    private fun zoomValue() = zoomStops[zoomIndex].takeIf { it > 0f } ?: autoZoom

    private fun updateZoomButton() {
        val value = zoomValue().toString().removeSuffix(".0")
        btnZoom?.apply {
            text = "$value×"
            val auto = zoomIndex == 0
            contentDescription = (if (auto) "自动" else "手动") + "倍率补偿 $value 倍，长按恢复自动"
            setTextColor(if (auto) Color.WHITE else Color.rgb(255, 203, 98))
        }
    }

    private fun xiaomiLayout() = resolvedCameraPkg == FALLBACK_CAMERA_PKG &&
        Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) && screenW.toFloat() / screenH in .445f.. .455f

    private fun sampleZoom(gpu: GpuFrameCapture, nowNs: Long) {
        if (!xiaomiLayout() || selectOverlayView != null) return
        if (pendingInitScreenBox == null && nowNs - lastZoomSampleNs < 240_000_000L) return
        lastZoomSampleNs = nowNs
        gpu.readRegionRgba(.25f, .696f, .75f, .730f, CameraZoom.W, CameraZoom.H, zoomStrip)
        cameraZoom.observe(CameraZoom.read(zoomStrip))
        if (autoZoom != cameraZoom.detected) {
            autoZoom = cameraZoom.detected
            if (BuildConfig.DEBUG) Log.d("OmGimbal", "Camera zoom=$autoZoom")
            uiHandler.post { updateZoomButton() }
        }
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

        var topY: Int? = null
        // Scan strictly between 9:16 Video top (11.5%) and 3:4 Photo top (16.5%) so dark scenes never overshoot
        for (y in (h * 0.115f).toInt()..(h * 0.165f).toInt() step 2) {
            if (rowAvgLuma(y, topSampleCols) > 16f && rowAvgLuma(minOf(h - 1, y + 3), topSampleCols) > 16f) {
                topY = y
                break
            }
        }
        var botY: Int? = null
        for (y in (h * 0.94f).toInt() downTo (h * 0.65f).toInt() step 2) {
            if (rowAvgLuma(y, botSampleCols) > 16f && rowAvgLuma(maxOf(0, y - 3), botSampleCols) > 16f) {
                botY = y
                break
            }
        }
        val top = topY?.toFloat()?.div(h)
        val bottom = botY?.toFloat()?.div(h)
        val xiaomi = xiaomiLayout()
        val bounds = if (xiaomi) {
            PreviewBounds.xiaomiControls(screenW, screenH, buf, w, h, rowStride, pixelStride)
                ?: PreviewBounds.xiaomi(screenW, screenH, top, bottom) ?: return
        } else PreviewBounds(top ?: VF_TOP_FRAC, bottom ?: VF_BOTTOM_FRAC)
        if (bounds.bottom - bounds.top >= .45f && selectOverlayView == null) {
            val topFrac = bounds.top
            val botFrac = bounds.bottom
            val video = xiaomi && bounds.isWideVideo
            if (BuildConfig.DEBUG && (stabilizedVideo != video || vfScreenRect.top != screenH * topFrac || vfScreenRect.bottom != screenH * botFrac)) {
                Log.d("OmGimbal", "Preview bounds=${screenH * topFrac}..${screenH * botFrac} edges=$top..$bottom video=$video")
            }
            stabilizedVideo = video
            vfCapRect.set(0f, capH * topFrac, capW.toFloat(), capH * botFrac)
            vfAsyncRect.set(0f, asyncH * topFrac, asyncW.toFloat(), asyncH * botFrac)
            vfScreenRect.set(0f, screenH * topFrac, screenW.toFloat(), screenH * botFrac)
            overlayView?.setViewfinderRect(vfScreenRect)
        }
    }

    private fun onGpuFrameAvailable() {
        val gpu = gpuCapture ?: return
        gpu.updateFrame()
        val nowNs = System.nanoTime()
        // Never let a late callback seed an abandoned selection or resume an old target.
        // Leave the expired timestamp intact until the UI watchdog cancels the session.
        if (trackingActive && previewExpired(nowNs)) return
        lastPreviewNs = nowNs
        val t = tracker ?: return
        if (!overlaysVisible) return
        sampleZoom(gpu, nowNs)
        val zoom = zoomValue().coerceAtLeast(1f)

        if (!trackingActive && pendingInitScreenBox == null && selectOverlayView == null &&
            nowNs - selectionFinishedNs >= 200_000_000L && nowNs - lastRoiDetectNs >= 500_000_000L) {
            lastRoiDetectNs = nowNs
            if (redetectBusy.compareAndSet(false, true)) {
                val snap = readAsyncSnapshotFromGpu(gpu)
                autoDetectViewfinderBounds(snap.buf, snap.w, snap.h, snap.rowStride, snap.pixelStride)
                redetectBusy.set(false)
            }
            return
        }

        if (!trackingActive) return

        val initScreen = pendingInitScreenBox
        if (initScreen != null) {
            lastTrackingZoom = zoom
            pendingInitScreenBox = null
            val mySession = trackingSessionId
            resetResponse()
            lastDrawnCapBox.setEmpty()
            lastDrawnNormBox.setEmpty()
            latestAnchorAppSim = 1.0f
            hasPrevMotion = false
            velCapX = 0f; velCapY = 0f
            hasPrevImu = false
            imuRateDegPerSec = 0f
            imuSignCalibSamples = 0
            highMotionHoldUntilNs = nowNs + 650_000_000L
            val drawn = RectF(
                initScreen.left * scaleX,
                initScreen.top * scaleY,
                initScreen.right * scaleX,
                initScreen.bottom * scaleY
            )
            val initCap = if (t is VitTrackTracker) localSearch.refine(gpu, drawn) else drawn
            if (!t.initFromGpu(gpu, initCap, vfCapRect)) {
                if (trackingSessionId != mySession) return
                trackingActive = false
                updateStopButtonState(false)
                overlayView?.updateTracking(null, 0f, "${t.name} 初始化失败")
                if (t is MimoTracker && t.failed) fallbackFromMimo()
                return
            }
            if (!trackingActive || trackingSessionId != mySession) return
            val selection = RectF(initCap).apply { intersect(vfCapRect) }
            if (BuildConfig.DEBUG) Log.d("OmGimbal", "VOT preview=${vfScreenRect.top}..${vfScreenRect.bottom} " +
                "drawn=${drawn.width().toInt()}x${drawn.height().toInt()} selected=${selection.width().toInt()}x${selection.height().toInt()} " +
                "selectionOffset=${selection.centerX() / capW - .5f},${(selection.centerY() - vfCapRect.centerY()) / vfCapRect.height()}")
            votStart.select(
                (selection.centerX() - vfCapRect.left) / vfCapRect.width(),
                (selection.centerY() - vfCapRect.top) / vfCapRect.height(),
                selection.width() / vfCapRect.width(), selection.height() / vfCapRect.height()
            )
            searching = false
            lastGoodCapW = selection.width()
            lastGoodCapH = selection.height()
            lastGoodCapCx = selection.centerX()
            lastGoodCapCy = selection.centerY()
            lastDrawnCapBox.set(initCap)
            lastDrawnNormBox.set(
                initScreen.left / screenW, initScreen.top / screenH,
                initScreen.right / screenW, initScreen.bottom / screenH
            )
            initYoloClassId = -1

            if (t !is MimoTracker) {
                localSearch.select(gpu, selection)
                // A previous session may still be reading its snapshot. Never skip the new
                // selection's identity template or overwrite the worker's buffer.
                val shared = redetectBusy.compareAndSet(false, true)
                val snap = readAsyncSnapshotFromGpu(gpu, privateCopy = !shared)
                val initAsync = capToAsync(selection, snap)
                val yolo = yoloDetector
                val reid = if (useDeepReId) deepReId else null
                redetectHandler.post {
                    try {
                        if (trackingSessionId == mySession) {
                            gridScanCursor = 0
                            recoveryGate.clear()
                            appearance.init(snap.buf, snap.w, snap.h, snap.rowStride, snap.pixelStride, initAsync)
                            recoveryLocator.select(snap.buf, snap.w, snap.h, snap.rowStride,
                                RecoveryLocator.Patch(initAsync.centerX(), initAsync.centerY(),
                                    initAsync.width(), initAsync.height()))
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
                        if (shared) redetectBusy.set(false)
                    }
                }
            }

            lostFrames = 0
            lastTrackFrameNs = 0L
            lastHudUpdateNs = 0L
            ecoPacer.reset()
            asyncRedetectResult = null
            asyncYoloAssistBox = null
            fpsWindowStartNs = nowNs
            fpsCounter = 0
            // A stationary seed bracket contaminates the first few moving frames while
            // Mimo warms up. Draw only the first confirmed box from the live pixels.
            if (t is MimoTracker) {
                lastDrawnNormBox.setEmpty()
                overlayView?.updateTracking(null, 0f, "Mimo 正在确认目标")
            } else {
                overlayView?.updateTracking(initScreen, 1.0f, "${modelShortLabel(modelType)} 正在确认目标")
            }
            return
        }

        if (!trackingActive) return
        val mySession = trackingSessionId

        val fast = scenePreset == 2 && trackSpeedLevel == 2
        val connection = ble.state
        val guarded = connection.canTrack
        if (zoom != lastTrackingZoom) {
            lastTrackingZoom = zoom
            ble.sendVotBox(false, .5f, .5f, .2f, .2f)
            resetResponse()
            hasPrevMotion = false
            hasPrevImu = false
            velCapX = 0f
            velCapY = 0f
            gpu.resetPbo()
        }
        if (votConnection !== connection) {
            votStart.restart()
            hasPrevImu = false
            if (guarded) phoneOrientation.start() else phoneOrientation.stop()
            votConnection = connection
        }
        // Only consume motion on frames we will actually analyze. Reading it on
        // every SurfaceTexture callback discards part of the pan in recording mode.
        val temperature = thermalStatus
        val thermalSevere = temperature >= PowerManager.THERMAL_STATUS_SEVERE
        val thermalCritical = temperature >= PowerManager.THERMAL_STATUS_CRITICAL
        if (thermalCritical && (nowNs - lastTrackFrameNs < 48_000_000L)) return
        if (thermalSevere && (nowNs - lastTrackFrameNs < 32_000_000L)) return
        val normSpeed = kotlin.math.hypot(velCapX / max(1f, vfCapRect.width()), velCapY / max(1f, vfCapRect.height()))
        val adaptiveRecording = recordEcoMode && adaptiveFps && fast && !thermalSevere
        val motionThreshold = when {
            adaptiveRecording -> .09f
            fast -> .035f
            else -> .06f
        }
        // A well-followed subject can be nearly still in the frame during a pan.
        val correcting = adaptiveRecording && votStart.active &&
            max(abs(votStart.x - .5f), abs(votStart.y - .5f)) > .010f
        val isFastMotion = correcting || normSpeed > motionThreshold || imuRateDegPerSec > 8f ||
            lostFrames > 0 || goodFramesCount < 15
        if (isFastMotion) {
            highMotionHoldUntilNs = nowNs + 650_000_000L
        }
        val moving = nowNs <= highMotionHoldUntilNs
        if (recordEcoMode && !ecoPacer.due(nowNs, adaptiveRecording && moving)) return
        val inSlow30Fps = !recordEcoMode && adaptiveFps && !moving
        if (inSlow30Fps && (nowNs - lastTrackFrameNs < 31_000_000L)) return
        lastTrackFrameNs = nowNs

        // Measure live gimbal IMU delta & angular rate for feed-forward compensation and adaptive FPS
        var dImuScreenX = 0f
        var dImuScreenY = 0f
        var yawRate = Float.NaN
        if (ble.isReady && ble.hasAttitude) {
            val curYaw = ble.yaw
            val curPitch = ble.pitch
            if (guarded) phoneOrientation.frame(nowNs, curYaw, ble.attitudeNs)
            if (hasPrevImu) {
                val dYaw = if (guarded) phoneOrientation.motion.deltaYaw else wrapAngleDeg(curYaw - prevImuYaw)
                val dPitch = if (guarded) phoneOrientation.motion.deltaPitch else wrapAngleDeg(curPitch - prevImuPitch)
                val dtImu = ((nowNs - prevImuNs) * 1e-9f).coerceIn(0.008f, 0.25f)
                if (guarded && phoneOrientation.motion.estimated) yawRate = dYaw / dtImu
                val instRate = kotlin.math.hypot(dYaw.toDouble(), dPitch.toDouble()).toFloat() / dtImu
                imuRateDegPerSec = imuRateDegPerSec * 0.70f + instRate * 0.30f

                // Approximate camera angular pixel scale (~60 deg horizontal FoV across viewfinder)
                val pxPerDeg = max(6f, vfCapRect.width() / 60f) * zoom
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

        fpsCounter++
        if (nowNs - fpsWindowStartNs >= 1_000_000_000L) {
            currentFps = fpsCounter * 1e9f / (nowNs - fpsWindowStartNs)
            fpsCounter = 0
            fpsWindowStartNs = nowNs
        }

        if (searching && t !is MimoTracker) {
            // Keep predicting world-space re-emergence center when gimbal pans during occlusion
            if (lastGoodCapCx > 0f && lastGoodCapCy > 0f) {
                lastGoodCapCx = (lastGoodCapCx + dImuScreenX * 0.75f).coerceIn(vfCapRect.left, vfCapRect.right)
                lastGoodCapCy = (lastGoodCapCy + dImuScreenY * 0.75f).coerceIn(vfCapRect.top, vfCapRect.bottom)
            }
            if (nowNs - lastStopNs >= 60_000_000L) {
                lastStopNs = nowNs
                ble.sendVotBox(false, 0.5f, 0.5f, 0.2f, 0.2f)
            }
            lastDrawnCapBox.setEmpty()
            lastDrawnNormBox.setEmpty()

            val recovery = asyncRedetectResult
            if (recovery != null) asyncRedetectResult = null
            if (recovery != null && recovery.session == mySession && nowNs - recovery.frameNs in 0L..400_000_000L) {
                val found = recovery.result
                if (BuildConfig.DEBUG) Log.d("OmGimbal", "Recovery candidate score=${found.score} ageMs=" +
                    "${(nowNs - recovery.frameNs) / 1_000_000} lostMs=${(nowNs - firstMissNs) / 1_000_000}")
                gpu.resetPbo()
                t.relock(found.box)
                localSearch.resetPosition(found.box)
                lastGoodCapCx = found.box.centerX()
                lastGoodCapCy = found.box.centerY()
                lastGoodCapW = found.box.width()
                lastGoodCapH = found.box.height()
                searching = false
                asyncYoloAssistBox = null
                resetResponse()
                votStart.select(
                    (lastGoodCapCx - vfCapRect.left) / vfCapRect.width(),
                    (lastGoodCapCy - vfCapRect.top) / vfCapRect.height(),
                    lastGoodCapW / vfCapRect.width(), lastGoodCapH / vfCapRect.height()
                )
                hasPrevMotion = false
                velCapX = 0f; velCapY = 0f
                lostFrames = 0
                latestAnchorAppSim = 0f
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
                val refInitW = lastGoodCapW
                val refInitH = lastGoodCapH
                val recentMotion = nowNs - prevTrackNs in 0L..1_000_000_000L
                val refVelX = if (recentMotion) searchVelocityX else 0f
                val refVelY = if (recentMotion) searchVelocityY else 0f
                redetectHandler.post {
                    try {
                        if (trackingActive && trackingSessionId == mySession) {
                            val res = runHybridReDetection(
                                t, snap, curLost, refCapCx, refCapCy, refInitW, refInitH, refVelX, refVelY,
                                nowNs, mySession
                            )
                            if (res != null && trackingActive && trackingSessionId == mySession) {
                                asyncRedetectResult = Recovery(res, nowNs, mySession)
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
        val eraseBandPx = max(12f, 7.5f * resources.displayMetrics.density * scaleX)
        val predDx = searchX.predict(nowNs, dImuScreenX)
        val predDy = searchY.predict(nowNs, dImuScreenY)
        val erase = if (lastDrawnNormBox.isEmpty) null else lastDrawnNormBox
        var res = (if (t is MimoTracker) t.trackFromGpu(gpu, vfCapRect, erase, eraseBandPx)
        else localSearch.track(t, gpu, vfCapRect, erase, eraseBandPx, lostFrames, latestAnchorAppSim,
            predDx, predDy, !inSlow30Fps && !recordEcoMode && !thermalSevere,
            searchX.searchOffset(nowNs), searchY.searchOffset(nowNs),
            allowSupport = guarded && t is VitTrackTracker && votStart.canContinue(nowNs))) ?: return
        if (!trackingActive || trackingSessionId != mySession) return
        if (t is MimoTracker && res.score == 0f) {
            // Keep feeding the native graph for reacquisition. A stale box is never a command.
            if (lostFrames == 0) {
                resetResponse()
                hasPrevMotion = false
                velCapX = 0f
                velCapY = 0f
                lastDrawnNormBox.setEmpty()
                overlayView?.updateTracking(null, 0f, "Mimo 寻找目标中…")
            }
            if (lostFrames == 0 || nowNs - lastStopNs >= 100_000_000L) {
                lastStopNs = nowNs
                ble.sendVotBox(false, 0.5f, 0.5f, 0.2f, 0.2f)
            }
            lostFrames++
            if (t.failed) fallbackFromMimo()
            return
        }

        val correction = asyncYoloAssistBox
        if (correction != null) asyncYoloAssistBox = null
        if (correction != null && correction.session == mySession && nowNs - correction.frameNs in 0L..80_000_000L &&
            lostFrames == 0 && res.score >= 0.34f && isYoloAssisted(modelType) && initYoloClassId >= 0
        ) {
            // Transfer the correction measured on the detector's source frame, not its old position.
            val yoloSnapBox = correction.box
            yoloSnapBox.offset(res.box.centerX() - correction.sourceX, res.box.centerY() - correction.sourceY)
            if (rectIou(res.box, yoloSnapBox) >= 0.34f) {
                val fused = RectF(
                    res.box.left * 0.72f + yoloSnapBox.left * 0.28f,
                    res.box.top * 0.72f + yoloSnapBox.top * 0.28f,
                    res.box.right * 0.72f + yoloSnapBox.right * 0.28f,
                    res.box.bottom * 0.72f + yoloSnapBox.bottom * 0.28f
                )
                t.softAdjust(fused)
                localSearch.adjust(fused)
                res = VisualTracker.Result(fused, max(res.score, 0.78f), res.inferMs, res.peakMargin)
            }
        }

        if (res.score >= 0.34f || res.corroborated) {
            lostFrames = 0
            goodFramesCount++
            val curCx = res.box.centerX()
            val curCy = res.box.centerY()
            searchX.observe(curCx, nowNs)
            searchY.observe(curCy, nowNs)
            searchVelocityX = searchX.velocity
            searchVelocityY = searchY.velocity
            if (hasPrevMotion) {
                val dt = ((nowNs - prevTrackNs) * 1e-9f).coerceIn(0.010f, 0.20f)
                val obsDx = curCx - prevTrackCx
                val obsDy = curCy - prevTrackCy
                val weight = if (fast && res.score >= 0.55f) 0.52f else 0.35f
                velCapX += (obsDx / dt - velCapX) * weight
                velCapY += (obsDy / dt - velCapY) * weight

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
            lastGoodCapW = res.box.width()
            lastGoodCapH = res.box.height()

        } else {
            lostFrames++
            searchX.miss()
            searchY.miss()
            velCapX *= 0.80f
            velCapY *= 0.80f
            if (lostFrames == 1) firstMissNs = nowNs
            if (lostFrames >= 9 || (lostFrames >= 3 && nowNs - firstMissNs >= 150_000_000L)) {
                searching = true
                if (BuildConfig.DEBUG) Log.d("OmGimbal", "Recovery start misses=$lostFrames " +
                    "size=${lastGoodCapW.toInt()}x${lastGoodCapH.toInt()} model=${t.name}")
                lastStopNs = nowNs
                ble.sendVotBox(false, 0.5f, 0.5f, 0.2f, 0.2f)
                asyncRedetectResult = null
                redetectHandler.post {
                    recoveryGate.clear()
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

        val mount = detectedAxis
        val mode = axisMode
        val effAxis = if (mode == 0) {
            BleDuml.autoVotAxis(connection.target?.model, mount, displayRotation, screenW <= screenH)
        } else mode
        val panX = BleDuml.yawUsesScreenX(mount, effAxis)
        // Keep a rejected observation out of the position and velocity history.
        if (lostFrames == 0) {
            val elapsedNs = System.nanoTime() - nowNs +
                if (t is MimoTracker) (res.inferMs * 1e6f).toLong() else 0L
            val screenRate = zoom * (if (BleDuml.positivePanRight(mount, effAxis)) yawRate else -yawRate)
            responseX.update(rawSx, velCapX / max(1f, vfCapRect.width()), nowNs, elapsedNs,
                res.score, goodFramesCount, scenePreset, trackSpeedLevel,
                pan = guarded && panX, center = guarded, yawRate = screenRate, stabilizedVideo = stabilizedVideo, zoom = zoom)
            responseY.update(rawSy, velCapY / max(1f, vfCapRect.height()), nowNs, elapsedNs,
                res.score, goodFramesCount, scenePreset, trackSpeedLevel,
                pan = guarded && !panX, center = guarded, yawRate = screenRate, stabilizedVideo = stabilizedVideo, zoom = zoom)
        }
        val vw = dW.filter(rawSw, nowNs)
        val vh = dH.filter(rawSh, nowNs)

        if (connection === selectedConnection && connection.canTrack && !searching && votPacer.due(nowNs, fast)) {
            val action = if (guarded) {
                votStart.update(nowNs, rawSx, rawSy, res.score, effAxis, responseX.command, responseY.command,
                    confirmedMotion = t !is MimoTracker && localSearch.confirmedMotion,
                    corroborated = res.corroborated)
            } else if (lostFrames <= 8) VotStartGuard.Action.SEND else VotStartGuard.Action.STOP
            if (trackingActive && trackingSessionId == mySession && connection === ble.state) {
                if (action == VotStartGuard.Action.SEND) {
                    val cx = CameraZoom.command(if (guarded) votStart.x else responseX.command, zoom)
                    val cy = CameraZoom.command(if (guarded) votStart.y else responseY.command, zoom)
                    if (BuildConfig.DEBUG && guarded && nowNs - lastPanLogNs >= 80_000_000L) {
                        lastPanLogNs = nowNs
                        Log.d("OmGimbal", "Pan ns=$nowNs raw=${if (panX) rawSx else rawSy} " +
                            "cmd=${if (panX) cx else cy} gyro=$yawRate score=${res.score} ms=${res.inferMs} zoom=$zoom " +
                            "corroborated=${res.corroborated}")
                    }
                    BleDuml.mapVotBox(effAxis, cx, cy, vw, vh) { x, y, w, h ->
                        val sourceNs = nowNs - if (t is MimoTracker) (res.inferMs * 1e6f).toLong() else 0L
                        ble.sendVotBox(true, x, y, w, h, sourceNs)
                    }
                } else if (action != VotStartGuard.Action.SKIP) {
                    if (action == VotStartGuard.Action.STOP) {
                        ble.sendVotBox(false, .5f, .5f, .2f, .2f)
                        if (BuildConfig.DEBUG) Log.d("OmGimbal", "VOT stop guard=${votStart.stopReason} score=${res.score} axis=$effAxis")
                    }
                    // Do not predict motion from a rejected initial position.
                    responseX.reset()
                    responseY.reset()
                    hasPrevMotion = false
                    velCapX = 0f
                    velCapY = 0f
                }
            }
        }

        val hudInterval = if (guarded && hudMode == 1) 40_000_000L else 200_000_000L
        if (nowNs - lastHudUpdateNs >= hudInterval) {
            lastHudUpdateNs = nowNs
            val battery = if (connection.ready && ble.batteryPercent >= 0) " · ${ble.batteryPercent}%" else ""
            val status = when {
                !connection.ready -> "云台未连接"
                !connection.canTrack -> "仅预览"
                t is FearTracker && activeBackendTag == "I8" && goodFramesCount > 12 &&
                    currentFps in 1f..14f -> "FEAR 推理较慢，快速跟随建议用 Y+V"
                guarded && !votStart.active -> "正在确认位置，偏差过大请重新框选"
                else -> null
            }
            cachedHud = when (hudMode) {
                2 -> ""
                0 -> status ?: String.format(Locale.US, "%s · %.0ffps%s", modelShortLabel(modelType), currentFps, battery)
                else -> {
                    val orientation = phoneOrientation.motion
                    val bleStr = status ?: if (guarded && orientation.estimated) {
                        String.format(Locale.US, "Y≈%+.1f P%+.0f M%d%s", orientation.yaw, ble.pitch, ble.workMode, battery)
                    } else String.format(Locale.US, "Y%+.1f P%+.0f M%d%s", ble.yaw, ble.pitch, ble.workMode, battery)
                    val thTag = if (thermalSevere) " 温控" else ""
                    if (t is MimoTracker) {
                        val method = if (res.inferMs == 0f) "帧间匹配" else "模型追踪"
                        String.format(Locale.US, "Mimo · %s%s · 模型帧距今 %.0fms · %s", method, thTag, t.modelAgeMs, bleStr)
                    } else {
                        val glTag = if (gpu.isGles3) "GL3" else "GL2"
                        String.format(
                            Locale.US, "%s[%s+%s] %.1fms %.0ffps%s · %.0f%% · %s",
                            modelShortLabel(modelType), glTag, activeBackendTag, res.inferMs, currentFps, thTag, res.score * 100f, bleStr
                        )
                    }
                }
            }
        }

        val dispCx = vfScreenRect.left + responseX.display * vfW
        val dispCy = vfScreenRect.top + responseY.display * vfH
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

        // Submit display and motor updates before the full-frame GPU readback for re-detection.
        if (t !is MimoTracker && lostFrames == 0 && trackingActive && trackingSessionId == mySession) {
            val yoloStep = if (thermalSevere) 24 else 12
            val needYolo = !thermalCritical && (isYoloAssisted(modelType) && initYoloClassId >= 0 && (goodFramesCount % yoloStep == 0))
            val needAnchorCheck = (goodFramesCount % 12 == 0)
            val needApp = (res.score >= 0.78f && (goodFramesCount % 18 == 0))
            val needReId = !thermalCritical && (useDeepReId && res.score >= 0.80f && (goodFramesCount % 36 == 0))
            if ((needYolo || needAnchorCheck || needApp || needReId) && redetectBusy.compareAndSet(false, true)) {
                val snap = readAsyncSnapshotFromGpu(gpu)
                val sourceX = res.box.centerX()
                val sourceY = res.box.centerY()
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
                                    if (candSim >= 0.45f && trackingSessionId == mySession) {
                                        asyncYoloAssistBox = DetectionCorrection(
                                            asyncToCap(best.box, snap), sourceX, sourceY, nowNs, mySession
                                        )
                                    }
                                }
                            }
                        }
                    } finally {
                        redetectBusy.set(false)
                    }
                }
            }
        }
    }

    private fun wrapAngleDeg(deg: Float): Float {
        var d = deg % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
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
     * Only a verified texture proposal can use the zoom toolbar zone.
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
        refVelCapY: Float,
        frameNs: Long,
        session: Int
    ): VisualTracker.Result? {
        // Don't spend a whole second scanning a frozen frame on the slower FEAR backend.
        fun canProbe() = trackingSessionId == session && trackingActive && System.nanoTime() - frameNs < 245_000_000L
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

        fun consider(probe: VisualTracker.Result?, minScore: Float, minApp: Float, classMatched: Boolean,
                     textureVerified: Boolean = false) {
            if (probe == null || probe.score < minScore) return
            val handSim = appearance.match(buf, aw, ah, rowStride, pixelStride, probe.box)
            val appSim = if (reid != null && reid.isAvailable && !isSmall) {
                val deepSim = reid.match(buf, aw, ah, rowStride, pixelStride, probe.box)
                deepSim * 0.55f + handSim * 0.45f
            } else {
                handSim
            }
            val effMinApp = if (isSmall && !textureVerified) max(0.36f, minApp * 0.78f) else minApp
            if (appSim >= effMinApp) {
                val combined = probe.score * 0.58f + appSim * 0.42f +
                    (if (classMatched) 0.08f else 0f)
                if (combined > bestCombined) {
                    bestCombined = combined
                    bestCand = VisualTracker.Result(asyncToCap(probe.box, snap), probe.score, probe.inferMs, probe.peakMargin)
                    bestAppSim = appSim
                    bestFromClassYolo = classMatched
                }
            }
        }

        // The sparse grid has holes between crops for small objects. Verify an
        // independent full-view proposal before spending the budget on that grid.
        val match = recoveryLocator.locate(buf, aw, ah, rowStride, vfA.left.toInt(), vfA.top.toInt(),
            vfA.right.toInt(), vfA.bottom.toInt(), initAsyncW, initAsyncH)
        if (match?.ambiguous == true) {
            recoveryGate.clear()
            return null
        }
        if (match != null && match.unique && canProbe()) {
            val crop = match.patch
            val probe = t.probeAt(buf, aw, ah, rowStride, pixelStride, crop.x, crop.y,
                crop.width, crop.height, vfA)
            if (probe != null && match.agrees(probe.box.centerX(), probe.box.centerY(),
                    probe.score, probe.peakMargin)) {
                consider(probe, .40f, .53f, false, textureVerified = true)
            }
        }
        // A verified candidate goes through the same fresh-frame confirmation
        // below. Don't wait for unrelated grid cells on a fast-moving subject.
        val verified = bestCand != null
        // Prong 1: Local + directional motion / edge-reentry priority probe before global scan
        val refAsyncCx = refCapCx * aScaleX
        val refAsyncCy = refCapCy * aScaleY
        if (!verified && canProbe() && refCapCx > 0f && refCapCy > 0f) {
            val localProbe = t.probeAt(
                buf, aw, ah, rowStride, pixelStride,
                refAsyncCx, refAsyncCy, initAsyncW, initAsyncH, cleanRoi
            )
            consider(localProbe, minScore = 0.54f, minApp = 0.40f, classMatched = false)

            if ((bestCand?.score ?: 0f) < 0.72f && canProbe()) {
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
        if (!verified && (bestCand?.score ?: 0f) < 0.72f) {
            val scales = if (isSmall) floatArrayOf(1.0f, 1.25f) else floatArrayOf(1.0f, 1.45f, 0.65f)
            val cols = if (isSmall) 4 else 3
            val rows = if (isSmall) 4 else 3
            val cellsPerScale = cols * rows
            val cellsPerBatch = if (isSmall) 4 else 3
            for (cellIndex in 0 until cellsPerBatch) {
                if (!canProbe() || (bestCand?.score ?: 0f) >= .78f && bestAppSim >= .58f) break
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
        if (!verified && (!isSmall || initYoloClassId >= 0) &&
            (bestCand?.score ?: 0f) < 0.70f &&
            yolo != null && yolo.isAvailable && (curLostFrames % 2 == 0) && canProbe()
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
                if (!canProbe()) break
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

        if (session != trackingSessionId || !trackingActive) return null
        val cand = bestCand ?: run {
            recoveryGate.clear()
            return null
        }
        return cand.takeIf {
            recoveryGate.confirm(frameNs, it.box.centerX(), it.box.centerY(), max(refInitW, refInitH),
                it.score, bestAppSim, bestFromClassYolo)
        }
    }

    override fun onDestroy() {
        isProjectionActive = false
        uiHandler.removeCallbacks(checkPreview)
        runCatching { powerManager?.removeThermalStatusListener(thermalListener) }
        if (trackingActive) ble.sendVotBox(false, 0.5f, 0.5f, 0.2f, 0.2f)
        ble.removeListener(this)
        uiHandler.removeCallbacks(fgMonitorTask)
        cancelPendingButton()
        trackingSessionId++
        trackingActive = false
        selectedConnection = null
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
                phoneOrientation.stop()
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
