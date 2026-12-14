package com.liu233.omtracker

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@SuppressLint("MissingPermission")
class GimbalBleClient private constructor(private val ctx: Context) {

    interface Listener {
        fun onScanDevice(device: BluetoothDevice, name: String, rssi: Int, hasFff0: Boolean)
        fun onStateChanged(state: String, ready: Boolean, mtu: Int)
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
    }

    companion object {
        val UUID_SERVICE_MAIN: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        val UUID_CHAR_WRITE: UUID   = UUID.fromString("0000fff5-0000-1000-8000-00805f9b34fb")
        val UUID_CHAR_NOTIFY: UUID  = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb")
        val UUID_SERVICE_GATT: UUID = UUID.fromString("00001801-0000-1000-8000-00805f9b34fb")
        val UUID_CHAR_SVC_CHG: UUID = UUID.fromString("00002a05-0000-1000-8000-00805f9b34fb")
        val UUID_CCCD: UUID         = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        @Volatile
        private var instance: GimbalBleClient? = null

        fun get(ctx: Context): GimbalBleClient =
            instance ?: synchronized(this) {
                instance ?: GimbalBleClient(ctx.applicationContext).also { instance = it }
            }
    }

    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val ioThread = HandlerThread("GimbalBleIO").apply { start() }
    private val ioHandler = Handler(ioThread.looper)
    private val listeners = CopyOnWriteArrayList<Listener>()

    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private val seenDevices = LinkedHashMap<String, BluetoothDevice>()

    private var gatt: BluetoothGatt? = null
    private var charWrite: BluetoothGattCharacteristic? = null
    private var charNotify: BluetoothGattCharacteristic? = null
    private var charSvcChg: BluetoothGattCharacteristic? = null

    @Volatile var isReady: Boolean = false; private set
    @Volatile var currentMtu: Int = 23; private set
    @Volatile var currentState: String = "未连接"; private set
    @Volatile var deviceName: String = ""; private set
    @Volatile var deviceAddress: String = ""; private set
    @Volatile var yaw: Float = 0f; private set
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

    private val seqGen = AtomicInteger(1)
    private val txQueue = ConcurrentLinkedQueue<ByteArray>()
    // Conflated single-slot buffer for high-rate 30Hz VOT tracking boxes (never accumulates stale lag!)
    private val latestVotFrame = AtomicReference<ByteArray?>(null)
    private val txInFlight = AtomicBoolean(false)
    private val txWatchdog = Runnable {
        txInFlight.set(false)
        drainTxQueue()
    }

    private val rxBuf = ByteArray(4096)
    private var rxLen = 0
    private var keepaliveTick = 0
    private var enablingSvcChg = false
    private var prev0457Byte5 = 0

    // Auto-reconnect state (bounded backoff on unexpected drops; cancelled on manual disconnect/scan)
    @Volatile var autoReconnectEnabled: Boolean = true
    @Volatile private var manualDisconnect = false
    private var reconnectAttempt = 0
    private var reconnectTargetAddr = ""
    private var reconnectTargetName = ""
    private val reconnectDelaysMs = longArrayOf(1500L, 3000L, 5000L, 8000L, 10000L, 10000L)
    private val autoReconnectTask = Runnable {
        if (!autoReconnectEnabled || manualDisconnect || isReady) return@Runnable
        val addr = reconnectTargetAddr
        if (addr.isBlank()) return@Runnable
        val adp = adapter ?: return@Runnable
        if (!adp.isEnabled) {
            updateState("蓝牙未开启，暂停自动重连", false, 23)
            return@Runnable
        }
        val dev = runCatching { adp.getRemoteDevice(addr) }.getOrNull() ?: return@Runnable
        connectInternal(dev, reconnectTargetName.ifEmpty { "Osmo Mobile" }, isAutoRetry = true)
    }

    // Real hardware calibration state machine (driven by 0x04/0x08 ACK + 0x04/0x05 flags & attitude settling)
    @Volatile private var calibActive = false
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
            if (!isReady) return
            sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_BLE_MOD, BleDuml.CMD_PUSH, 0x00, 0x00, byteArrayOf(0x02, 0x00))
            // Poll SpinShot param (0x22) at 2 Hz while in mode 1 so FPV <-> SpinShot updates instantaneously
            if (workMode == 1) {
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x10, byteArrayOf(0x22))
            }
            keepaliveTick++
            if (keepaliveTick % 2 == 0) {
                val camInfo = BleDuml.buildCameraInfoPayload(41, 73, 1.0f, 4)
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_PUSH, 0xEE, 0x02, camInfo)
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_BLE_MOD, BleDuml.CMD_PUSH, 0xEE, 0x02, camInfo)
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x50, byteArrayOf(0x01, 0x04, 0x05))
            }
            ioHandler.postDelayed(this, 500)
        }
    }

    fun addListener(l: Listener) {
        if (!listeners.contains(l)) listeners.add(l)
        l.onStateChanged(currentState, isReady, currentMtu)
        if (hasAttitude) l.onAttitude(yaw, pitch, roll, workMode)
        if (batteryPercent >= 0) l.onBattery(batteryPercent, batteryVoltageMv, batteryTempC)
        if (isReady) {
            l.onGimbalParamsSynced(
                followSpeedLevel, joystickSpeedLevel, joystickDirMode,
                joystickInvertH, joystickInvertV, spinShotEnabled, pitchLocked, firmwareVersion
            )
        }
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    fun setAutoReconnect(enabled: Boolean) {
        autoReconnectEnabled = enabled
        if (!enabled) {
            ioHandler.removeCallbacks(autoReconnectTask)
            reconnectAttempt = 0
        }
    }

    fun startScan() {
        val adp = adapter ?: return
        if (!adp.isEnabled) return
        ioHandler.removeCallbacks(autoReconnectTask)
        stopScan()
        seenDevices.clear()
        scanner = adp.bluetoothLeScanner ?: return
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanning = true
        scanner?.startScan(null, settings, scanCallback)
        ioHandler.postDelayed({ stopScan() }, 12_000)
    }

    fun stopScan() {
        if (scanning) {
            runCatching { scanner?.stopScan(scanCallback) }
        }
        scanning = false
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val addr = dev.address
            var name = dev.name ?: ""
            var hasFff0 = false
            result.scanRecord?.let { rec ->
                if (name.isEmpty() && rec.deviceName != null) name = rec.deviceName!!
                if (rec.serviceUuids?.any { it.uuid == UUID_SERVICE_MAIN } == true) hasFff0 = true
            }
            if (!seenDevices.containsKey(addr)) {
                seenDevices[addr] = dev
                if (hasFff0 || name.isNotEmpty()) {
                    val disp = name.ifEmpty { "(无名)" }
                    listeners.forEach { it.onScanDevice(dev, disp, result.rssi, hasFff0) }
                }
            }
        }
    }

    fun connect(device: BluetoothDevice, fallbackName: String? = null) {
        manualDisconnect = false
        reconnectAttempt = 0
        ioHandler.removeCallbacks(autoReconnectTask)
        connectInternal(device, fallbackName, isAutoRetry = false)
    }

    private fun connectInternal(device: BluetoothDevice, fallbackName: String?, isAutoRetry: Boolean) {
        stopScan()
        closeGattSilent()
        rxLen = 0
        txQueue.clear()
        latestVotFrame.set(null)
        txInFlight.set(false)
        deviceName = device.name?.takeIf { it.isNotBlank() } ?: fallbackName ?: "Osmo Mobile"
        deviceAddress = device.address
        reconnectTargetAddr = deviceAddress
        reconnectTargetName = deviceName
        val label = if (isAutoRetry) {
            "正在自动重连 $deviceName ($reconnectAttempt/${reconnectDelaysMs.size})"
        } else {
            "正在连接 $deviceName"
        }
        updateState(label, false, 23)
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(ctx, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(ctx, false, gattCallback)
        }
    }

    fun connectByAddress(address: String, fallbackName: String? = null): Boolean {
        val adp = adapter ?: return false
        if (!adp.isEnabled || address.isBlank()) return false
        val dev = runCatching { adp.getRemoteDevice(address) }.getOrNull() ?: return false
        connect(dev, fallbackName)
        return true
    }

    private fun closeGattSilent() {
        isReady = false
        ioHandler.removeCallbacks(keepaliveTask)
        ioHandler.removeCallbacks(txWatchdog)
        txQueue.clear()
        latestVotFrame.set(null)
        txInFlight.set(false)
        val oldGatt = gatt
        gatt = null
        charWrite = null
        charNotify = null
        charSvcChg = null
        runCatching {
            oldGatt?.disconnect()
            oldGatt?.close()
        }
    }

    fun disconnect() {
        manualDisconnect = true
        reconnectAttempt = 0
        ioHandler.removeCallbacks(autoReconnectTask)
        closeGattSilent()
        updateState("未连接", false, 23)
    }

    private fun cleanupGattOnDrop(g: BluetoothGatt, reason: String) {
        ioHandler.removeCallbacks(keepaliveTask)
        ioHandler.removeCallbacks(txWatchdog)
        txQueue.clear()
        latestVotFrame.set(null)
        txInFlight.set(false)
        if (gatt === g) {
            gatt = null
            charWrite = null
            charNotify = null
            charSvcChg = null
        }
        runCatching { g.close() }
        if (calibActive) {
            calibActive = false
            notifyCalibration(false, 0, "云台连接已断开，校准中断", finished = true, success = false)
        }
        if (autoReconnectEnabled && !manualDisconnect && reconnectTargetAddr.isNotBlank() &&
            reconnectAttempt < reconnectDelaysMs.size
        ) {
            val delayMs = reconnectDelaysMs[reconnectAttempt]
            reconnectAttempt++
            updateState("$reason，${delayMs / 1000}s 后自动重连 ($reconnectAttempt/${reconnectDelaysMs.size})", false, 23)
            ioHandler.removeCallbacks(autoReconnectTask)
            ioHandler.postDelayed(autoReconnectTask, delayMs)
        } else {
            updateState(reason, false, 23)
        }
    }

    private fun notifyCalibration(
        active: Boolean, progress: Int, statusText: String, finished: Boolean, success: Boolean
    ) {
        listeners.forEach { it.onCalibrationUpdate(active, progress, statusText, finished, success) }
    }

    private fun updateState(st: String, rdy: Boolean, mtu: Int) {
        currentState = st
        isReady = rdy
        currentMtu = mtu
        listeners.forEach { it.onStateChanged(st, rdy, mtu) }
    }

    private fun refreshGattCache(g: BluetoothGatt) {
        runCatching { g.javaClass.getMethod("refresh").invoke(g) }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) {
                runCatching { g.close() }
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                cleanupGattOnDrop(g, "连接异常($status)")
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                updateState("已连接，协商MTU...", false, 23)
                refreshGattCache(g)
                runCatching { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                if (!g.requestMtu(517)) g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                cleanupGattOnDrop(g, "已断开")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g !== gatt) return
            updateState("MTU=$mtu 发现服务...", false, mtu)
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt || status != BluetoothGatt.GATT_SUCCESS) return
            val svc = g.getService(UUID_SERVICE_MAIN)
            if (svc == null) {
                updateState("非兼容云台设备(无FFF0)", false, currentMtu)
                return
            }
            charWrite = svc.getCharacteristic(UUID_CHAR_WRITE)
            charNotify = svc.getCharacteristic(UUID_CHAR_NOTIFY)
            if (charWrite == null || charNotify == null) {
                updateState("缺少 FFF5/FFF4", false, currentMtu)
                return
            }
            charSvcChg = g.getService(UUID_SERVICE_GATT)?.getCharacteristic(UUID_CHAR_SVC_CHG)
            if (charSvcChg?.getDescriptor(UUID_CCCD) != null) {
                enablingSvcChg = true
                enableNotify(g, charSvcChg!!)
            } else {
                enablingSvcChg = false
                enableNotify(g, charNotify!!)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (enablingSvcChg) {
                enablingSvcChg = false
                charNotify?.let { enableNotify(g, it) }
                return
            }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                reconnectAttempt = 0
                ioHandler.removeCallbacks(autoReconnectTask)
                updateState("已连接就绪 (MTU=$currentMtu)", true, currentMtu)
                keepaliveTick = 0
                ioHandler.removeCallbacks(keepaliveTask)
                ioHandler.postDelayed(keepaliveTask, 200)
                requestInitialSync()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            ioHandler.removeCallbacks(txWatchdog)
            txInFlight.set(false)
            drainTxQueue()
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                ch.value?.let { onNotifyBytes(it) }
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            onNotifyBytes(value)
        }
    }

    private fun enableNotify(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(UUID_CCCD) ?: return
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, value)
        } else {
            @Suppress("DEPRECATION")
            cccd.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
    }

    fun sendVotBox(valid: Boolean, cx: Float, cy: Float, w: Float, h: Float) {
        if (!isReady || gatt == null || charWrite == null) return
        val tsUs = System.currentTimeMillis() * 1000L
        val pay = BleDuml.buildVotPayload(tsUs, 720, 1280, valid, cx, cy, w, h)
        if (valid) {
            // Latest-only conflated slot: guarantees zero queued stale tracking coordinates!
            val seq = seqGen.getAndIncrement() and 0xFFFF
            val raw = BleDuml.Frame(
                BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, seq, BleDuml.CMD_REQ, 0x23, 0x09, pay
            ).encode()
            latestVotFrame.set(raw)
            ioHandler.post { drainTxQueue() }
        } else {
            // Stop/invalid signals clear any pending valid box and enqueue reliably
            latestVotFrame.set(null)
            sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x23, 0x09, pay)
        }
    }

    /**
     * Recenter gimbal WITHOUT changing its current work mode:
     * 0x04/0x4C payload: byte[0] = current workMode (from 0x04/0x05), byte[1] = 0x01 (enable return center).
     */
    fun sendReturnCenter() {
        if (!isReady) return
        sendFrame(
            BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ,
            0x04, 0x4C, byteArrayOf(workMode.toByte(), 0x01)
        )
    }

    /**
     * Read back real gimbal settings & firmware version right after BLE link becomes ready.
     */
    fun requestInitialSync() {
        if (!isReady) return
        ioHandler.postDelayed({
            if (!isReady) return@postDelayed
            // Firmware version (0x00/0x4F)
            sendFrame(
                BleDuml.ADDR_APP, BleDuml.ADDR_BLE_MOD, BleDuml.CMD_REQ,
                0x00, 0x4F, byteArrayOf(0x04, 0x00, 0x00, 0x00, 0x00, -1, -1, -1, -1)
            )
            // Read follow speed (0x82), joystick speed (0x43), SpinShot (0x22)
            sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x10, byteArrayOf(0x82.toByte()))
            sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x10, byteArrayOf(0x43.toByte()))
            sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x10, byteArrayOf(0x22.toByte()))
            // Batch read joystick direction (0x01), vertical invert (0x02), horizontal invert (0x03)
            sendFrame(
                BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ,
                0x04, 0x50, byteArrayOf(0x01, 0x01, 0x02, 0x03, 0x04, 0x05)
            )
        }, 350L)
    }

    /**
     * Switch gimbal work mode (100% verified from HCI bytes):
     *   0 = 俯仰锁定 (workMode=2 + 04/50 id=0x04 -> 0)
     *   1 = FPV     (workMode=1 + 04/0F 0x22 -> 0x00)
     *   2 = 云台跟随 (workMode=2 + 04/50 id=0x04 -> 1)
     *   3 = 旋转拍摄 (workMode=1 + 04/0F 0x22 -> 0x28)
     */
    fun setWorkMode(mode: Int) {
        if (!isReady) return
        when (mode) {
            0 -> {
                spinShotEnabled = false
                pitchLocked = true
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x0F, byteArrayOf(0x22, 0x01, 0x00))
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x4C, byteArrayOf(0x02, 0x00))
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x50, byteArrayOf(0x00, 0x04, 0x01, 0x01))
            }
            1 -> {
                spinShotEnabled = false
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x0F, byteArrayOf(0x22, 0x01, 0x00))
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x4C, byteArrayOf(0x01, 0x00))
            }
            3 -> {
                spinShotEnabled = true
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x4C, byteArrayOf(0x01, 0x00))
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x0F, byteArrayOf(0x22, 0x01, 0x28))
            }
            else -> {
                spinShotEnabled = false
                pitchLocked = false
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x0F, byteArrayOf(0x22, 0x01, 0x00))
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x4C, byteArrayOf(0x02, 0x00))
                sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x50, byteArrayOf(0x00, 0x04, 0x01, 0x00))
            }
        }
        notifyParamsSynced()
    }

    /**
     * Horizontal roll fine-tuning via 0x04/0x07 (verified in HCI log):
     *   delta0p1Deg = -1 (0xFF 0x00) -> -0.1 deg left; +1 (0x01 0x00) -> +0.1 deg right.
     */
    fun fineTuneRoll(delta0p1Deg: Int) {
        if (!isReady) return
        val b = delta0p1Deg.coerceIn(-10, 10).toByte()
        sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x07, byteArrayOf(b, 0x00))
    }

    /**
     * Set joystick axis inversion via 0x04/0x50 (verified in HCI log):
     *   id 0x03 = horizontal invert, id 0x02 = vertical invert.
     */
    fun setJoystickInvert(invertH: Boolean, invertV: Boolean) {
        if (!isReady) return
        joystickInvertH = invertH
        joystickInvertV = invertV
        sendFrame(
            BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ,
            0x04, 0x50, byteArrayOf(0x00, 0x03, 0x01, if (invertH) 0x01 else 0x00)
        )
        sendFrame(
            BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ,
            0x04, 0x50, byteArrayOf(0x00, 0x02, 0x01, if (invertV) 0x01 else 0x00)
        )
    }

    /**
     * Set joystick control direction via 0x04/0x50 id=0x01 (verified in HCI log):
     *   0 = 水平/竖直, 1 = 自由.
     */
    fun setJoystickControlDirection(mode: Int) {
        if (!isReady) return
        val m = mode.coerceIn(0, 1)
        joystickDirMode = m
        sendFrame(
            BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ,
            0x04, 0x50, byteArrayOf(0x00, 0x01, 0x01, m.toByte())
        )
    }

    /**
     * Trigger gimbal auto-calibration via 0x04/0x08 and track real hardware ACK + 0x04/0x05 telemetry.
     */
    fun startAutoCalibration() {
        if (!isReady) return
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
            BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ,
            0x04, 0x08, ByteArray(0)
        )
    }

    /**
     * Turn gimbal motors on/off (sleep/wake) via 0x04/0x0D.
     */
    fun setMotorPower(enabled: Boolean) {
        if (!isReady) return
        sendFrame(
            BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ,
            0x04, 0x0D, byteArrayOf(if (enabled) 0x01 else 0x00)
        )
    }

    /**
     * Set gimbal follow speed via 0x04/0x0F (param 0x82):
     *   0 = Slow (0x01), 1 = Medium (0x02), 2 = Fast (0x03)
     */
    fun setFollowSpeed(levelIndex: Int) {
        if (!isReady) return
        val v = (levelIndex.coerceIn(0, 2) + 1).toByte()
        sendFrame(
            BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ,
            0x04, 0x0F, byteArrayOf(0x82.toByte(), 0x01, v)
        )
    }

    /**
     * Set gimbal joystick speed via 0x04/0x0F (param 0x43):
     *   0 = Slow (0x54=84), 1 = Medium (0xA8=168), 2 = Fast (0xFC=252)
     */
    fun setJoystickSpeed(levelIndex: Int) {
        if (!isReady) return
        val v = when (levelIndex.coerceIn(0, 2)) {
            0 -> 0x54.toByte()
            1 -> 0xA8.toByte()
            else -> 0xFC.toByte()
        }
        sendFrame(
            BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ,
            0x04, 0x0F, byteArrayOf(0x43.toByte(), 0x01, v)
        )
    }

    fun sendFrame(sender: Int, receiver: Int, cmdType: Int, cmdSet: Int, cmdId: Int, payload: ByteArray) {
        if (!isReady || gatt == null || charWrite == null) return
        val seq = seqGen.getAndIncrement() and 0xFFFF
        val raw = BleDuml.Frame(sender, receiver, seq, cmdType, cmdSet, cmdId, payload).encode()
        if (txQueue.size > 64) txQueue.poll()
        txQueue.offer(raw)
        ioHandler.post { drainTxQueue() }
    }

    private fun drainTxQueue() {
        val g = gatt ?: return
        val ch = charWrite ?: return
        if (!isReady) return
        if (!txInFlight.compareAndSet(false, true)) return
        // Control/stop frames take priority; otherwise pop the single latest VOT tracking box
        val raw = txQueue.poll() ?: latestVotFrame.getAndSet(null)
        if (raw == null) {
            txInFlight.set(false)
            return
        }
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, raw, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) ==
                BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            @Suppress("DEPRECATION")
            ch.value = raw
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
        if (ok) {
            ioHandler.postDelayed(txWatchdog, 50)
        } else {
            txInFlight.set(false)
            ioHandler.postDelayed({ drainTxQueue() }, 10)
        }
    }

    private fun onNotifyBytes(chunk: ByteArray) {
        ioHandler.post {
            if (rxLen + chunk.size > rxBuf.size) rxLen = 0
            System.arraycopy(chunk, 0, rxBuf, rxLen, chunk.size)
            rxLen += chunk.size
            parseRxBuffer()
        }
    }

    private fun parseRxBuffer() {
        var i = 0
        while (i + 4 <= rxLen) {
            if ((rxBuf[i].toInt() and 0xFF) != BleDuml.MAGIC) { i++; continue }
            val ln = rxBuf[i + 1].toInt() and 0xFF
            if (ln < BleDuml.HEADER_LEN + 2) { i++; continue }
            if (BleDuml.crc8(rxBuf, i, 3) != (rxBuf[i + 3].toInt() and 0xFF)) { i++; continue }
            if (i + ln > rxLen) break
            val c16 = (rxBuf[i + ln - 2].toInt() and 0xFF) or ((rxBuf[i + ln - 1].toInt() and 0xFF) shl 8)
            if (BleDuml.crc16(rxBuf, i, ln - 2) != c16) { i++; continue }

            val cmdType = rxBuf[i + 8].toInt() and 0xFF
            val cmdSet = rxBuf[i + 9].toInt() and 0xFF
            val cmdId = rxBuf[i + 10].toInt() and 0xFF
            val payStart = i + BleDuml.HEADER_LEN
            val payLen = ln - BleDuml.HEADER_LEN - 2
            if (cmdSet == 0x04 && cmdId == 0x08 && (cmdType and 0x80) != 0 && calibActive) {
                val errCode = if (payLen > 0) (rxBuf[payStart].toInt() and 0xFF) else 0
                if (errCode == 0) {
                    calibAckReceived = true
                    calibLastProg = maxOf(calibLastProg, 8)
                    notifyCalibration(true, calibLastProg, "云台已接受指令，正在自动校准...", finished = false, success = false)
                } else {
                    calibActive = false
                    notifyCalibration(
                        false, 0,
                        "云台拒绝校准 (错误码 0x${errCode.toString(16).uppercase()})",
                        finished = true, success = false
                    )
                }
            } else if (cmdSet == 0x02 && cmdId == 0x7C && payLen >= 1) {
                // Physical shoot button single-press (0x01 = shutter/record)
                val b0 = rxBuf[payStart].toInt() and 0xFF
                if (b0 == 0x01) {
                    listeners.forEach { it.onHardwareButton(0x01) }
                }
            } else if (cmdSet == 0x04 && cmdId == 0x57 && payLen >= 6) {
                // Verified from live capture: 04/57 byte[5] bit 5 (0x20) = Switch button single-press
                val b5 = rxBuf[payStart + 5].toInt() and 0xFF
                if ((b5 and 0x20) != 0 && (prev0457Byte5 and 0x20) == 0) {
                    listeners.forEach { it.onHardwareButton(0x10) }
                }
                prev0457Byte5 = b5
            } else if (cmdSet == 0x05 && cmdId == 0x06 && payLen >= 34) {
                // Battery telemetry (verified in HCI log): byte[0]=percent, u16[16..17]=mV, u16[32..33]=0.1K
                val pct = rxBuf[payStart].toInt() and 0xFF
                val mv = (rxBuf[payStart + 16].toInt() and 0xFF) or ((rxBuf[payStart + 17].toInt() and 0xFF) shl 8)
                val tempK10 = (rxBuf[payStart + 32].toInt() and 0xFF) or ((rxBuf[payStart + 33].toInt() and 0xFF) shl 8)
                if (pct in 0..100) {
                    batteryPercent = pct
                    batteryVoltageMv = mv
                    batteryTempC = if (tempK10 in 2200..3800) (tempK10 / 10f - 273.15f) else batteryTempC
                    listeners.forEach { it.onBattery(batteryPercent, batteryVoltageMv, batteryTempC) }
                }
            } else if (cmdSet == 0x00 && cmdId == 0x4F && (cmdType and 0x80) != 0 && payLen >= 13) {
                // Gimbal firmware version ASCII (offset 9..)
                val rawVer = String(rxBuf, payStart + 9, payLen - 9, Charsets.US_ASCII)
                    .trim { it <= ' ' || it == '\u0000' }
                if (rawVer.length >= 5 && rawVer.all { it.isDigit() || it == '.' }) {
                    firmwareVersion = rawVer
                    notifyParamsSynced()
                }
            } else if (cmdSet == 0x04 && cmdId == 0x10 && (cmdType and 0x80) != 0 && payLen >= 4 && rxBuf[payStart].toInt() == 0) {
                val pid = rxBuf[payStart + 1].toInt() and 0xFF
                val v = rxBuf[payStart + 3].toInt() and 0xFF
                var changed = false
                when (pid) {
                    0x82 -> if (v in 1..3) { followSpeedLevel = v - 1; changed = true }
                    0x43 -> {
                        joystickSpeedLevel = when {
                            v <= 0x6E -> 0
                            v <= 0xD2 -> 1
                            else -> 2
                        }
                        changed = true
                    }
                    0x22 -> {
                        val isSpin = (workMode == 1 && v == 0x28)
                        if (spinShotEnabled != isSpin) {
                            spinShotEnabled = isSpin
                            changed = true
                        }
                    }
                }
                if (changed) notifyParamsSynced()
            } else if (cmdSet == 0x04 && cmdId == 0x50 && payLen >= 5 &&
                rxBuf[payStart].toInt() == 0 && rxBuf[payStart + 1].toInt() == 1
            ) {
                // RX 04/50 format: [err=0x00, op=0x01, (id, len, val)...] — TLVs start at offset +2!
                var p = payStart + 2
                val pEnd = payStart + payLen
                var changed = false
                while (p + 2 < pEnd) {
                    val id = rxBuf[p].toInt() and 0xFF
                    val tLen = rxBuf[p + 1].toInt() and 0xFF
                    if (tLen <= 0 || p + 2 + tLen > pEnd) break
                    val v = rxBuf[p + 2].toInt() and 0xFF
                    when (id) {
                        0x01 -> { joystickDirMode = v.coerceIn(0, 1); changed = true }
                        0x02 -> { joystickInvertV = (v != 0); changed = true }
                        0x03 -> { joystickInvertH = (v != 0); changed = true }
                        0x04 -> {
                            // id=0x04 (IsPitchLocked): 1 = 俯仰锁定, 0 = 云台跟随
                            val pl = (v != 0)
                            if (pitchLocked != pl) {
                                pitchLocked = pl
                                changed = true
                            }
                        }
                    }
                    p += 2 + tLen
                }
                if (changed) notifyParamsSynced()
            } else if (cmdSet == 0x04 && cmdId == 0x05) {
                val payload = rxBuf.copyOfRange(payStart, payStart + payLen)
                BleDuml.decodeAttitude0405(payload)?.let { att ->
                    yaw = att.yaw
                    pitch = att.pitch
                    roll = att.roll
                    val modeChanged = (workMode != att.workMode)
                    workMode = att.workMode
                    if (workMode != 1 && spinShotEnabled) {
                        spinShotEnabled = false
                        notifyParamsSynced()
                    } else if (modeChanged && workMode == 1) {
                        // Entering mode 1 via physical M-button: immediately check if SpinShot (0x22) is active
                        sendFrame(BleDuml.ADDR_APP, BleDuml.ADDR_GIMBAL, BleDuml.CMD_REQ, 0x04, 0x10, byteArrayOf(0x22))
                    }
                    hasAttitude = true
                    listeners.forEach { it.onAttitude(yaw, pitch, roll, workMode) }
                    if (calibActive) {
                        processCalibrationTelemetry(att)
                    }
                }
            }
            i += ln
        }
        if (i > 0) {
            val rem = rxLen - i
            if (rem > 0) System.arraycopy(rxBuf, i, rxBuf, 0, rem)
            rxLen = rem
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
                if (att.calibSuccess) "云台自动校准完成" else "云台自动校准已结束",
                finished = true, success = true
            )
            return
        }

        // 2. Fallback: track physical sweep -> settle completion from real 0x04/0x05 attitude
        if (delta > 1.2f) {
            calibSawMotion = true
            calibStillSinceMs = 0L
            val est = (15 + (elapsed / 160L).toInt()).coerceIn(calibLastProg, 86)
            calibLastProg = est
            notifyCalibration(true, calibLastProg, "云台正在自动扫轴校准...", finished = false, success = false)
        } else if (calibSawMotion && elapsed >= 3500L) {
            if (delta < 0.35f) {
                if (calibStillSinceMs == 0L) calibStillSinceMs = now
                val stillMs = now - calibStillSinceMs
                val est = (86 + (stillMs * 14 / 1800).toInt()).coerceIn(calibLastProg, 99)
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
            val est = (10 + (elapsed / 220L).toInt()).coerceIn(calibLastProg, 80)
            calibLastProg = est
            notifyCalibration(true, calibLastProg, "云台校准进行中...", finished = false, success = false)
        }
    }
}
