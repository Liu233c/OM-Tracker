package com.liu233.omtracker

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

@SuppressLint("MissingPermission")
class GimbalBleClient internal constructor(
    private val context: Context,
    private val ioHandler: Handler = Handler(HandlerThread("GimbalBleIO").apply { start() }.looper),
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter,
    private val nanoTime: () -> Long = System::nanoTime
) {
    interface Listener {
        fun onScanChanged(scan: ScanSnapshot) {}
        fun onStateChanged(state: ConnectionState) {}
        fun onAttitude(yaw: Float, pitch: Float, roll: Float, mode: Int)
        fun onBattery(percent: Int, voltageMv: Int, tempC: Float) {}
        fun onGimbalParamsSynced(
            followSpeed: Int, joystickSpeed: Int, joyDirMode: Int,
            invertH: Boolean, invertV: Boolean, spinShot: Boolean, pitchLocked: Boolean, firmware: String
        ) {}
        fun onCalibrationUpdate(
            active: Boolean, progress: Int, statusText: String, finished: Boolean, success: Boolean
        ) {}
        fun onHardwareButton(buttonCode: Int) {}
        fun onOrientationResult(message: String) {}
    }

    companion object {
        private val UUID_SERVICE_GATT = bluetoothUuid("1801")
        private val UUID_CHAR_SVC_CHG = bluetoothUuid("2a05")
        private val UUID_CCCD = bluetoothUuid("2902")
        private const val TAG = "OmGimbal"
        private const val TRACKING_TIMEOUT_NS = 150_000_000L
        // Mobile 7 idles at ~1 Hz even with a healthy 500 ms BLE heartbeat.
        // Tolerate one lost notification and scheduler jitter before pausing.
        private const val ATTITUDE_HOLD_NS = 2_200_000_000L
        private const val ATTITUDE_TIMEOUT_NS = 3_000_000_000L

        @Volatile
        private var instance: GimbalBleClient? = null

        fun get(ctx: Context): GimbalBleClient =
            instance ?: synchronized(this) {
                instance ?: GimbalBleClient(ctx.applicationContext).also { instance = it }
            }
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val prefs = context.getSharedPreferences("om_tracker_prefs", Context.MODE_PRIVATE)
    private val known = context.getSharedPreferences("verified_gimbals", Context.MODE_PRIVATE)
    private val scanner = GimbalScanner(adapter, ioHandler) { scan ->
        latestScan = scan
        listeners.forEach { it.onScanChanged(scan) }
    }
    @Volatile private var latestScan = ScanSnapshot()
    @Volatile var state = ConnectionState(); private set
    val isReady get() = state.ready
    @Volatile var yaw: Float = 0f; private set
    @Volatile var attitudeNs: Long = 0L; private set
    @Volatile var pitch: Float = 0f; private set
    @Volatile var roll: Float = -90f; private set
    @Volatile var workMode: Int = 2; private set
    @Volatile var hasAttitude: Boolean = false; private set
    @Volatile var batteryPercent: Int = -1; private set
    @Volatile var batteryVoltageMv: Int = 0; private set
    @Volatile var batteryTempC: Float = 0f; private set
    @Volatile var firmwareVersion: String = ""; private set
    @Volatile var followSpeedLevel: Int = 2; private set
    @Volatile var joystickSpeedLevel: Int = 2; private set
    @Volatile var joystickDirMode: Int = 1; private set      // 0=水平/竖直, 1=自由
    @Volatile var joystickInvertH: Boolean = false; private set
    @Volatile var joystickInvertV: Boolean = false; private set
    @Volatile var spinShotEnabled: Boolean = false; private set
    @Volatile var pitchLocked: Boolean = false; private set // 0x04/0x50 id=0x04 (IsPitchLocked): 1=俯仰锁定, 0=云台跟随

    private var profile = GimbalProfile(GimbalModel.UNKNOWN)
    private var gatt: BluetoothGatt? = null
    private var charWrite: BluetoothGattCharacteristic? = null
    private var charNotify: BluetoothGattCharacteristic? = null
    private var currentMtu = 23
    private var refreshedCache = false
    private var decoder = BleDuml.Decoder()
    private var seq = 1
    private val txQueue = ArrayDeque<ByteArray>()
    private var latestVotFrame: ByteArray? = null
    private var pendingStop: ByteArray? = null
    private var trackingDeadlineNs: Long? = null
    // Runs on BLE I/O even when SurfaceTexture stops delivering frames or inference hangs.
    private val trackingTimeout = object : Runnable {
        override fun run() {
            val remaining = (trackingDeadlineNs ?: return) - nanoTime()
            if (remaining > 0) {
                ioHandler.postDelayed(this, (remaining + 999_999L) / 1_000_000L)
            } else {
                if (BuildConfig.DEBUG) Log.d(TAG, "VOT stop timeout")
                queueTrackingStop()
                drainTxQueue()
            }
        }
    }
    private var trackingSent = false
    private var txInFlight = false
    private var rejectedWrites = 0
    private val txWatchdog = Runnable {
        txInFlight = false
        drainTxQueue()
    }
    private var keepaliveTick = 0
    private var lastHeartbeatNs = 0L
    private var maxHeartbeatGapMs = 0L
    private var heartbeatsSent = 0
    private var maxAttitudeGapMs = 0L
    private var attitudesReceived = 0
    private var prev0457Byte5 = 0
    private var autoReconnect = true
    private var startupAttempted = false
    private var reconnectAttempt = 0
    private var verifiedSession = false
    private var automaticAttempt = false
    private var waitingForPeripheral = false
    private var inBackground = true
    private var motorSleepRequested = false
    private var rollPaused = false
    private var firmwareCalibrating = false
    private class Rotation(val to: ShotOrientation, val startedNs: Long) {
        var sentSeq: Int? = null
        var settledNs: Long? = null
    }
    private var rotation: Rotation? = null
    private val rotationTimeout = Runnable { finishRotation("横竖切换超时，未确认到位") }
    private val reconnectDelaysMs = longArrayOf(1500L, 3000L, 5000L, 8000L, 10000L, 10000L)
    private val autoReconnectTask = Runnable {
        if (state.phase == ConnectionPhase.RETRY_WAIT && autoReconnect) {
            state.target?.let { connectInternal(it, retry = true) }
        }
    }
    private val connectTimeout = Runnable { fail("连接超时，请确认云台已开启且未被其他应用占用", retry = true) }
    private val verifyTimeout = Runnable { fail("未收到有效的云台姿态，请检查连接或固件兼容性", retry = verifiedSession) }

    // Real hardware calibration state machine (driven by 0x04/0x08 ACK + 0x04/0x05 flags & attitude settling)
    private var calibActive = false
    private var calibAckReceived = false
    private var calibSawFwFlag = false
    private var calibSawMotion = false
    private var calibStartMs = 0L
    private var calibStillSinceMs = 0L
    private var calibLastYaw = 0f
    private var calibLastPitch = 0f
    private var calibLastRoll = 0f
    private var calibHasPrevAtt = false
    private var calibLastProg = 0

    private val keepaliveTask = object : Runnable {
        override fun run() {
            if (!canTransmit()) return
            if (isReady) {
                val age = nanoTime() - attitudeNs
                if (BuildConfig.DEBUG && (keepaliveTick % 10 == 0 || age >= ATTITUDE_HOLD_NS)) {
                    Log.d(TAG, "Health sent=$heartbeatsSent maxGapMs=$maxHeartbeatGapMs " +
                        "poses=$attitudesReceived maxPoseGapMs=$maxAttitudeGapMs poseAgeMs=${age / 1_000_000} " +
                        "yaw=$yaw pitch=$pitch roll=$roll mode=$workMode " +
                        "battery=$batteryPercent mv=$batteryVoltageMv temp=$batteryTempC")
                    maxHeartbeatGapMs = 0
                    maxAttitudeGapMs = 0
                }
                if (age >= ATTITUDE_HOLD_NS) {
                    updateTrackingAvailability()
                    if (!isReady) return
                    if (age >= ATTITUDE_TIMEOUT_NS && !calibActive && !motorSleepRequested && rotation == null) {
                        return fail("云台连接已断开", retry = true)
                    }
                }
            }
            sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_BLE_MOD, BleDuml.CMD_PUSH, 0, 0, byteArrayOf(2, 0))
            if (isReady && workMode == 1) requestGimbal(0x10, byteArrayOf(0x22))
            if (keepaliveTick++ % 2 == 0) {
                val camInfo = BleDuml.buildCameraInfoPayload(41, 73, 1.0f, 4)
                sendFrame(BleDuml.ADDR_APP, profile.gimbalAddress, BleDuml.CMD_PUSH, 0xEE, 2, camInfo)
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_BLE_MOD, BleDuml.CMD_PUSH, 0xEE, 2, camInfo)
                sendFrame(BleDuml.ADDR_APP, profile.gimbalAddress, BleDuml.CMD_REQ, 4, 0x50, byteArrayOf(1, 4, 5))
            }
            if (canTransmit()) ioHandler.postDelayed(this, 500)
        }
    }

    fun addListener(l: Listener) {
        listeners.addIfAbsent(l)
        l.onScanChanged(latestScan)
        l.onStateChanged(state)
        if (hasAttitude) l.onAttitude(yaw, pitch, roll, workMode)
        if (batteryPercent >= 0) l.onBattery(batteryPercent, batteryVoltageMv, batteryTempC)
        if (isReady) {
            l.onGimbalParamsSynced(
                followSpeedLevel, joystickSpeedLevel, joystickDirMode,
                joystickInvertH, joystickInvertV, spinShotEnabled, pitchLocked, firmwareVersion
            )
        }
        ioHandler.post {
            if (calibActive && l in listeners) l.onCalibrationUpdate(true, calibLastProg, "云台校准中…", false, false)
        }
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    private fun knownTargets(): Map<String, GimbalTarget> = known.all.mapValues { (address, value) ->
        val fields = value.toString().split('|', limit = 2)
        val model = GimbalModel.entries.firstOrNull { it.name == fields.first() } ?: GimbalModel.UNKNOWN
        GimbalTarget(address, model, fields.getOrElse(1) { "" })
    }

    fun lastTarget(): GimbalTarget? {
        val address = prefs.getString("last_dev_addr", "").orEmpty()
        if (address.isEmpty()) return null
        return knownTargets()[address] ?: GimbalDeviceMatcher.identify(address, prefs.getString("last_dev_name", "").orEmpty())
            ?: GimbalTarget(address, GimbalModel.UNKNOWN)
    }

    fun setAutoReconnect(enabled: Boolean) {
        ioHandler.post {
            autoReconnect = enabled
            if (!enabled && (state.phase == ConnectionPhase.RETRY_WAIT || automaticAttempt)) disconnectInternal()
        }
    }

    internal fun setInBackground(background: Boolean) {
        ioHandler.post {
            inBackground = background
            // Hand off an already scheduled retry before a screen-off freeze can delay it.
            if (background && verifiedSession && autoReconnect && state.phase == ConnectionPhase.RETRY_WAIT) {
                state.target?.let { connectInternal(it, retry = true) }
            } else if (!background && autoReconnect && (waitingForPeripheral || state.phase == ConnectionPhase.RETRY_WAIT)) {
                // Returning to foreground: promote passive background wait / backoff timer to immediate active connect
                reconnectAttempt = 0
                state.target?.let { connectInternal(it, retry = true) }
            }
        }
    }

    // Service restoration must never start a scan or move a motor.
    internal fun restoreConnection(complete: () -> Unit) {
        ioHandler.post {
            if (!startupAttempted && state.phase == ConnectionPhase.DISCONNECTED && autoReconnect &&
                prefs.getBoolean("auto_reconnect", true)) {
                val last = lastTarget()
                if (last != null && last.address in knownTargets()) {
                    startupAttempted = true
                    verifiedSession = true
                    connectInternal(last, retry = true)
                }
            }
            complete()
        }
    }

    fun startScan(query: String = "", automatic: Boolean = false) {
        ioHandler.post {
            if (automatic && inBackground) return@post
            val last = lastTarget()
            if (automatic && !startupAttempted && runCatching { adapter?.isEnabled }.getOrNull() == true) {
                startupAttempted = true
                if (autoReconnect && last != null && state.phase == ConnectionPhase.DISCONNECTED) {
                    connectInternal(last, retry = true)
                }
            }
            if (automatic && (isReady || state.busy || latestScan.state == ScanState.SEARCHING)) return@post
            scanner.start(GimbalDiscovery(last?.address.orEmpty(), knownTargets(), query.trim()))
        }
    }

    fun stopScan() {
        ioHandler.post { scanner.stop() }
    }

    fun onBluetoothOff() {
        ioHandler.post {
            scanner.bluetoothOff()
            if (state.phase != ConnectionPhase.DISCONNECTED) {
                startupAttempted = false
                fail("蓝牙已关闭")
            }
        }
    }

    fun connect(target: GimbalTarget) {
        ioHandler.post {
            if (state.busy && target == state.target) return@post
            scanner.stop()
            startupAttempted = true
            reconnectAttempt = 0
            verifiedSession = false
            connectInternal(target, retry = false)
        }
    }

    fun disconnect() {
        ioHandler.post { disconnectInternal() }
    }

    private fun disconnectInternal() {
        reconnectAttempt = 0
        verifiedSession = false
        closeGatt()
        update(ConnectionState())
    }

    private fun update(next: ConnectionState) {
        state = next
        if (BuildConfig.DEBUG) Log.d(TAG, "${next.phase} ${next.target?.model} ${next.message} mtu=$currentMtu")
        listeners.forEach { it.onStateChanged(next) }
    }

    private fun connectInternal(target: GimbalTarget, retry: Boolean) {
        closeGatt()
        automaticAttempt = retry
        // Only keep waiting for a device that was actually verified in this session.
        waitingForPeripheral = retry && verifiedSession &&
            (inBackground || reconnectAttempt >= reconnectDelaysMs.size)
        profile = GimbalProfile(target.model)
        val verb = if (waitingForPeripheral) "等待云台上线" else if (retry) "正在重连" else "正在连接"
        update(ConnectionState(ConnectionPhase.CONNECTING, "$verb ${target.label}", target))
        try {
            if (adapter?.isEnabled != true) return fail("请先开启蓝牙")
            val device = scanner.deviceFor(target) ?: adapter.getRemoteDevice(target.address)
            gatt = device.connectGatt(context, waitingForPeripheral, gattCallback, BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M_MASK, ioHandler)
            if (gatt == null) return fail("无法建立云台连接", retry = verifiedSession)
            if (!waitingForPeripheral) ioHandler.postDelayed(connectTimeout, 15_000)
        } catch (_: SecurityException) {
            fail("请允许蓝牙权限")
        } catch (_: IllegalArgumentException) {
            fail("设备记录已失效，请重新搜索")
        }
    }

    private fun closeGatt() {
        ioHandler.removeCallbacks(rotationTimeout)
        if (rotation != null) listeners.forEach { it.onOrientationResult("云台已断开，未确认横竖切换") }
        rotation = null
        firmwareCalibrating = false
        automaticAttempt = false
        waitingForPeripheral = false
        motorSleepRequested = false
        rollPaused = false
        lastHeartbeatNs = 0
        heartbeatsSent = 0
        maxHeartbeatGapMs = 0
        attitudesReceived = 0
        maxAttitudeGapMs = 0
        ioHandler.removeCallbacks(autoReconnectTask)
        ioHandler.removeCallbacks(connectTimeout)
        ioHandler.removeCallbacks(verifyTimeout)
        ioHandler.removeCallbacks(keepaliveTask)
        ioHandler.removeCallbacks(initialSync)
        ioHandler.removeCallbacks(txWatchdog)
        ioHandler.removeCallbacks(trackingTimeout)
        trackingDeadlineNs = null
        pendingStop = null
        ioHandler.removeCallbacks(calibrationTimeout)
        txQueue.clear()
        latestVotFrame = null
        trackingSent = false
        txInFlight = false
        rejectedWrites = 0
        decoder = BleDuml.Decoder()
        hasAttitude = false
        attitudeNs = 0L
        batteryPercent = -1
        batteryVoltageMv = 0
        batteryTempC = 0f
        firmwareVersion = ""
        followSpeedLevel = 2
        joystickSpeedLevel = 2
        joystickDirMode = 1
        joystickInvertH = false
        joystickInvertV = false
        spinShotEnabled = false
        pitchLocked = false
        prev0457Byte5 = 0
        currentMtu = 23
        refreshedCache = false
        val old = gatt
        gatt = null
        charWrite = null
        charNotify = null
        runCatching { old?.disconnect() }
        runCatching { old?.close() }
        if (calibActive) {
            calibActive = false
            notifyCalibration(false, 0, "云台连接已断开，校准中断", true, false)
        }
    }

    private fun fail(reason: String, retry: Boolean = false) {
        val target = state.target
        if (BuildConfig.DEBUG && hasAttitude) Log.d(TAG, "Link ended: $reason roll=$roll battery=$batteryPercent " +
            "poseAgeMs=${(nanoTime() - attitudeNs) / 1_000_000} sent=$heartbeatsSent")
        val canRetry = retry && autoReconnect && target != null && target.address == lastTarget()?.address &&
            (verifiedSession || reconnectAttempt < reconnectDelaysMs.size)
        // The OS can freeze our process as soon as the live Bluetooth link goes away.
        // Register autoConnect in this callback. If registration itself fails or a
        // passive attempt is rejected, use the normal backoff instead of recursing.
        if (canRetry && target != null && inBackground && verifiedSession && isReady) {
            return connectInternal(target, retry = true)
        }
        closeGatt()
        if (canRetry) {
            val delay = if (reconnectAttempt < reconnectDelaysMs.size) reconnectDelaysMs[reconnectAttempt++] else 30_000L
            update(ConnectionState(ConnectionPhase.RETRY_WAIT, "$reason，稍后自动重连", target))
            ioHandler.postDelayed(autoReconnectTask, delay)
        } else {
            verifiedSession = false
            reconnectAttempt = 0
            update(ConnectionState(message = reason))
        }
    }

    private fun markReady() {
        val target = state.target ?: return
        scanner.stop()
        ioHandler.removeCallbacks(connectTimeout)
        ioHandler.removeCallbacks(verifyTimeout)
        reconnectAttempt = 0
        verifiedSession = true
        automaticAttempt = false
        known.edit().putString(target.address, "${target.model.name}|${target.code}").apply()
        prefs.edit().putString("last_dev_addr", target.address).putString("last_dev_name", target.label).apply()
        update(readyState(target))
        ioHandler.postDelayed(initialSync, 350L)
    }

    private fun trackingBlocked(): String? {
        if (motorSleepRequested) return "已请求电机休眠，追踪暂停"
        rotation?.let { return "正在转为${it.to.label}拍，追踪暂停" }
        if (!profile.canTrack(currentMtu)) return "当前连接仅支持基础控制，无法发送追踪框"
        if (nanoTime() - attitudeNs >= ATTITUDE_HOLD_NS) return "未收到新姿态，已暂停跟随"
        if (rollPaused) return "横滚偏离水平，已暂停跟随，请检查夹持"
        return null
    }

    private fun readyState(target: GimbalTarget): ConnectionState {
        val reason = trackingBlocked()
        return ConnectionState(ConnectionPhase.READY, reason ?: "云台已连接", target, reason == null, rotation?.to)
    }

    private fun updateTrackingAvailability() {
        if (!isReady) return
        val reason = trackingBlocked()
        if (state.canTrack == (reason == null) && (reason == null || state.message == reason)) return
        val stop = reason != null && trackingDeadlineNs != null
        if (stop) queueTrackingStop()
        update(readyState(state.target ?: return))
        if (stop) drainTxQueue()
    }

    private fun notifyCalibration(
        active: Boolean, progress: Int, statusText: String, finished: Boolean, success: Boolean
    ) {
        listeners.forEach { it.onCalibrationUpdate(active, progress, statusText, finished, success) }
    }

    // connectGatt delivers callbacks on ioHandler, the same queue as connect/disconnect and writes.
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (BuildConfig.DEBUG) Log.d(TAG, "Disconnected status=$status")
                return fail("云台连接已断开", retry = true)
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (waitingForPeripheral) {
                    waitingForPeripheral = false
                    ioHandler.postDelayed(connectTimeout, 15_000)
                }
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                if (!g.requestMtu(517) && !g.discoverServices()) fail("无法识别云台服务")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) currentMtu = mtu
            if (state.phase == ConnectionPhase.CONNECTING && charWrite == null) {
                if (!g.discoverServices()) fail("无法识别云台服务")
            } else if (isReady) {
                updateTrackingAvailability()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt || charWrite != null) return
            if (status != BluetoothGatt.GATT_SUCCESS) return fail("云台服务发现失败")
            if (BuildConfig.DEBUG) g.services.forEach { svc ->
                Log.d(TAG, "Service ${svc.uuid}: " + svc.characteristics.joinToString { "${it.uuid}/${it.properties}" })
            }
            val service = g.getService(profile.service) ?: run {
                if (!refreshedCache) {
                    refreshedCache = true
                    runCatching { g.javaClass.getMethod("refresh").invoke(g) }
                    if (g.discoverServices()) return
                }
                return fail("未找到兼容的云台服务")
            }
            val write = service.getCharacteristic(profile.write)
            val notify = service.getCharacteristic(profile.notify)
            if (write == null || notify == null ||
                write.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE == 0
            ) return fail("此设备不支持当前云台控制协议")
            charWrite = write
            charNotify = notify
            val changed = g.getService(UUID_SERVICE_GATT)?.getCharacteristic(UUID_CHAR_SVC_CHG)
            if (changed == null || !subscribe(g, changed)) subscribeGimbal(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (g !== gatt || descriptor.uuid != UUID_CCCD || state.phase != ConnectionPhase.CONNECTING) return
            if (descriptor.characteristic.uuid == UUID_CHAR_SVC_CHG) return subscribeGimbal(g)
            if (descriptor.characteristic !== charNotify) return
            if (status != BluetoothGatt.GATT_SUCCESS) return fail("云台状态订阅失败")
            update(state.copy(phase = ConnectionPhase.VERIFYING, message = "正在验证云台通信"))
            ioHandler.postDelayed(verifyTimeout, 5000)
            keepaliveTick = 0
            ioHandler.post(keepaliveTask)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (g !== gatt || characteristic !== charWrite) return
            if (status != BluetoothGatt.GATT_SUCCESS) return fail("云台指令发送失败", retry = true)
            ioHandler.removeCallbacks(txWatchdog)
            txInFlight = false
            drainTxQueue()
        }

        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) ch.value?.let { onCharacteristicChanged(g, ch, it) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            if (g !== gatt || ch !== charNotify || !canTransmit()) return
            decoder.accept(value, ::onFrame)
        }
    }

    private fun subscribeGimbal(g: BluetoothGatt) {
        if (charNotify?.let { subscribe(g, it) } != true) fail("无法订阅云台状态")
    }

    private fun subscribe(g: BluetoothGatt, ch: BluetoothGattCharacteristic): Boolean {
        val descriptor = ch.getDescriptor(UUID_CCCD) ?: return false
        val value = when {
            ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            ch.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            else -> return false
        }
        if (!g.setCharacteristicNotification(ch, true)) return false
        return if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(descriptor)
        }
    }

    private fun control(action: () -> Unit) {
        val session = state
        if (!session.ready) return
        ioHandler.post { if (session === state) action() }
    }

    fun sendVotBox(
        valid: Boolean, cx: Float, cy: Float, w: Float, h: Float, sourceNs: Long = nanoTime()
    ) = control {
        if (!state.canTrack) return@control
        if (valid) {
            if (trackingBlocked() != null) {
                updateTrackingAvailability()
                return@control
            }
            val age = nanoTime() - sourceNs
            if (age !in 0L until TRACKING_TIMEOUT_NS) return@control
            if (trackingDeadlineNs == null) {
                ioHandler.postDelayed(trackingTimeout, (TRACKING_TIMEOUT_NS - age + 999_999L) / 1_000_000L)
            }
            trackingDeadlineNs = sourceNs + TRACKING_TIMEOUT_NS
            latestVotFrame = encodeTracking(true, cx, cy, w, h)
        } else {
            queueTrackingStop()
        }
        drainTxQueue()
    }

    private fun encodeTracking(valid: Boolean, cx: Float, cy: Float, w: Float, h: Float): ByteArray {
        val pay = BleDuml.buildVotPayload(System.currentTimeMillis() * 1000L, 720, 1280, valid, cx, cy, w, h)
        return BleDuml.Frame(BleDuml.ADDR_APP, profile.gimbalAddress, seq++ and 0xffff,
            BleDuml.CMD_REQ, 0x23, profile.trackingCommand, pay).encode()
    }

    private fun queueTrackingStop() {
        ioHandler.removeCallbacks(trackingTimeout)
        trackingDeadlineNs = null
        latestVotFrame = null
        pendingStop = encodeTracking(false, .5f, .5f, .2f, .2f)
    }

    private val calibrationTimeout = Runnable {
        if (calibActive) {
            calibActive = false
            notifyCalibration(false, 0, "云台校准超时，请检查云台状态", true, false)
        }
    }

    /**
     * Recenter gimbal WITHOUT changing its current work mode:
     * 0x04/0x4C payload: byte[0] = current workMode (from 0x04/0x05), byte[1] = 0x01 (enable return center).
     */
    fun sendReturnCenter() = control {
        if (rotation != null) return@control
        sendFrame(
            BleDuml.ADDR_APP, profile.gimbalAddress, BleDuml.CMD_REQ,
            0x04, 0x4C, byteArrayOf(workMode.toByte(), 0x01)
        )
    }

    // Mimo 10006373 GimbalVerticalShotEnabledOMSet uses 04/44 FE 03 (portrait)
    // or FE 01 (landscape). This is separate from mode/recenter (04/4C).
    fun switchOrientation() = control {
        if (rotation != null) return@control
        val current = ShotOrientation.fromRoll(roll)
        val blocked = when {
            profile.model == GimbalModel.UNKNOWN || profile.model == GimbalModel.OMSE -> "当前云台请双击物理切换键切换横竖拍"
            calibActive || firmwareCalibrating -> "校准中，请稍后再切换"
            motorSleepRequested -> "电机休眠中，无法切换"
            !hasAttitude || nanoTime() - attitudeNs >= ATTITUDE_HOLD_NS -> "请等待云台回传新姿态"
            current == null || rollPaused -> "请确认手机夹稳且云台已摆正"
            else -> null
        }
        if (blocked != null) {
            listeners.forEach { it.onOrientationResult(blocked) }
            return@control
        }
        val change = Rotation(checkNotNull(current).opposite, nanoTime())
        rotation = change
        // Invalidate the old selection and give the stop frame priority over rotation.
        updateTrackingAvailability()
        if (rotation !== change) return@control
        ioHandler.postDelayed(rotationTimeout, 5_000L)
        requestGimbal(0x44, byteArrayOf(0xFE.toByte(), change.to.command))
    }

    private fun finishRotation(message: String) {
        if (rotation == null) return
        rotation = null
        ioHandler.removeCallbacks(rotationTimeout)
        txQueue.removeAll { it.isRotationCommand() }
        updateTrackingAvailability()
        listeners.forEach { it.onOrientationResult(message) }
    }

    private fun ByteArray.isRotationCommand() = this[9].toInt() == 4 && this[10].toInt() == 0x44

    // An ACK confirms receipt only. Require two fresh, separated samples at the destination.
    private fun observeRotation(now: Long) {
        val change = rotation ?: return
        if (change.sentSeq == null) return
        if (ShotOrientation.fromRoll(roll) != change.to) {
            change.settledNs = null
            return
        }
        val first = change.settledNs
        if (first == null) change.settledNs = now
        else if (now - first >= 120_000_000L) finishRotation("已切换为${change.to.label}拍")
    }

    // All reads and writes run on the same GATT handler as verification and tracking.
    private fun requestGimbal(id: Int, payload: ByteArray) {
        sendFrame(BleDuml.ADDR_APP, profile.gimbalAddress, BleDuml.CMD_REQ, 4, id, payload)
    }

    private val initialSync = Runnable {
        if (!isReady) return@Runnable
        // The 22-byte firmware query cannot fit in the default 20-byte ATT payload.
        val firmwareQuery = byteArrayOf(4, 0, 0, 0, 0, -1, -1, -1, -1)
        if (BleDuml.HEADER_LEN + firmwareQuery.size + 2 <= currentMtu - 3) {
            sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_BLE_MOD, BleDuml.CMD_REQ, 0, 0x4F, firmwareQuery)
        }
        requestGimbal(0x10, byteArrayOf(0x82.toByte()))
        requestGimbal(0x10, byteArrayOf(0x43))
        requestGimbal(0x10, byteArrayOf(0x22))
        requestGimbal(0x50, byteArrayOf(1, 1, 2, 3, 4, 5))
    }

    // The firmware distinguishes FPV from SpinShot by 0x22, and follow from
    // pitch lock by 0x04. Preserve the device's required write order.
    fun setWorkMode(mode: Int) = control {
        if (rotation != null) return@control
        spinShotEnabled = mode == 3
        if (spinShotEnabled) {
            requestGimbal(0x4C, byteArrayOf(1, 0))
            requestGimbal(0x0F, byteArrayOf(0x22, 1, 0x28))
        } else {
            requestGimbal(0x0F, byteArrayOf(0x22, 1, 0))
            if (mode == 1) {
                requestGimbal(0x4C, byteArrayOf(1, 0))
            } else {
                pitchLocked = mode == 0
                requestGimbal(0x4C, byteArrayOf(2, 0))
                requestGimbal(0x50, byteArrayOf(0, 4, 1, if (pitchLocked) 1 else 0))
            }
        }
        notifyParamsSynced()
    }

    fun fineTuneRoll(delta0p1Deg: Int) = control {
        if (rotation != null) return@control
        requestGimbal(0x07, byteArrayOf(delta0p1Deg.coerceIn(-10, 10).toByte(), 0))
    }

    fun setJoystickInvert(invertH: Boolean, invertV: Boolean) = control {
        joystickInvertH = invertH
        joystickInvertV = invertV
        requestGimbal(0x50, byteArrayOf(0, 3, 1, if (invertH) 1 else 0))
        requestGimbal(0x50, byteArrayOf(0, 2, 1, if (invertV) 1 else 0))
        notifyParamsSynced()
    }

    fun setJoystickControlDirection(mode: Int) = control {
        joystickDirMode = mode.coerceIn(0, 1)
        requestGimbal(0x50, byteArrayOf(0, 1, 1, joystickDirMode.toByte()))
        notifyParamsSynced()
    }

    /**
     * Trigger gimbal auto-calibration via 0x04/0x08 and track real hardware ACK + 0x04/0x05 telemetry.
     */
    fun startAutoCalibration() = control {
        if (calibActive || rotation != null) return@control
        ioHandler.removeCallbacks(calibrationTimeout)
        ioHandler.postDelayed(calibrationTimeout, 25_000)
        calibActive = true
        calibAckReceived = false
        calibSawFwFlag = false
        calibSawMotion = false
        calibStartMs = System.currentTimeMillis()
        calibStillSinceMs = 0L
        calibHasPrevAtt = false
        calibLastProg = 0
        notifyCalibration(true, 0, "正在等待云台响应校准指令...", finished = false, success = false)
        sendFrame(
            BleDuml.ADDR_APP, profile.gimbalAddress, BleDuml.CMD_REQ,
            0x04, 0x08, ByteArray(0)
        )
    }

    /**
     * Turn gimbal motors on/off (sleep/wake) via 0x04/0x0D.
     */
    fun setMotorPower(enabled: Boolean) = control {
        motorSleepRequested = !enabled
        if (!enabled) finishRotation("已请求休眠，横竖切换中断")
        updateTrackingAvailability()
        sendFrame(
            BleDuml.ADDR_APP, profile.gimbalAddress, BleDuml.CMD_REQ,
            0x04, 0x0D, byteArrayOf(if (enabled) 0x01 else 0x00)
        )
    }

    /**
     * Set gimbal follow speed via 0x04/0x0F (param 0x82):
     *   0 = Slow (0x01), 1 = Medium (0x02), 2 = Fast (0x03)
     */
    fun setFollowSpeed(levelIndex: Int) = control {
        followSpeedLevel = levelIndex.coerceIn(0, 2)
        val v = (followSpeedLevel + 1).toByte()
        sendFrame(
            BleDuml.ADDR_APP, profile.gimbalAddress, BleDuml.CMD_REQ,
            0x04, 0x0F, byteArrayOf(0x82.toByte(), 0x01, v)
        )
    }

    /**
     * Set gimbal joystick speed via 0x04/0x0F (param 0x43):
     *   0 = Slow (0x54=84), 1 = Medium (0xA8=168), 2 = Fast (0xFC=252)
     */
    fun setJoystickSpeed(levelIndex: Int) = control {
        joystickSpeedLevel = levelIndex.coerceIn(0, 2)
        val v = when (joystickSpeedLevel) {
            0 -> 0x54.toByte()
            1 -> 0xA8.toByte()
            else -> 0xFC.toByte()
        }
        sendFrame(
            BleDuml.ADDR_APP, profile.gimbalAddress, BleDuml.CMD_REQ,
            0x04, 0x0F, byteArrayOf(0x43.toByte(), 0x01, v)
        )
    }

    private fun canTransmit() = isReady || state.phase == ConnectionPhase.VERIFYING

    private fun sendFrame(sender: Int, receiver: Int, cmdType: Int, cmdSet: Int, cmdId: Int, payload: ByteArray) {
        if (!canTransmit()) return
        val raw = BleDuml.Frame(sender, receiver, seq++ and 0xffff, cmdType, cmdSet, cmdId, payload).encode()
        if (txQueue.size >= 64) return fail("云台通信拥堵", retry = verifiedSession)
        txQueue.addLast(raw)
        drainTxQueue()
    }

    private fun drainTxQueue() {
        val g = gatt ?: return
        val ch = charWrite ?: return
        if (!canTransmit() || txInFlight) return
        // A delayed GATT callback can run before the timeout itself. Recheck before writing.
        trackingDeadlineNs?.let { if (nanoTime() >= it || trackingBlocked() != null) queueTrackingStop() }
        val stop = pendingStop
        val tracking = stop == null && txQueue.isEmpty()
        val raw = when {
            stop != null -> stop.also { pendingStop = null }
            tracking -> latestVotFrame?.also { latestVotFrame = null } ?: return
            else -> txQueue.removeFirst()
        }
        val turning = raw.isRotationCommand()
        if (turning) {
            val change = rotation
            if (change == null || nanoTime() - change.startedNs >= 500_000_000L ||
                nanoTime() - attitudeNs >= ATTITUDE_HOLD_NS || ShotOrientation.fromRoll(roll) != change.to.opposite) {
                finishRotation("指令延迟或姿态变化，已取消横竖切换")
                return drainTxQueue()
            }
        }
        txInFlight = true
        val ok = try {
            writeWithoutResponse(g, ch, raw)
        } catch (_: SecurityException) {
            return fail("请允许蓝牙权限")
        }
        if (ok) {
            rejectedWrites = 0
            if (turning) {
                rotation?.sentSeq = (raw[6].toInt() and 0xff) or ((raw[7].toInt() and 0xff) shl 8)
                if (BuildConfig.DEBUG) Log.d(TAG, "tx orientation=${rotation?.to} seq=${rotation?.sentSeq}")
            }
            if (BuildConfig.DEBUG && raw[9].toInt() == 0 && raw[10].toInt() == 0) {
                val now = nanoTime()
                if (heartbeatsSent++ > 0) maxHeartbeatGapMs = maxOf(maxHeartbeatGapMs, (now - lastHeartbeatNs) / 1_000_000)
                lastHeartbeatNs = now
            }
            if (BuildConfig.DEBUG && raw[9].toInt() == 4) {
                when (raw[10].toInt()) {
                    0x0D -> Log.d(TAG, "tx motor enable=${raw[11]}")
                    0x4C -> Log.d(TAG, "tx mode=${raw[11]} recenter=${raw[12]}")
                    0x08 -> Log.d(TAG, "tx calibration")
                }
            }
            if (BuildConfig.DEBUG && raw[9].toInt() == 0x23 && tracking != trackingSent) {
                trackingSent = tracking
                Log.d(TAG, "VOT active=$tracking bytes=${raw.size}")
            }
        } else {
            if (++rejectedWrites >= 3) return fail("云台指令发送失败", retry = verifiedSession)
            // A rejected tracking write must still be replaceable by a newer box or a stop.
            when {
                stop != null -> pendingStop = raw
                tracking -> latestVotFrame = raw
                else -> txQueue.addFirst(raw)
            }
        }
        ioHandler.postDelayed(txWatchdog, 50)
    }

    @Suppress("DEPRECATION")
    private fun writeWithoutResponse(g: BluetoothGatt, ch: BluetoothGattCharacteristic, raw: ByteArray): Boolean {
        val type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        if (Build.VERSION.SDK_INT >= 33) return g.writeCharacteristic(ch, raw, type) == BluetoothStatusCodes.SUCCESS
        ch.writeType = type
        ch.value = raw
        return g.writeCharacteristic(ch)
    }

    private fun onFrame(frame: BleDuml.Frame) {
        if (BuildConfig.DEBUG && (state.phase == ConnectionPhase.VERIFYING ||
            frame.cmdSet == 4 && frame.cmdId != 5 && frame.cmdId != 0x50 && frame.cmdType and 0x80 != 0)) {
            Log.d(TAG, "rx ${frame.sender}->${frame.receiver} ${frame.cmdSet}/${frame.cmdId} size=${frame.payload.size} first=${frame.payload.firstOrNull()}")
        }
        if (frame.receiver != BleDuml.ADDR_APP) return
        // Only a valid attitude from the selected gimbal can open the control path.
        // In particular, a renamed device under verification cannot trigger camera buttons.
        if (frame.cmdSet != 4 || (frame.cmdId != 5 && frame.cmdId != 8)) {
            if (isReady) onDeviceUpdate(frame)
            return
        }
        if (frame.sender != profile.gimbalAddress) return
        if (frame.cmdId == 8 && frame.cmdType and 0x80 != 0 && calibActive) {
            val errCode = frame.payload.firstOrNull()?.toInt()?.and(0xff) ?: return
            if (errCode == 0) {
                calibAckReceived = true
                calibLastProg = maxOf(calibLastProg, 8)
                notifyCalibration(true, calibLastProg, "云台已接受指令，正在自动校准...", false, false)
            } else {
                calibActive = false
                notifyCalibration(false, 0, "云台拒绝校准，请检查云台状态", true, false)
            }
        } else if (frame.cmdId == 5) {
            val att = BleDuml.decodeAttitude0405(frame.payload) ?: return
            yaw = att.yaw
            pitch = att.pitch
            roll = att.roll
            val now = nanoTime()
            if (BuildConfig.DEBUG && attitudesReceived++ > 0) {
                maxAttitudeGapMs = maxOf(maxAttitudeGapMs, (now - attitudeNs) / 1_000_000)
            }
            attitudeNs = now
            if (BuildConfig.DEBUG && (!hasAttitude || workMode != att.workMode)) {
                Log.d(TAG, "Attitude yaw=$yaw pitch=$pitch roll=$roll mode=${att.workMode}")
            }
            val changedMode = hasAttitude && workMode != att.workMode
            workMode = att.workMode
            // Only horizon-level modes. Allow FPV and SpinShot to roll freely.
            val angle = kotlin.math.abs(roll) % 90f
            rollPaused = (workMode == 0 || workMode == 2) &&
                minOf(angle, 90f - angle) > (if (rollPaused) 10f else 15f)
            hasAttitude = true
            // On OM SE, 0x04/0x05 byte[7] bit 4 can be set during normal operation (only trust during active calib)
            firmwareCalibrating = (profile.model != GimbalModel.OMSE || calibActive) && att.isCalibrating
            if (firmwareCalibrating) finishRotation("云台正在校准，横竖切换中断")
            else observeRotation(now)
            if (state.phase == ConnectionPhase.VERIFYING) markReady() else updateTrackingAvailability()
            if (!isReady) return
            if (workMode != 1 && spinShotEnabled) {
                spinShotEnabled = false
                notifyParamsSynced()
            } else if (changedMode && workMode == 1) {
                requestGimbal(0x10, byteArrayOf(0x22))
            }
            listeners.forEach { it.onAttitude(yaw, pitch, roll, workMode) }
            if (calibActive) processCalibrationTelemetry(att)
        }
    }

    private fun onDeviceUpdate(frame: BleDuml.Frame) {
        val p = frame.payload
        fun u(i: Int) = p[i].toInt() and 0xff
        val response = frame.cmdType and BleDuml.CMD_RSP != 0
        when (frame.cmdSet) {
            0x00 -> if (frame.cmdId == 0x4F && response && p.size >= 14) {
                val version = String(p, 9, p.size - 9, Charsets.US_ASCII).trim { it <= ' ' }
                if (version.length >= 5 && version.all { it.isDigit() || it == '.' }) {
                    firmwareVersion = version
                    notifyParamsSynced()
                }
            }
            0x02 -> if (frame.cmdId == 0x7C && p.firstOrNull() == 1.toByte()) {
                listeners.forEach { it.onHardwareButton(0x01) }
            }
            0x05 -> if (frame.cmdId == 0x06 && p.size >= 34 && u(0) <= 100) {
                batteryPercent = u(0)
                batteryVoltageMv = u(16) or (u(17) shl 8)
                val kelvinTenths = u(32) or (u(33) shl 8)
                if (kelvinTenths in 2200..3800) batteryTempC = kelvinTenths / 10f - 273.15f
                listeners.forEach { it.onBattery(batteryPercent, batteryVoltageMv, batteryTempC) }
            }
            0x04 -> if (frame.sender == profile.gimbalAddress) when (frame.cmdId) {
                0x44 -> if (response && frame.seq == rotation?.sentSeq && p.isNotEmpty() && u(0) != 0) {
                    finishRotation("云台拒绝横竖切换（错误码 ${u(0)}）")
                }
                0x57 -> if (p.size >= 6) {
                    val flags = u(5)
                    if (flags and 0x20 != 0 && prev0457Byte5 and 0x20 == 0) {
                        listeners.forEach { it.onHardwareButton(0x10) }
                    }
                    prev0457Byte5 = flags
                }
                0x10 -> if (response && p.size >= 4 && u(0) == 0) {
                    val value = u(3)
                    when (u(1)) {
                        0x82 -> if (value in 1..3) followSpeedLevel = value - 1 else return
                        0x43 -> joystickSpeedLevel = when {
                            value <= 0x6E -> 0
                            value <= 0xD2 -> 1
                            else -> 2
                        }
                        0x22 -> {
                            val enabled = workMode == 1 && value == 0x28
                            if (spinShotEnabled == enabled) return
                            spinShotEnabled = enabled
                        }
                        else -> return
                    }
                    notifyParamsSynced()
                }
                0x50 -> if (p.size >= 5 && u(0) == 0 && u(1) == 1) {
                    // Read response [error, operation, (id, length, value...)...].
                    var offset = 2
                    var changed = false
                    while (offset + 2 < p.size) {
                        val length = u(offset + 1)
                        if (length == 0 || offset + 2 + length > p.size) break
                        val value = u(offset + 2)
                        when (u(offset)) {
                            1 -> joystickDirMode = value.coerceIn(0, 1)
                            2 -> joystickInvertV = value != 0
                            3 -> joystickInvertH = value != 0
                            4 -> if (pitchLocked != (value != 0)) {
                                pitchLocked = value != 0
                                changed = true
                            }
                        }
                        if (u(offset) in 1..3) changed = true
                        offset += 2 + length
                    }
                    if (changed) notifyParamsSynced()
                }
            }
        }
    }

    private fun notifyParamsSynced() {
        listeners.forEach {
            it.onGimbalParamsSynced(
                followSpeedLevel, joystickSpeedLevel, joystickDirMode,
                joystickInvertH, joystickInvertV, spinShotEnabled, pitchLocked, firmwareVersion
            )
        }
    }

    private fun processCalibrationTelemetry(att: BleDuml.Attitude0405) {
        val now = System.currentTimeMillis()
        val elapsed = now - calibStartMs
        val delta = if (calibHasPrevAtt) {
            kotlin.math.abs(att.yaw - calibLastYaw) +
                kotlin.math.abs(att.pitch - calibLastPitch) +
                kotlin.math.abs(att.roll - calibLastRoll)
        } else {
            0f
        }
        calibLastYaw = att.yaw
        calibLastPitch = att.pitch
        calibLastRoll = att.roll
        calibHasPrevAtt = true

        // 1. Prefer explicit firmware calibration flag & progress byte when reported by gimbal
        if (att.isCalibrating) {
            calibSawFwFlag = true
            val p = if (att.calibProgress in 0..100) att.calibProgress else ((elapsed / 120L).toInt().coerceIn(10, 95))
            calibLastProg = maxOf(calibLastProg, p)
            notifyCalibration(true, calibLastProg, "云台固件校准中...", finished = false, success = false)
            return
        }
        if (calibSawFwFlag) {
            calibActive = false
            notifyCalibration(
                false, 100,
                if (att.calibSuccess) "云台自动校准完成" else "云台未确认校准成功",
                finished = true, success = att.calibSuccess
            )
            return
        }

        // 2. Fallback: track physical sweep -> settle completion from real 0x04/0x05 attitude
        if (delta > 1.2f) {
            calibSawMotion = true
            calibStillSinceMs = 0L
            val est = (15 + (elapsed / 160L).toInt()).coerceAtMost(86).coerceAtLeast(calibLastProg)
            calibLastProg = est
            notifyCalibration(true, calibLastProg, "云台正在自动扫轴校准...", finished = false, success = false)
        } else if (calibSawMotion && elapsed >= 3500L) {
            if (delta < 0.35f) {
                if (calibStillSinceMs == 0L) calibStillSinceMs = now
                val stillMs = now - calibStillSinceMs
                val est = (86 + (stillMs * 14 / 1800).toInt()).coerceAtMost(99).coerceAtLeast(calibLastProg)
                calibLastProg = est
                if (stillMs >= 1800L) {
                    calibActive = false
                    notifyCalibration(false, 100, "云台自动校准完成", finished = true, success = true)
                } else {
                    notifyCalibration(true, calibLastProg, "云台正在归位稳定...", finished = false, success = false)
                }
            } else {
                calibStillSinceMs = 0L
            }
        } else if (calibAckReceived) {
            val est = (10 + (elapsed / 220L).toInt()).coerceAtMost(80).coerceAtLeast(calibLastProg)
            calibLastProg = est
            notifyCalibration(true, calibLastProg, "云台校准进行中...", finished = false, success = false)
        }
    }
}
