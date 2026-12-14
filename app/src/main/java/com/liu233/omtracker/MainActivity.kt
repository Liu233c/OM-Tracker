package com.liu233.omtracker

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.extra.SuperArrow
import top.yukonga.miuix.kmp.extra.SuperDialog
import top.yukonga.miuix.kmp.extra.SuperDropdown
import top.yukonga.miuix.kmp.extra.SuperSwitch
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurDefaults
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import java.util.Locale

@SuppressLint("MissingPermission")
class MainActivity : ComponentActivity(), GimbalBleClient.Listener {

    data class ScannedItem(val device: BluetoothDevice, val name: String, val rssi: Int, val hasFff0: Boolean)

    private lateinit var ble: GimbalBleClient

    private var currentTab by mutableIntStateOf(0) // 0=主页, 1=云台, 2=追踪, 3=设置
    private var bleStateText by mutableStateOf("未连接")
    private var bleReady by mutableStateOf(false)
    private var bleMtu by mutableIntStateOf(23)
    private var bleDeviceName by mutableStateOf("未连接")
    private var bleDeviceAddr by mutableStateOf("--")
    private var yawVal by mutableFloatStateOf(0f)
    private var pitchVal by mutableFloatStateOf(0f)
    private var rollVal by mutableFloatStateOf(-90f)
    private var gimbalMode by mutableIntStateOf(2)
    private var spinShotEnabled by mutableStateOf(false)
    private var pitchLocked by mutableStateOf(false)
    private var batteryPct by mutableIntStateOf(-1)
    private var batteryMv by mutableIntStateOf(0)
    private var batteryTempC by mutableFloatStateOf(0f)
    private var gimbalFirmware by mutableStateOf("")
    private var joystickInvertIndex by mutableIntStateOf(0) // 0=关闭, 1=水平反向, 2=垂直反向, 3=全部反向
    private var joystickDirIndex by mutableIntStateOf(1)    // 0=水平/竖直, 1=自由
    private var rollFineTuneSteps by mutableIntStateOf(0)

    private var overlayGranted by mutableStateOf(false)
    private var usageGranted by mutableStateOf(false)
    private var blePermGranted by mutableStateOf(false)
    private var accessibilityGranted by mutableStateOf(false)
    private var selectedModelIndex by mutableIntStateOf(2) // 0=YOLO11+FEAR, 1=FEAR-XS, 2=YOLO11+Vit (default), 3=VitTrack, 4=NanoTrack v3
    private var scenePresetIndex by mutableIntStateOf(2)   // 0=柔和稳拍, 1=日常人像, 2=运动敏捷, 3=精细小目标
    private var followSpeedIndex by mutableIntStateOf(2)   // 0=慢, 1=中, 2=快
    private var joystickSpeedIndex by mutableIntStateOf(2) // 0=慢, 1=中, 2=快
    private var trackSpeedIndex by mutableIntStateOf(2)    // 0=柔和, 1=标准, 2=灵敏
    private var hudModeIndex by mutableIntStateOf(0)       // 0=精简, 1=详细, 2=隐藏
    private var useNpu by mutableStateOf(false)
    private var useDeepReId by mutableStateOf(true)
    private var recordEcoMode by mutableStateOf(false)
    private var adaptiveFps by mutableStateOf(false)
    private var autoReconnect by mutableStateOf(true)
    private var lastDeviceAddr by mutableStateOf("")
    private var lastDeviceName by mutableStateOf("")
    private var showScanDialog by mutableStateOf(false)
    private var isCalibrating by mutableStateOf(false)
    private var calibrationProgress by mutableFloatStateOf(0f)
    private var calibrationStatusText by mutableStateOf("请将云台平稳静置，校准期间请勿触碰云台或操作应用")
    private val scannedDevices = mutableStateListOf<ScannedItem>()

    private var openScanAfterPerm = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissions()
        if (openScanAfterPerm && hasBleScanPermissions()) {
            openScanAfterPerm = false
            startBleScanAndOpenDialog()
        }
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, TrackerService::class.java).apply {
                putExtra(TrackerService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(TrackerService.EXTRA_RESULT_DATA, data)
                val modelStr = when (selectedModelIndex) {
                    0 -> "fear_yolo"
                    1 -> "fear"
                    2 -> "person"
                    4 -> "nano"
                    else -> "vit"
                }
                putExtra(TrackerService.EXTRA_MODEL_TYPE, modelStr)
                putExtra(TrackerService.EXTRA_TRACK_SPEED, trackSpeedIndex)
                putExtra(TrackerService.EXTRA_SCENE_PRESET, scenePresetIndex)
                putExtra(TrackerService.EXTRA_USE_NPU, useNpu)
                putExtra(TrackerService.EXTRA_USE_DEEP_REID, useDeepReId)
                putExtra(TrackerService.EXTRA_RECORD_ECO, recordEcoMode)
                putExtra(TrackerService.EXTRA_ADAPTIVE_FPS, adaptiveFps)
                putExtra(TrackerService.EXTRA_HUD_MODE, hudModeIndex)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            // Camera is launched by TrackerService immediately after foreground + overlays are attached!
        } else {
            Toast.makeText(this, "需要允许屏幕共享才能读取取景框", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        loadPrefs()
        ble = GimbalBleClient.get(this)
        ble.setAutoReconnect(autoReconnect)
        ble.addListener(this)
        refreshPermissions()
        requestAllInitialPermissions()

        // Auto-reconnect last gimbal on startup when enabled & BLE permission granted
        if (autoReconnect && lastDeviceAddr.isNotEmpty() && !ble.isReady && hasBleScanPermissions()) {
            ble.connectByAddress(lastDeviceAddr, lastDeviceName.ifEmpty { "Osmo Mobile" })
        }

        setContent {
            val dark = isSystemInDarkTheme()
            val colors = if (dark) darkColorScheme() else lightColorScheme()
            val navOwner = remember {
                object : NavigationEventDispatcherOwner {
                    override val navigationEventDispatcher = NavigationEventDispatcher()
                }
            }
            CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides navOwner) {
                MiuixTheme(colors = colors) {
                    AppRoot(dark)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
    }

    override fun onDestroy() {
        ble.removeListener(this)
        super.onDestroy()
    }

    private fun modeLabel(mode: Int): String = when {
        spinShotEnabled && mode == 1 -> "旋转拍摄"
        mode == 1 -> "FPV"
        mode == 0 || pitchLocked -> "俯仰锁定"
        else -> "云台跟随"
    }

    @Composable
    private fun AppRoot(isDark: Boolean) {
        val tabTitles = listOf("OM Tracker", "云台控制", "智能追踪", "设置")
        val scrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())

        // Block hardware/gesture Back during gimbal calibration
        BackHandler(enabled = isCalibrating) {}
        // Return to Status tab first when pressing Back on other tabs; exit app on Status tab
        BackHandler(enabled = !isCalibrating && currentTab != 0) {
            currentTab = 0
        }

        // Safety timeout guard (25s) in case gimbal never emits completion telemetry
        LaunchedEffect(isCalibrating) {
            if (isCalibrating) {
                delay(25_000L)
                if (isCalibrating) {
                    isCalibrating = false
                    Toast.makeText(this@MainActivity, "云台校准超时，请检查云台状态", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val blurSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val surfaceBg = MiuixTheme.colorScheme.surface
        val backdrop = if (blurSupported) {
            rememberLayerBackdrop {
                drawRect(surfaceBg)
                drawContent()
            }
        } else null
        val barBlurColors = if (blurSupported) {
            BlurDefaults.blurColors(
                blendColors = listOf(
                    BlendColorEntry(color = surfaceBg.copy(alpha = if (isDark) 0.72f else 0.76f))
                )
            )
        } else null
        val barModifier = if (backdrop != null && barBlurColors != null) {
            Modifier.textureBlur(
                backdrop = backdrop,
                shape = RectangleShape,
                blurRadius = BlurDefaults.BlurRadius,
                colors = barBlurColors
            )
        } else Modifier
        val barColor = if (backdrop != null) Color.Transparent else surfaceBg

        Box(modifier = Modifier.fillMaxSize()) {
            Scaffold(
            topBar = {
                TopAppBar(
                    title = tabTitles[currentTab],
                    scrollBehavior = scrollBehavior,
                    color = barColor,
                    modifier = barModifier
                )
            },
            bottomBar = {
                NavigationBar(
                    color = barColor,
                    modifier = barModifier
                ) {
                    NavigationBarItem(
                        selected = currentTab == 0,
                        onClick = { currentTab = 0 },
                        icon = NavIcons.Status,
                        label = "状态"
                    )
                    NavigationBarItem(
                        selected = currentTab == 1,
                        onClick = { currentTab = 1 },
                        icon = NavIcons.Gimbal,
                        label = "云台"
                    )
                    NavigationBarItem(
                        selected = currentTab == 2,
                        onClick = { currentTab = 2 },
                        icon = NavIcons.Follow,
                        label = "跟随"
                    )
                    NavigationBarItem(
                        selected = currentTab == 3,
                        onClick = { currentTab = 3 },
                        icon = NavIcons.Settings,
                        label = "设置"
                    )
                }
            }
        ) { innerPadding ->
            AnimatedContent(
                targetState = currentTab,
                modifier = if (backdrop != null) {
                    Modifier.fillMaxSize().layerBackdrop(backdrop)
                } else {
                    Modifier.fillMaxSize()
                },
                transitionSpec = {
                    val forward = targetState > initialState
                    val slideIn = slideInHorizontally(
                        animationSpec = tween(240, easing = FastOutSlowInEasing)
                    ) { width -> if (forward) width / 5 else -width / 5 } + fadeIn(tween(220))
                    val slideOut = slideOutHorizontally(
                        animationSpec = tween(200, easing = FastOutSlowInEasing)
                    ) { width -> if (forward) -width / 5 else width / 5 } + fadeOut(tween(160))
                    slideIn togetherWith slideOut
                },
                label = "tab_switch"
            ) { tab ->
                when (tab) {
                    0 -> HomeTab(innerPadding, scrollBehavior, isDark)
                    1 -> GimbalTab(innerPadding, scrollBehavior)
                    2 -> TrackTab(innerPadding, scrollBehavior)
                    else -> SettingsTab(innerPadding, scrollBehavior)
                }
            }

            // BLE scan picker inside Scaffold so MiuixPopupHost renders it
            SuperDialog(
                show = showScanDialog,
                title = "选择 Osmo Mobile 云台",
                summary = if (scannedDevices.isEmpty()) "正在扫描附近 BLE 设备（带 ★FFF0 优先）..." else "点击设备立即连接",
                onDismissRequest = {
                    showScanDialog = false
                    ble.stopScan()
                }
            ) {
                val maxListHeight = LocalConfiguration.current.screenHeightDp.dp * 0.45f
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = maxListHeight),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (lastDeviceAddr.isNotEmpty() && !bleReady) {
                            item(key = "quick_reconnect") {
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        showScanDialog = false
                                        ble.stopScan()
                                        if (!ble.connectByAddress(lastDeviceAddr, lastDeviceName.ifEmpty { "Osmo Mobile" })) {
                                            Toast.makeText(this@MainActivity, "请先开启系统蓝牙", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    insideMargin = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
                                ) {
                                    Text(
                                        text = "快捷重连：${lastDeviceName.ifEmpty { "上次云台" }}",
                                        fontSize = MiuixTheme.textStyles.body1.fontSize,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = lastDeviceAddr,
                                        fontSize = MiuixTheme.textStyles.body2.fontSize,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                                    )
                                }
                            }
                        }
                        items(scannedDevices, key = { it.device.address }) { item ->
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    showScanDialog = false
                                    ble.connect(item.device)
                                },
                                insideMargin = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
                            ) {
                                Text(
                                    text = "${if (item.hasFff0) "★[FFF0] " else ""}${item.name} (${item.rssi} dBm)",
                                    fontSize = MiuixTheme.textStyles.body1.fontSize
                                )
                                Text(
                                    text = item.device.address,
                                    fontSize = MiuixTheme.textStyles.body2.fontSize,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    TextButton(
                        text = "取消",
                        onClick = {
                            showScanDialog = false
                            ble.stopScan()
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

            // Full-screen blocking calibration scrim (forbids any app interaction during calibration)
            if (isCalibrating) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.68f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {}
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 28.dp),
                        insideMargin = PaddingValues(horizontal = 22.dp, vertical = 24.dp)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = "云台正在自动校准",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = calibrationStatusText,
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                            Spacer(modifier = Modifier.height(18.dp))
                            LinearProgressIndicator(
                                progress = calibrationProgress,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = "${(calibrationProgress * 100).toInt()}%",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                        }
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- Tab 0: 主页 (InstallerX-style Miuix Dashboard)

    @Composable
    private fun HomeTab(innerPadding: PaddingValues, scrollBehavior: ScrollBehavior, isDark: Boolean) {
        val heroBg = when {
            bleReady && isDark -> Color(0xFF1A3321)
            bleReady && !isDark -> Color(0xFFE4F9E6)
            !bleReady && isDark -> Color(0xFF2B241A)
            else -> Color(0xFFFFF3E0)
        }
        val heroAccent = when {
            bleReady && isDark -> Color(0xFF5BC964)
            bleReady && !isDark -> Color(0xFF6ACF73)
            else -> Color(0xFFFF9800)
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                start = 12.dp,
                end = 12.dp,
                top = innerPadding.calculateTopPadding() + 8.dp,
                bottom = innerPadding.calculateBottomPadding() + 16.dp
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Hero Status Banner Card (like InstallerX green status card with right-bottom decorative check)
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.defaultColors(color = heroBg),
                    onClick = { triggerBleScan() }
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 128.dp)
                            .clipToBounds()
                    ) {
                        // Decorative large checkmark/ring tucked into bottom-right corner (matching reference)
                        Canvas(
                            modifier = Modifier
                                .size(124.dp)
                                .align(Alignment.BottomEnd)
                                .offset(x = 22.dp, y = 26.dp)
                        ) {
                            val strokeW = 11.dp.toPx()
                            drawCircle(
                                color = heroAccent,
                                radius = size.minDimension * 0.44f,
                                style = Stroke(width = strokeW)
                            )
                            if (bleReady) {
                                val p = Path().apply {
                                    moveTo(size.width * 0.27f, size.height * 0.51f)
                                    lineTo(size.width * 0.44f, size.height * 0.67f)
                                    lineTo(size.width * 0.74f, size.height * 0.36f)
                                }
                                drawPath(
                                    path = p,
                                    color = heroAccent,
                                    style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round)
                                )
                            } else {
                                drawLine(
                                    color = heroAccent.copy(alpha = 0.85f),
                                    start = Offset(size.width * 0.50f, size.height * 0.28f),
                                    end = Offset(size.width * 0.50f, size.height * 0.56f),
                                    strokeWidth = strokeW,
                                    cap = StrokeCap.Round
                                )
                                drawCircle(
                                    color = heroAccent.copy(alpha = 0.85f),
                                    radius = strokeW * 0.55f,
                                    center = Offset(size.width * 0.50f, size.height * 0.70f)
                                )
                            }
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 18.dp),
                            verticalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = if (bleReady) "云台已连接并就绪" else "点击连接 Osmo Mobile 云台",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = if (bleReady) "可直接进入系统相机框选任意目标追踪" else "请打开云台电源并关闭 DJI Mimo 后点击扫描",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                            Spacer(modifier = Modifier.height(22.dp))
                            Text(
                                text = if (bleReady) "$bleDeviceName · MTU $bleMtu" else bleStateText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            // 1.5. Missing-permissions warning card on HomeTab
            val missingPerms = buildList {
                if (!blePermGranted) add("蓝牙权限")
                if (!overlayGranted) add("悬浮窗权限")
                if (!usageGranted) add("使用情况访问")
            }
            if (missingPerms.isNotEmpty()) {
                item {
                    val warnBg = if (isDark) Color(0xFF33221A) else Color(0xFFFFEDE6)
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.defaultColors(color = warnBg),
                        onClick = {
                            if (!blePermGranted) {
                                requestBlePermissions()
                            } else {
                                currentTab = 3
                            }
                        }
                    ) {
                        SuperArrow(
                            title = "缺少必要权限 (${missingPerms.size} 项)",
                            summary = "未授权：${missingPerms.joinToString("、")}，点击前往开启",
                            onClick = {
                                if (!blePermGranted) {
                                    requestBlePermissions()
                                } else {
                                    currentTab = 3
                                }
                            }
                        )
                    }
                }
            }

            // 2. Two side-by-side Stat Cards (like 可用特权 / 配置数量)
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Card(
                        modifier = Modifier.weight(1f),
                        onClick = { currentTab = 1 },
                        insideMargin = PaddingValues(16.dp)
                    ) {
                        Text(
                            text = "云台模式",
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = if (bleReady) modeLabel(gimbalMode) else "未连接",
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Card(
                        modifier = Modifier.weight(1f),
                        onClick = { currentTab = 2 },
                        insideMargin = PaddingValues(16.dp)
                    ) {
                        Text(
                            text = "视觉引擎",
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = when (selectedModelIndex) {
                                0 -> "Y11+FEAR"
                                1 -> "FEAR-XS"
                                2 -> "Y11+Vit"
                                4 -> "Nano v3"
                                else -> "VitTrack"
                            },
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            // 3. Detailed Telemetry & Device Info Card (like 机型 / 系统 / 特权 / 活动)
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    insideMargin = PaddingValues(horizontal = 18.dp, vertical = 16.dp)
                ) {
                    InfoRow(
                        "云台设备",
                        if (bleReady) {
                            val fw = if (gimbalFirmware.isNotEmpty()) " · v$gimbalFirmware" else ""
                            "$bleDeviceName ($bleDeviceAddr)$fw"
                        } else {
                            "未连接"
                        }
                    )
                    if (bleReady && batteryPct >= 0) {
                        Spacer(modifier = Modifier.height(14.dp))
                        InfoRow(
                            "云台电池",
                            String.format(
                                Locale.US, "%d%%  ·  %.2fV  ·  %.1f°C",
                                batteryPct, batteryMv / 1000f, batteryTempC
                            )
                        )
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                    InfoRow(
                        "实时姿态",
                        if (bleReady) String.format(Locale.US, "Yaw %+.1f°  ·  Pitch %+.1f°  ·  Roll %+.1f°", yawVal, pitchVal, rollVal)
                        else "等待云台四元数遥测 (0x04/0x05)"
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    InfoRow("机型与系统", "${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                    Spacer(modifier = Modifier.height(14.dp))
                    InfoRow("应用版本", "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                }
            }

            // 4. Quick Launch Action Card (like bottom action card in InstallerX)
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { launchTrackingFlow() }
                ) {
                    SuperArrow(
                        title = "启动悬浮追踪并打开系统相机",
                        summary = "在系统相机取景框上框选任意物体自动跟随",
                        onClick = { launchTrackingFlow() }
                    )
                }
            }
        }
    }

    @Composable
    private fun InfoRow(label: String, value: String) {
        Text(
            text = label,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
        )
    }

    // ---------------------------------------------------------------- Tab 1: 云台控制 (All reverse-engineered OM SE commands)

    @Composable
    private fun GimbalTab(innerPadding: PaddingValues, scrollBehavior: ScrollBehavior) {
        val speedOptions = listOf("慢", "中", "快")
        val modeOptions = listOf("俯仰锁定", "FPV", "云台跟随", "旋转拍摄")
        val invertOptions = listOf("关闭", "水平反向", "垂直反向", "全部反向")
        val joyDirOptions = listOf("水平/竖直", "自由")
        val effectiveModeIdx = when {
            spinShotEnabled && gimbalMode == 1 -> 3
            gimbalMode == 1 -> 1
            gimbalMode == 0 || pitchLocked -> 0
            else -> 2
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = innerPadding.calculateTopPadding(),
                bottom = innerPadding.calculateBottomPadding() + 24.dp
            )
        ) {
            item {
                SmallTitle(text = "姿态与模式")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    SuperDropdown(
                        title = "工作模式",
                        summary = "切换云台工作模式",
                        items = modeOptions,
                        selectedIndex = effectiveModeIdx,
                        onSelectedIndexChange = { idx ->
                            if (!requireBle()) return@SuperDropdown
                            when (idx) {
                                0 -> { spinShotEnabled = false; pitchLocked = true; gimbalMode = 2 }
                                1 -> { spinShotEnabled = false; gimbalMode = 1 }
                                3 -> { spinShotEnabled = true; gimbalMode = 1 }
                                else -> { spinShotEnabled = false; pitchLocked = false; gimbalMode = 2 }
                            }
                            ble.setWorkMode(idx)
                        }
                    )
                    SuperArrow(
                        title = "云台回中",
                        summary = "保持当前模式归位居中",
                        onClick = {
                            if (!requireBle()) return@SuperArrow
                            ble.sendReturnCenter()
                            Toast.makeText(this@MainActivity, "已发送回中指令", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
                SmallTitle(text = "摇杆与水平调校")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    SuperDropdown(
                        title = "摇杆方向反转",
                        summary = "反转物理摇杆的水平或垂直方向",
                        items = invertOptions,
                        selectedIndex = joystickInvertIndex.coerceIn(0, 3),
                        onSelectedIndexChange = { idx ->
                            if (!requireBle()) return@SuperDropdown
                            joystickInvertIndex = idx
                            val invH = (idx == 1 || idx == 3)
                            val invV = (idx == 2 || idx == 3)
                            ble.setJoystickInvert(invH, invV)
                        }
                    )
                    SuperDropdown(
                        title = "摇杆控制方向",
                        summary = "自由斜向移动或仅限水平/竖直",
                        items = joyDirOptions,
                        selectedIndex = joystickDirIndex.coerceIn(0, 1),
                        onSelectedIndexChange = { idx ->
                            if (!requireBle()) return@SuperDropdown
                            joystickDirIndex = idx
                            ble.setJoystickControlDirection(idx)
                        }
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "水平微调",
                                fontSize = MiuixTheme.textStyles.headline1.fontSize,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = if (rollFineTuneSteps == 0) {
                                    "0.0°"
                                } else {
                                    String.format(Locale.US, "%+.1f°", rollFineTuneSteps * 0.1f)
                                },
                                fontSize = MiuixTheme.textStyles.body2.fontSize,
                                color = MiuixTheme.colorScheme.onSurfaceVariantActions
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "按 ±0.1° 微调地平线水平",
                            fontSize = MiuixTheme.textStyles.body2.fontSize,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            TextButton(
                                text = "向左  -0.1°",
                                onClick = {
                                    if (!requireBle()) return@TextButton
                                    ble.fineTuneRoll(-1)
                                    rollFineTuneSteps--
                                },
                                modifier = Modifier.weight(1f),
                                minHeight = 42.dp,
                                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                            )
                            TextButton(
                                text = "向右  +0.1°",
                                onClick = {
                                    if (!requireBle()) return@TextButton
                                    ble.fineTuneRoll(1)
                                    rollFineTuneSteps++
                                },
                                modifier = Modifier.weight(1f),
                                minHeight = 42.dp,
                                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                            )
                        }
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
                SmallTitle(text = "速度参数")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    SuperDropdown(
                        title = "云台跟随速度",
                        summary = "调节云台跟随转向的快慢",
                        items = speedOptions,
                        selectedIndex = followSpeedIndex,
                        onSelectedIndexChange = { idx ->
                            followSpeedIndex = idx
                            savePrefs()
                            if (requireBle()) ble.setFollowSpeed(idx)
                        }
                    )
                    SuperDropdown(
                        title = "云台摇杆速度",
                        summary = "调节物理摇杆的转向速度",
                        items = speedOptions,
                        selectedIndex = joystickSpeedIndex,
                        onSelectedIndexChange = { idx ->
                            joystickSpeedIndex = idx
                            savePrefs()
                            if (requireBle()) ble.setJoystickSpeed(idx)
                        }
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
                SmallTitle(text = "校准与电机维护")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    SuperArrow(
                        title = "云台自动校准",
                        summary = "请将云台平放静置后执行校准",
                        onClick = {
                            if (!requireBle() || isCalibrating) return@SuperArrow
                            calibrationProgress = 0f
                            calibrationStatusText = "正在等待云台响应校准指令..."
                            isCalibrating = true
                            ble.startAutoCalibration()
                        }
                    )
                    SuperArrow(
                        title = "电机唤醒",
                        summary = "恢复云台电机供电与稳定",
                        onClick = {
                            if (!requireBle()) return@SuperArrow
                            ble.setMotorPower(true)
                            Toast.makeText(this@MainActivity, "已发送电机唤醒", Toast.LENGTH_SHORT).show()
                        }
                    )
                    SuperArrow(
                        title = "电机休眠",
                        summary = "临时关闭电机进入待机",
                        onClick = {
                            if (!requireBle()) return@SuperArrow
                            ble.setMotorPower(false)
                            Toast.makeText(this@MainActivity, "已发送电机休眠", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- Tab 2: 智能追踪

    @Composable
    private fun TrackTab(innerPadding: PaddingValues, scrollBehavior: ScrollBehavior) {
        val sceneOptions = listOf("柔和稳拍", "日常人像", "运动敏捷", "精细小目标")
        val sceneSummaries = listOf(
            "死区 3% · 缓入防抖，适合慢移与稳拍",
            "死区 2% · 均衡跟随，适合日常跟拍",
            "死区 0.6% · 快速响应，适合运动主体",
            "死区 1.5% · 精细重检，适合远距小目标"
        )
        val modelOptions = listOf("YOLO11 + FEAR", "FEAR-XS", "YOLO11 + Vit", "VitTrack", "NanoTrack v3")
        val trackSpeedOptions = listOf("柔和", "标准", "灵敏")

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = innerPadding.calculateTopPadding(),
                bottom = innerPadding.calculateBottomPadding() + 24.dp
            )
        ) {
            item {
                SmallTitle(text = "场景预设")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    SuperDropdown(
                        title = "追踪场景方案",
                        summary = sceneSummaries[scenePresetIndex],
                        items = sceneOptions,
                        selectedIndex = scenePresetIndex,
                        onSelectedIndexChange = { idx ->
                            scenePresetIndex = idx
                            when (idx) {
                                0 -> { selectedModelIndex = 3; trackSpeedIndex = 0 } // 柔和稳拍
                                1 -> { selectedModelIndex = 2; trackSpeedIndex = 1 } // 日常人像
                                2 -> { selectedModelIndex = 2; trackSpeedIndex = 2 } // 运动敏捷
                                3 -> { selectedModelIndex = 3; trackSpeedIndex = 1 } // 精细小目标
                            }
                            savePrefs()
                        }
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
                SmallTitle(text = "参数微调")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    SuperDropdown(
                        title = "视觉追踪引擎",
                        summary = "选择端侧目标追踪模型",
                        items = modelOptions,
                        selectedIndex = selectedModelIndex,
                        onSelectedIndexChange = { idx -> selectedModelIndex = idx; savePrefs() }
                    )
                    SuperDropdown(
                        title = "追踪响应速度",
                        summary = "调节追踪跟随的灵敏度增益",
                        items = trackSpeedOptions,
                        selectedIndex = trackSpeedIndex,
                        onSelectedIndexChange = { idx -> trackSpeedIndex = idx; savePrefs() }
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
                SmallTitle(text = "高阶硬件加速")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    SuperSwitch(
                        checked = useNpu,
                        onCheckedChange = { useNpu = it; savePrefs() },
                        title = "GPU 硬件加速 (Vulkan FP16)",
                        summary = "优先 Vulkan GPU 推理，自动回退 CPU"
                    )
                    SuperSwitch(
                        checked = useDeepReId,
                        onCheckedChange = { useDeepReId = it; savePrefs() },
                        title = "深度语义重检 (MobileNetV3)",
                        summary = "丢失时融合深度特征找回，抗旋转与光变"
                    )
                    SuperSwitch(
                        checked = adaptiveFps,
                        onCheckedChange = { adaptiveFps = it; savePrefs() },
                        title = "动态节拍 (30/60 fps 自适应)",
                        summary = "慢移降 30 fps 省电，快移瞬切 60 fps"
                    )
                    SuperSwitch(
                        checked = recordEcoMode,
                        onCheckedChange = { recordEcoMode = it; savePrefs() },
                        title = "4K 录像节能模式",
                        summary = "降至 22 fps 并降带宽，适合长时 4K60"
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- Tab 3: 设置

    @Composable
    private fun SettingsTab(innerPadding: PaddingValues, scrollBehavior: ScrollBehavior) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = innerPadding.calculateTopPadding(),
                bottom = innerPadding.calculateBottomPadding() + 24.dp
            )
        ) {
            item {
                SmallTitle(text = "系统权限")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    SuperArrow(
                        title = "悬浮窗权限",
                        summary = "在系统相机上显示选框与追踪悬浮条",
                        endActions = {
                            Text(
                                text = if (overlayGranted) "已开启" else "去开启",
                                fontSize = MiuixTheme.textStyles.body2.fontSize,
                                color = MiuixTheme.colorScheme.onSurfaceVariantActions
                            )
                        },
                        onClick = {
                            startActivity(
                                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                            )
                        }
                    )
                    SuperArrow(
                        title = "使用情况访问权限",
                        summary = "离开系统相机时自动停追并隐藏悬浮窗",
                        endActions = {
                            Text(
                                text = if (usageGranted) "已开启" else "去开启",
                                fontSize = MiuixTheme.textStyles.body2.fontSize,
                                color = MiuixTheme.colorScheme.onSurfaceVariantActions
                            )
                        },
                        onClick = {
                            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                        }
                    )
                    SuperArrow(
                        title = "手柄按键映射（无障碍）",
                        summary = "物理键控制快门与切镜头，双键同按停追",
                        endActions = {
                            Text(
                                text = if (accessibilityGranted) "已开启" else "去开启",
                                fontSize = MiuixTheme.textStyles.body2.fontSize,
                                color = MiuixTheme.colorScheme.onSurfaceVariantActions
                            )
                        },
                        onClick = {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
                SmallTitle(text = "显示设置")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    val hudOptions = listOf("精简", "详细", "隐藏")
                    SuperDropdown(
                        title = "相机顶部状态条 (HUD)",
                        summary = when (hudModeIndex) {
                            1 -> "显示后端、耗时、置信度与云台姿态"
                            2 -> "隐藏顶部状态条，保持画面纯净"
                            else -> "仅显示引擎、帧率与云台电量"
                        },
                        items = hudOptions,
                        selectedIndex = hudModeIndex.coerceIn(0, 2),
                        onSelectedIndexChange = { idx ->
                            hudModeIndex = idx
                            savePrefs()
                        }
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
                SmallTitle(text = "蓝牙连接管理")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    SuperArrow(
                        title = "扫描并连接云台",
                        summary = bleStateText,
                        endActions = {
                            Text(
                                text = if (bleReady) "切换" else "扫描",
                                fontSize = MiuixTheme.textStyles.body2.fontSize,
                                color = MiuixTheme.colorScheme.onSurfaceVariantActions
                            )
                        },
                        onClick = { triggerBleScan() }
                    )
                    SuperSwitch(
                        checked = autoReconnect,
                        onCheckedChange = {
                            autoReconnect = it
                            ble.setAutoReconnect(it)
                            savePrefs()
                        },
                        title = "自动重连云台",
                        summary = "启动时自动重连，意外断连后自动恢复"
                    )
                    if (bleReady) {
                        SuperArrow(
                            title = "断开当前云台",
                            summary = "$bleDeviceName ($bleDeviceAddr)",
                            onClick = { ble.disconnect() }
                        )
                    } else if (lastDeviceAddr.isNotEmpty()) {
                        SuperArrow(
                            title = "重连上次云台",
                            summary = "${lastDeviceName.ifEmpty { "Osmo Mobile" }} ($lastDeviceAddr)",
                            onClick = {
                                if (!hasBleScanPermissions()) {
                                    requestBlePermissions()
                                } else if (!ble.connectByAddress(lastDeviceAddr, lastDeviceName.ifEmpty { "Osmo Mobile" })) {
                                    Toast.makeText(this@MainActivity, "请先开启系统蓝牙", Toast.LENGTH_SHORT).show()
                                }
                            }
                        )
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
                SmallTitle(text = "关于")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                ) {
                    SuperArrow(
                        title = "OM Tracker",
                        summary = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        onClick = {
                            startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Liu233c/OM-Tracker/releases"))
                            )
                        }
                    )
                    SuperArrow(
                        title = "GitHub 仓库",
                        summary = "https://github.com/Liu233c/OM-Tracker",
                        onClick = {
                            startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Liu233c/OM-Tracker"))
                            )
                        }
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- Actions & Helpers

    private fun loadPrefs() {
        val sp = getSharedPreferences("om_tracker_prefs", MODE_PRIVATE)
        scenePresetIndex = sp.getInt("scene_preset", 2).coerceIn(0, 3)
        selectedModelIndex = sp.getInt("model_index_v3", 2).coerceIn(0, 4)
        trackSpeedIndex = sp.getInt("track_speed", 2).coerceIn(0, 2)
        followSpeedIndex = sp.getInt("follow_speed", 2).coerceIn(0, 2)
        joystickSpeedIndex = sp.getInt("joystick_speed", 2).coerceIn(0, 2)
        useNpu = sp.getBoolean("use_vulkan_gpu", false)
        useDeepReId = sp.getBoolean("use_deep_reid", true)
        recordEcoMode = sp.getBoolean("record_eco_v2", false)
        adaptiveFps = sp.getBoolean("adaptive_fps_v2", false)
        autoReconnect = sp.getBoolean("auto_reconnect", true)
        hudModeIndex = sp.getInt("hud_mode", 0).coerceIn(0, 2)
        lastDeviceAddr = sp.getString("last_dev_addr", "") ?: ""
        lastDeviceName = sp.getString("last_dev_name", "") ?: ""
    }

    private fun savePrefs() {
        getSharedPreferences("om_tracker_prefs", MODE_PRIVATE).edit()
            .putInt("scene_preset", scenePresetIndex)
            .putInt("model_index_v3", selectedModelIndex)
            .putInt("track_speed", trackSpeedIndex)
            .putInt("follow_speed", followSpeedIndex)
            .putInt("joystick_speed", joystickSpeedIndex)
            .putBoolean("use_vulkan_gpu", useNpu)
            .putBoolean("use_deep_reid", useDeepReId)
            .putBoolean("record_eco_v2", recordEcoMode)
            .putBoolean("adaptive_fps_v2", adaptiveFps)
            .putBoolean("auto_reconnect", autoReconnect)
            .putInt("hud_mode", hudModeIndex)
            .putString("last_dev_addr", lastDeviceAddr)
            .putString("last_dev_name", lastDeviceName)
            .apply()
    }

    private fun requireBle(): Boolean {
        if (!bleReady) {
            Toast.makeText(this, "请先在主页连接 Osmo Mobile 云台", Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    private fun triggerBleScan() {
        if (hasBleScanPermissions()) {
            startBleScanAndOpenDialog()
        } else {
            openScanAfterPerm = true
            requestBlePermissions()
        }
    }

    private fun launchTrackingFlow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先在「设置」中开启悬浮窗权限", Toast.LENGTH_SHORT).show()
            currentTab = 3
            return
        }
        if (!bleReady) {
            Toast.makeText(this, "提示：云台未连接，将仅预览视觉追踪框", Toast.LENGTH_SHORT).show()
        }
        // If TrackerService already holds an active MediaProjection, reuse it directly (no repeat screen-share popup!)
        if (TrackerService.isProjectionActive) {
            val svc = Intent(this, TrackerService::class.java).apply {
                action = TrackerService.ACTION_RESUME_AND_UPDATE
                val modelStr = when (selectedModelIndex) {
                    0 -> "fear_yolo"
                    1 -> "fear"
                    2 -> "person"
                    4 -> "nano"
                    else -> "vit"
                }
                putExtra(TrackerService.EXTRA_MODEL_TYPE, modelStr)
                putExtra(TrackerService.EXTRA_TRACK_SPEED, trackSpeedIndex)
                putExtra(TrackerService.EXTRA_SCENE_PRESET, scenePresetIndex)
                putExtra(TrackerService.EXTRA_USE_NPU, useNpu)
                putExtra(TrackerService.EXTRA_USE_DEEP_REID, useDeepReId)
                putExtra(TrackerService.EXTRA_RECORD_ECO, recordEcoMode)
                putExtra(TrackerService.EXTRA_ADAPTIVE_FPS, adaptiveFps)
                putExtra(TrackerService.EXTRA_HUD_MODE, hudModeIndex)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            return
        }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun startBleScanAndOpenDialog() {
        scannedDevices.clear()
        ble.startScan()
        showScanDialog = true
    }

    private fun refreshPermissions() {
        overlayGranted = Settings.canDrawOverlays(this)
        usageGranted = hasUsageAccess()
        blePermGranted = hasBleScanPermissions()
        accessibilityGranted = GimbalKeyAccessibilityService.isEnabled
    }

    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun hasBleScanPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestBlePermissions() {
        val needed = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed.add(Manifest.permission.BLUETOOTH_SCAN)
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        permLauncher.launch(needed.toTypedArray())
    }

    private fun requestAllInitialPermissions() {
        val needed = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        if (needed.isNotEmpty()) permLauncher.launch(needed.toTypedArray())
    }

    override fun onScanDevice(device: BluetoothDevice, name: String, rssi: Int, hasFff0: Boolean) {
        runOnUiThread {
            if (scannedDevices.none { it.device.address == device.address }) {
                val item = ScannedItem(device, name, rssi, hasFff0)
                if (hasFff0) scannedDevices.add(0, item) else scannedDevices.add(item)
            }
        }
    }

    override fun onStateChanged(state: String, ready: Boolean, mtu: Int) {
        runOnUiThread {
            bleStateText = state
            bleReady = ready
            bleMtu = mtu
            if (ready) {
                bleDeviceName = ble.deviceName.ifEmpty { "Osmo Mobile" }
                bleDeviceAddr = ble.deviceAddress.ifEmpty { "--" }
                if (ble.deviceAddress.isNotBlank()) {
                    lastDeviceAddr = ble.deviceAddress
                    lastDeviceName = bleDeviceName
                    savePrefs()
                }
            }
        }
    }

    override fun onAttitude(yaw: Float, pitch: Float, roll: Float, mode: Int) {
        runOnUiThread {
            yawVal = yaw
            pitchVal = pitch
            rollVal = roll
            gimbalMode = mode
            if (mode != 1 && spinShotEnabled) {
                spinShotEnabled = false
            }
        }
    }

    override fun onBattery(percent: Int, voltageMv: Int, tempC: Float) {
        runOnUiThread {
            batteryPct = percent
            batteryMv = voltageMv
            batteryTempC = tempC
        }
    }

    override fun onGimbalParamsSynced(
        followSpeed: Int, joystickSpeed: Int, joyDirMode: Int,
        invertH: Boolean, invertV: Boolean, spinShot: Boolean, pitchLocked: Boolean, firmware: String
    ) {
        runOnUiThread {
            followSpeedIndex = followSpeed.coerceIn(0, 2)
            joystickSpeedIndex = joystickSpeed.coerceIn(0, 2)
            joystickDirIndex = joyDirMode.coerceIn(0, 1)
            joystickInvertIndex = when {
                invertH && invertV -> 3
                invertV -> 2
                invertH -> 1
                else -> 0
            }
            spinShotEnabled = spinShot
            this.pitchLocked = pitchLocked
            if (firmware.isNotEmpty()) gimbalFirmware = firmware
        }
    }

    override fun onCalibrationUpdate(
        active: Boolean, progress: Int, statusText: String, finished: Boolean, success: Boolean
    ) {
        runOnUiThread {
            calibrationProgress = (progress / 100f).coerceIn(0f, 1f)
            calibrationStatusText = statusText
            if (finished) {
                isCalibrating = false
                Toast.makeText(this, statusText, Toast.LENGTH_SHORT).show()
            } else if (active) {
                isCalibrating = true
            }
        }
    }
}
