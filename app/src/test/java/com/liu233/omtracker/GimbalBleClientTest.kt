@file:Suppress("DEPRECATION")

package com.liu233.omtracker

import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.util.Log
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Run the real client against a simulated GATT peripheral, advancing only the timers under test. */
class GimbalBleClientTest {
    private val logs = mockStatic(Log::class.java)
    private val context = mock(Context::class.java)
    private val prefs = mock(SharedPreferences::class.java)
    private val adapter = mock(BluetoothAdapter::class.java)
    private val handler = mock(Handler::class.java)
    private val device = mock(BluetoothDevice::class.java)
    private val service = mock(BluetoothGattService::class.java)
    private val write = mock(BluetoothGattCharacteristic::class.java)
    private val notify = mock(BluetoothGattCharacteristic::class.java)
    private val cccd = mock(BluetoothGattDescriptor::class.java)
    private val target = GimbalTarget("AA:BB:CC:00:00:01", GimbalModel.OM7, "A12345")
    private val profile = GimbalProfile(target.model)
    private val timers = mutableMapOf<Runnable, Long>()
    private val sent = mutableListOf<BleDuml.Frame>()
    private var nowNs = 1_000_000_000L
    private lateinit var ble: GimbalBleClient
    private lateinit var callback: BluetoothGattCallback
    private lateinit var gatt: BluetoothGatt

    @Before fun setup() {
        val editor = mock(SharedPreferences.Editor::class.java, RETURNS_SELF)
        `when`(context.getSharedPreferences(anyString(), anyInt())).thenReturn(prefs)
        `when`(prefs.edit()).thenReturn(editor)
        `when`(adapter.isEnabled).thenReturn(true)
        `when`(adapter.getRemoteDevice(anyString())).thenReturn(device)
        `when`(handler.post(any())).thenAnswer { it.getArgument<Runnable>(0).run(); true }
        `when`(handler.postDelayed(any(), anyLong())).thenAnswer {
            timers[it.getArgument(0)] = it.getArgument(1)
            true
        }
        doAnswer { timers.remove(it.getArgument<Runnable>(0)); null }.`when`(handler).removeCallbacks(any())
        `when`(device.connectGatt(eq(context), anyBoolean(), any(), anyInt(), anyInt(), eq(handler))).thenAnswer {
            callback = it.getArgument(2)
            gatt = mock(BluetoothGatt::class.java)
            `when`(gatt.requestMtu(517)).thenReturn(true)
            `when`(gatt.discoverServices()).thenReturn(true)
            `when`(gatt.getService(profile.service)).thenReturn(service)
            `when`(gatt.setCharacteristicNotification(notify, true)).thenReturn(true)
            `when`(gatt.writeDescriptor(cccd)).thenReturn(true)
            `when`(gatt.writeCharacteristic(write)).thenReturn(true)
            gatt
        }
        `when`(service.getCharacteristic(profile.write)).thenReturn(write)
        `when`(service.getCharacteristic(profile.notify)).thenReturn(notify)
        `when`(write.properties).thenReturn(BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)
        `when`(notify.properties).thenReturn(BluetoothGattCharacteristic.PROPERTY_NOTIFY)
        `when`(notify.getDescriptor(bluetoothUuid("2902"))).thenReturn(cccd)
        `when`(cccd.uuid).thenReturn(bluetoothUuid("2902"))
        `when`(cccd.characteristic).thenReturn(notify)
        doAnswer { call ->
            BleDuml.Decoder().accept(call.getArgument(0)) { sent.add(it) }
            true
        }.`when`(write).setValue(any(ByteArray::class.java))
        ble = GimbalBleClient(context, handler, adapter) { nowNs }
        ble.setInBackground(false)
    }

    @After fun finish() = logs.close()

    private fun advance(delay: Long) {
        val task = timers.entries.single { it.value == delay }.key
        timers.remove(task)
        task.run()
    }

    private fun subscribe(mtu: Int = 247, model: GimbalModel = target.model) {
        ble.connect(target.copy(model = model))
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        callback.onMtuChanged(gatt, mtu, 0)
        callback.onServicesDiscovered(gatt, 0)
        callback.onDescriptorWrite(gatt, cccd, 0)
        assertEquals(ConnectionPhase.VERIFYING, ble.state.phase)
        repeat(4) { callback.onCharacteristicWrite(gatt, write, 0) }
        assertEquals(listOf(0, 2, 2, 0x50), sent.map { it.cmdId })
        sent.clear()
    }

    private fun attitude(mode: Int = 1, roll: Double = 0.0, calibrating: Boolean = false): ByteArray {
        val half = Math.toRadians(roll / 2)
        return BleDuml.Frame(4, 2, 1, 0, 4, 5, ByteBuffer.allocate(49)
            .order(ByteOrder.LITTLE_ENDIAN).put(6, (mode shl 6).toByte())
            .put(7, if (calibrating) 0x10.toByte() else 0.toByte())
            .putFloat(24, kotlin.math.cos(half).toFloat())
            .putFloat(28, kotlin.math.sin(half).toFloat()).array()).encode()
    }

    private fun receive(bytes: ByteArray, from: BluetoothGatt = gatt) {
        callback.onCharacteristicChanged(from, notify, bytes)
    }

    @Test fun verifiesBeforeEnablingCommandsAndSavingTarget() {
        subscribe()
        ble.sendReturnCenter()
        receive(attitude().also { it[15] = 0x33 })
        assertFalse(ble.isReady)
        assertTrue(sent.isEmpty())
        verify(prefs, never()).edit()
        val frame = attitude()
        receive(frame.copyOf(10))
        receive(frame.copyOfRange(10, frame.size))
        assertTrue(ble.state.canTrack)
        assertTrue(ble.isReady)
        assertFalse(timers.containsValue(5000L))
        assertFalse(timers.containsValue(15000L))
        verify(prefs.edit()).putString("last_dev_addr", target.address)
        ble.sendReturnCenter()
        ble.setWorkMode(2)
        ble.setFollowSpeed(1)
        ble.setJoystickSpeed(2)
        ble.setMotorPower(false)
        ble.setMotorPower(true)
        ble.startAutoCalibration()
        repeat(9) { callback.onCharacteristicWrite(gatt, write, 0) }
        assertEquals(listOf(0x4c, 15, 0x4c, 0x50, 15, 15, 13, 13, 8), sent.map { it.cmdId })
        assertTrue(sent.all { it.sender == 2 && it.receiver == 4 && it.cmdSet == 4 && it.cmdType == 0x40 })
        assertArrayEquals(byteArrayOf(1, 1), sent[0].payload)
        assertArrayEquals(byteArrayOf(0x22, 1, 0), sent[1].payload)
        assertArrayEquals(byteArrayOf(2, 0), sent[2].payload)
        assertArrayEquals(byteArrayOf(0, 4, 1, 0), sent[3].payload)
        assertArrayEquals(byteArrayOf(-126, 1, 2), sent[4].payload)
        assertArrayEquals(byteArrayOf(67, 1, -4), sent[5].payload)
        assertArrayEquals(byteArrayOf(0), sent[6].payload)
        assertArrayEquals(byteArrayOf(1), sent[7].payload)
        assertTrue(sent[8].payload.isEmpty())
    }

    @Test fun queriesSettingsOnlyAfterVerificationAndCancelsSyncOnDisconnect() {
        subscribe()
        assertFalse(timers.containsValue(350L))
        receive(attitude())
        advance(350)
        repeat(5) { callback.onCharacteristicWrite(gatt, write, 0) }
        assertEquals(listOf(0x4f, 0x10, 0x10, 0x10, 0x50), sent.map { it.cmdId })
        assertEquals(BleDuml.ADDR_BLE_MOD, sent.first().receiver)
        assertEquals(listOf(0x82, 0x43, 0x22), sent.subList(1, 4).map { it.payload.single().toInt() and 255 })
        assertArrayEquals(byteArrayOf(1, 1, 2, 3, 4, 5), sent.last().payload)
        advance(500)
        assertEquals(0, sent.last().cmdId)
        callback.onCharacteristicWrite(gatt, write, 0)
        assertEquals(0x10, sent.last().cmdId)
        assertArrayEquals(byteArrayOf(0x22), sent.last().payload)
        ble.disconnect()
        sent.clear()
        subscribe()
        receive(attitude())
        ble.disconnect()
        assertTrue(timers.isEmpty())
    }

    @Test fun firmwareBatteryAndModeStateAreBoundToOneVerifiedPeripheral() {
        subscribe()
        val battery = BleDuml.Frame(5, 2, 2, 0, 5, 6, ByteBuffer.allocate(34).order(ByteOrder.LITTLE_ENDIAN)
            .put(0, 82).putShort(16, 3870).putShort(32, 2981).array()).encode()
        val firmware = BleDuml.Frame(39, 2, 3, 0x80, 0, 0x4f, ByteArray(9) + "01.02.03".toByteArray()).encode()
        receive(battery + firmware)
        assertEquals(-1, ble.batteryPercent)
        assertEquals("", ble.firmwareVersion)
        receive(attitude())
        receive(battery + firmware)
        assertEquals(82, ble.batteryPercent)
        assertEquals(3870, ble.batteryVoltageMv)
        assertEquals(24.95f, ble.batteryTempC, .01f)
        assertEquals("01.02.03", ble.firmwareVersion)
        fun parameter(id: Int, value: Int) = receive(BleDuml.Frame(4, 2, 4, 0x80, 4, 0x10,
            byteArrayOf(0, id.toByte(), 1, value.toByte())).encode())
        parameter(0x82, 2)
        parameter(0x43, 0x54)
        parameter(0x22, 0x28)
        assertEquals(1, ble.followSpeedLevel)
        assertEquals(0, ble.joystickSpeedLevel)
        assertTrue(ble.spinShotEnabled)
        receive(attitude(2))
        assertFalse(ble.spinShotEnabled)
        receive(attitude(1))
        assertArrayEquals(byteArrayOf(0x22), sent.single().payload)
        ble.disconnect()
        assertEquals(-1, ble.batteryPercent)
        assertEquals("", ble.firmwareVersion)
    }

    @Test fun parameterReadbackAndPhysicalButtonsIgnoreTruncatedAndUnverifiedFrames() {
        val listener = mock(GimbalBleClient.Listener::class.java)
        ble.addListener(listener)
        subscribe()
        fun event(id: Int, vararg payload: Byte) =
            BleDuml.Frame(4, 2, 5, 0, 4, id, payload).encode()
        val shutter = BleDuml.Frame(4, 2, 6, 0, 2, 0x7c, byteArrayOf(1)).encode()
        val press = event(0x57, 0, 0, 0, 0, 0, 0x20)
        receive(shutter + press)
        verify(listener, never()).onHardwareButton(anyInt())
        receive(attitude())
        receive(event(0x50, 0, 1, 4, 12, 1) + event(0x57, 0x20))
        assertFalse(ble.pitchLocked)
        receive(event(0x50, 0, 1, 1, 1, 0, 2, 1, 1, 3, 1, 0, 4, 1, 1))
        assertTrue(ble.pitchLocked)
        assertEquals(0, ble.joystickDirMode)
        assertTrue(ble.joystickInvertV)
        assertFalse(ble.joystickInvertH)
        receive(shutter + press + press + event(0x57, 0, 0, 0, 0, 0, 0) + press)
        verify(listener).onHardwareButton(1)
        verify(listener, times(2)).onHardwareButton(0x10)
    }

    @Test fun serializesSpinShotFpvPitchLockAndJoystickControls() {
        subscribe()
        ble.setWorkMode(3)
        ble.fineTuneRoll(1)
        assertTrue(sent.isEmpty())
        receive(attitude())
        ble.setWorkMode(3)
        ble.setWorkMode(1)
        ble.setWorkMode(0)
        ble.setJoystickInvert(true, false)
        ble.setJoystickControlDirection(0)
        ble.fineTuneRoll(-1)
        assertEquals(1, sent.size)
        repeat(11) { callback.onCharacteristicWrite(gatt, write, 0) }
        assertEquals(listOf(0x4c, 15, 15, 0x4c, 15, 0x4c, 0x50, 0x50, 0x50, 0x50, 7), sent.map { it.cmdId })
        assertArrayEquals(byteArrayOf(1, 0), sent[0].payload)
        assertArrayEquals(byteArrayOf(0x22, 1, 0x28), sent[1].payload)
        assertArrayEquals(byteArrayOf(0x22, 1, 0), sent[2].payload)
        assertArrayEquals(byteArrayOf(0, 4, 1, 1), sent[6].payload)
        assertArrayEquals(byteArrayOf(0, 3, 1, 1), sent[7].payload)
        assertArrayEquals(byteArrayOf(0, 2, 1, 0), sent[8].payload)
        assertArrayEquals(byteArrayOf(0, 1, 1, 0), sent[9].payload)
        assertArrayEquals(byteArrayOf(-1, 0), sent[10].payload)
    }

    @Test fun totalAndVerificationTimeoutIgnoreLateCallbacks() {
        ble.connect(target)
        advance(15_000)
        val stale = gatt
        verify(stale).close()
        subscribe()
        receive(attitude(), stale)
        assertFalse(ble.isReady)
        advance(5000)
        verify(gatt).close()
        receive(attitude())
        assertFalse(ble.hasAttitude)
        assertTrue(timers.isEmpty())
    }

    @Test fun wrongWritePropertiesNeverStartVerificationOrSaveDevice() {
        `when`(write.properties).thenReturn(BluetoothGattCharacteristic.PROPERTY_READ)
        ble.connect(target)
        callback.onServicesDiscovered(gatt, 0)
        assertEquals(ConnectionPhase.DISCONNECTED, ble.state.phase)
        verify(gatt).close()
        verify(prefs, never()).edit()
        assertTrue(timers.isEmpty())
    }

    @Test fun rejectedWritesDoNotBlockTheQueueIndefinitely() {
        subscribe()
        receive(attitude())
        `when`(gatt.writeCharacteristic(write)).thenReturn(false)
        ble.sendReturnCenter()
        repeat(2) { advance(50) }
        assertEquals(ConnectionPhase.DISCONNECTED, ble.state.phase)
        assertFalse(ble.hasAttitude)
        assertTrue(timers.isEmpty())
        verify(gatt).close()
    }

    @Test fun radioOffCancelsTheConnectionAndScanState() {
        subscribe()
        receive(attitude())
        val listener = mock(GimbalBleClient.Listener::class.java)
        ble.addListener(listener)
        ble.onBluetoothOff()
        verify(listener).onScanChanged(ScanSnapshot(ScanState.BLUETOOTH_OFF))
        assertFalse(ble.isReady)
        assertTrue(timers.isEmpty())
    }

    @Test fun unexpectedDisconnectRetriesSavedTargetAndManualDisconnectCancels() {
        subscribe()
        receive(attitude())
        `when`(prefs.getString("last_dev_addr", "")).thenReturn(target.address)
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertEquals(ConnectionPhase.RETRY_WAIT, ble.state.phase)
        assertFalse(ble.hasAttitude)
        advance(1500)
        assertEquals(ConnectionPhase.CONNECTING, ble.state.phase)
        advance(15_000)
        assertTrue(timers.containsValue(3000L))
        ble.disconnect()
        assertTrue(timers.isEmpty())
        assertEquals(ConnectionPhase.DISCONNECTED, ble.state.phase)
    }

    @Test fun smallMtuKeepsControlsAndBlocksTracking() {
        subscribe(23)
        receive(attitude())
        ble.sendVotBox(true, .3f, .5f, .1f, .2f)
        ble.sendReturnCenter()
        assertFalse(ble.state.canTrack)
        assertEquals(0x4c, sent.single().cmdId)
        advance(350)
        repeat(5) { callback.onCharacteristicWrite(gatt, write, 0) }
        assertEquals(listOf(0x4c, 0x10, 0x10, 0x10, 0x50), sent.map { it.cmdId })
        assertTrue(sent.all { it.encode().size <= 20 })
    }

    private fun drainWrites() {
        while (timers.containsValue(50L)) callback.onCharacteristicWrite(gatt, write, 0)
    }

    @Test fun rotationUsesPhysicalRollStopsTrackingAndConfirmsOnlyAfterSettling() {
        val listener = mock(GimbalBleClient.Listener::class.java)
        ble.addListener(listener)
        subscribe()
        receive(attitude(2, -90.0))
        val original = ble.state
        ble.sendVotBox(true, .6f, .5f, .2f, .2f)
        ble.sendVotBox(true, .7f, .5f, .2f, .2f)
        ble.switchOrientation()
        ble.switchOrientation()
        ble.sendReturnCenter()
        ble.startAutoCalibration()
        ble.setWorkMode(1)
        ble.sendVotBox(true, .8f, .5f, .2f, .2f)
        drainWrites()
        assertEquals(listOf(9, 9, 0x44), sent.map { it.cmdId })
        assertEquals(0, sent[1].payload[14].toInt())
        val turn = sent.last()
        assertEquals(4, turn.receiver)
        assertEquals(4, turn.cmdSet)
        assertEquals(0x40, turn.cmdType)
        assertArrayEquals(byteArrayOf(-2, 1), turn.payload)
        receive(BleDuml.Frame(4, 2, turn.seq, 0x80, 4, 0x44, byteArrayOf(0)).encode())
        assertEquals(ShotOrientation.LANDSCAPE, ble.state.switchingTo)
        assertFalse(ble.state.canTrack)
        receive(attitude(2, -135.0))
        receive(attitude(2, -179.0))
        nowNs += 200_000_000L
        receive(attitude(2, -155.0)) // transient overshoot resets confirmation
        receive(attitude(2, 178.0))
        assertFalse(ble.state.canTrack)
        nowNs += 130_000_000L
        receive(attitude(2, -179.0))
        verify(listener).onOrientationResult("已切换为横拍")
        assertNull(ble.state.switchingTo)
        assertTrue(ble.state.canTrack)
        assertNotSame(original, ble.state)
        assertFalse(timers.containsValue(5000L))
        ble.switchOrientation()
        assertArrayEquals(byteArrayOf(-2, 3), sent.last().payload)
        receive(attitude(2, 90.0))
        nowNs += 1_000_000_000L
        receive(attitude(2, 90.0))
        verify(listener).onOrientationResult("已切换为竖拍")
        assertTrue(ble.state.canTrack)
        assertEquals(4, sent.size)
    }

    @Test fun rotationIgnoresStaleAckAndReportsRejectionOrTimeoutWithoutRetransmitting() {
        val listener = mock(GimbalBleClient.Listener::class.java)
        ble.addListener(listener)
        subscribe()
        receive(attitude(0, 0.0))
        ble.switchOrientation()
        drainWrites()
        val seq = sent.single().seq
        fun rejection(sequence: Int) = BleDuml.Frame(4, 2, sequence, 0x80, 4, 0x44, byteArrayOf(2)).encode()
        receive(rejection(seq - 1))
        assertEquals(ShotOrientation.PORTRAIT, ble.state.switchingTo)
        receive(rejection(seq))
        verify(listener).onOrientationResult("云台拒绝横竖切换（错误码 2）")
        assertNull(ble.state.switchingTo)
        ble.switchOrientation()
        receive(rejection(seq))
        advance(5000)
        verify(listener).onOrientationResult("横竖切换超时，未确认到位")
        assertTrue(ble.state.canTrack)
        assertEquals(2, sent.size)
        ble.switchOrientation()
        ble.disconnect()
        verify(listener).onOrientationResult("云台已断开，未确认横竖切换")
        assertNull(ble.state.switchingTo)
        assertTrue(timers.isEmpty())
    }

    @Test fun rejectsRotationWithUnknownDeviceOldPoseTiltSleepOrCalibration() {
        subscribe(model = GimbalModel.UNKNOWN)
        receive(attitude(0, -90.0))
        ble.switchOrientation()
        assertTrue(sent.isEmpty())
        subscribe()
        ble.switchOrientation()
        receive(attitude(0, -162.0))
        ble.switchOrientation()
        receive(attitude(2, -90.0, calibrating = true))
        ble.switchOrientation()
        receive(attitude(2, -90.0))
        nowNs += 3_000_000_000L
        ble.switchOrientation()
        receive(attitude(2, -90.0))
        ble.setMotorPower(false)
        ble.switchOrientation()
        ble.setMotorPower(true)
        ble.startAutoCalibration()
        ble.switchOrientation()
        drainWrites()
        assertEquals(listOf(13, 13, 8), sent.map { it.cmdId })
        assertNull(ble.state.switchingTo)
    }

    @Test fun cancelledOrDelayedRotationNeverEscapesTheWriteQueue() {
        subscribe()
        receive(attitude(2, -90.0))
        ble.sendReturnCenter()
        ble.switchOrientation()
        nowNs += 600_000_000L
        drainWrites()
        assertNull(ble.state.switchingTo)
        ble.sendReturnCenter()
        ble.switchOrientation()
        ble.setMotorPower(false)
        drainWrites()
        assertEquals(listOf(0x4c, 0x4c, 13), sent.map { it.cmdId })
        assertNull(ble.state.switchingTo)
        assertFalse(timers.containsValue(5000L))
    }

    @Test fun idleHeartbeatDoesNotWakeRecenterOrMoveTheGimbal() {
        subscribe()
        receive(attitude(2, -90.0))
        advance(350)
        drainWrites()
        sent.clear()
        repeat(120) {
            nowNs += 500_000_000L
            receive(attitude(2, -90.0))
            advance(500)
            drainWrites()
        }
        val heartbeats = sent.filter { it.cmdSet == 0 && it.cmdId == 0 }
        assertEquals(120, heartbeats.size)
        assertTrue(heartbeats.all { it.receiver == 0x27 && it.payload.contentEquals(byteArrayOf(2, 0)) })
        assertEquals(120, sent.count { it.cmdSet == 0xEE && it.cmdId == 2 })
        assertEquals(60, sent.count { it.cmdSet == 4 && it.cmdId == 0x50 && it.payload.first() == 1.toByte() })
        assertEquals(300, sent.size)
        assertTrue(ble.state.canTrack)
        ble.disconnect()
        assertTrue(timers.isEmpty())
    }

    @Test fun staleAttitudeStopsTrackingAndFreshAttitudeNeverReplaysOldCommands() {
        subscribe()
        receive(attitude(0))
        ble.sendVotBox(true, .6f, .5f, .2f, .2f)
        drainWrites()
        nowNs += 2_201_000_000L
        ble.sendVotBox(true, .65f, .5f, .2f, .2f)
        drainWrites()
        assertTrue(ble.isReady)
        assertFalse(ble.state.canTrack)
        receive(attitude(0))
        assertTrue(ble.state.canTrack)
        assertEquals(listOf(1, 0), sent.map { it.payload[14].toInt() })
        assertTrue(sent.all { it.cmdSet == 0x23 })
    }

    @Test fun lostTelemetryRebuildsVerifiedLinkEvenWhenWritesStillSucceed() {
        subscribe()
        receive(attitude(2))
        val stale = gatt
        val oldConnection = ble.state
        `when`(prefs.getString("last_dev_addr", "")).thenReturn(target.address)
        ble.sendVotBox(true, .6f, .5f, .2f, .2f)
        ble.sendVotBox(true, .65f, .5f, .2f, .2f)
        nowNs += 2_900_000_000L
        advance(500)
        drainWrites()
        assertTrue(ble.isReady)
        assertFalse(ble.state.canTrack)
        assertEquals(listOf(1, 0), sent.filter { it.cmdSet == 0x23 }.map { it.payload[14].toInt() })
        nowNs += 500_000_000L
        advance(500)
        assertEquals(ConnectionPhase.RETRY_WAIT, ble.state.phase)
        assertEquals(listOf(1500L), timers.values.toList())
        verify(gatt).close()
        sent.clear()
        advance(1500)
        assertEquals(ConnectionPhase.CONNECTING, ble.state.phase)
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        callback.onMtuChanged(gatt, 247, 0)
        callback.onServicesDiscovered(gatt, 0)
        callback.onDescriptorWrite(gatt, cccd, 0)
        receive(attitude(0), stale)
        assertFalse(ble.isReady)
        receive(attitude(2))
        drainWrites()
        advance(350)
        drainWrites()
        assertNotSame(oldConnection, ble.state)
        assertTrue(ble.state.canTrack)
        assertFalse(sent.any { it.cmdSet == 0x23 || it.cmdSet == 4 && it.cmdId in listOf(8, 13, 0x4c) })
        callback.onConnectionStateChange(gatt, 8, BluetoothProfile.STATE_DISCONNECTED)
        assertEquals(listOf(1500L), timers.values.toList())
    }

    @Test fun idleOneHertzMobile7ToleratesOneMissedPoseAndSchedulingJitter() {
        subscribe()
        receive(attitude(2, -89.998))
        val initial = ble.state
        repeat(24) { tick ->
            nowNs += 510_000_000L
            advance(500)
            drainWrites()
            assertSame(initial, ble.state)
            if (tick % 2 == 1 && tick != 7) receive(attitude(2, -90.01))
        }
        assertSame(initial, ble.state)
        assertTrue(ble.state.canTrack)
    }

    @Test fun droopingMobile7StopsOnceAndKeepsItsLinkThroughRollChanges() {
        subscribe()
        receive(attitude(0, 179.8))
        ble.sendVotBox(true, .6f, .5f, .2f, .2f)
        drainWrites()
        receive(attitude(0, -162.09))
        assertTrue(ble.isReady)
        assertFalse(ble.state.canTrack)
        drainWrites()
        receive(attitude(0, -168.0))
        assertFalse(ble.state.canTrack)
        ble.sendVotBox(true, .7f, .5f, .2f, .2f)
        receive(attitude(2, -171.0))
        assertTrue(ble.state.canTrack)
        assertEquals(listOf(1, 0), sent.map { it.payload[14].toInt() })
        receive(attitude(2, 70.0))
        assertFalse(ble.state.canTrack)
        receive(attitude(1, 70.0))
        assertTrue(ble.state.canTrack)
    }

    @Test fun explicitMotorSleepIsRespectedEvenWithoutTelemetry() {
        subscribe()
        receive(attitude(2))
        ble.setMotorPower(false)
        drainWrites()
        assertFalse(ble.state.canTrack)
        nowNs += 4_000_000_000L
        advance(500)
        drainWrites()
        ble.sendVotBox(true, .6f, .5f, .2f, .2f)
        receive(attitude(2))
        assertTrue(ble.isReady)
        assertFalse(ble.state.canTrack)
        assertEquals(listOf(0), sent.filter { it.cmdId == 13 }.map { it.payload.single().toInt() })
        assertFalse(sent.any { it.cmdSet == 0x23 })
        ble.setMotorPower(true)
        assertTrue(ble.state.canTrack)
    }

    @Test fun backgroundDisconnectRegistersPassiveConnectionBeforeAnyTimerRuns() {
        subscribe()
        receive(attitude())
        `when`(prefs.getString("last_dev_addr", "")).thenReturn(target.address)
        val old = gatt
        ble.setInBackground(true)
        callback.onConnectionStateChange(old, 19, BluetoothProfile.STATE_DISCONNECTED)
        verify(old).close()
        verify(device).connectGatt(eq(context), eq(true), any(), anyInt(), anyInt(), eq(handler))
        assertEquals(ConnectionPhase.CONNECTING, ble.state.phase)
        assertFalse(ble.hasAttitude)
        assertTrue(timers.isEmpty())
        assertTrue(sent.isEmpty())
        receive(attitude(), old)
        assertFalse(ble.isReady)
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        assertTrue(timers.containsValue(15_000L))
        advance(15_000L)
        assertEquals(ConnectionPhase.RETRY_WAIT, ble.state.phase)
        assertTrue(timers.containsValue(1500L))
        ble.disconnect()
        assertTrue(timers.isEmpty())
    }

    @Test fun backgroundHandoffCancelsScheduledRetryAndHonorsOptOut() {
        subscribe()
        receive(attitude())
        `when`(prefs.getString("last_dev_addr", "")).thenReturn(target.address)
        callback.onConnectionStateChange(gatt, 19, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(timers.containsValue(1500L))
        ble.setInBackground(true)
        ble.setInBackground(true)
        verify(device).connectGatt(eq(context), eq(true), any(), anyInt(), anyInt(), eq(handler))
        assertTrue(timers.isEmpty())
        ble.setAutoReconnect(false)
        verify(gatt).close()
        assertEquals(ConnectionPhase.DISCONNECTED, ble.state.phase)
        ble.setInBackground(false)
        ble.setInBackground(true)
        assertTrue(timers.isEmpty())
        assertEquals(ConnectionPhase.DISCONNECTED, ble.state.phase)
    }

    @Test fun verifiedLinkFallsBackToPassiveReconnectAndCanBeCancelled() {
        subscribe()
        receive(attitude())
        `when`(prefs.getString("last_dev_addr", "")).thenReturn(target.address)
        callback.onConnectionStateChange(gatt, 8, BluetoothProfile.STATE_DISCONNECTED)
        for (delay in listOf(1500L, 3000L, 5000L, 8000L, 10000L)) {
            advance(delay)
            advance(15000)
        }
        advance(10000)
        verify(device).connectGatt(eq(context), eq(true), any(), anyInt(), anyInt(), eq(handler))
        assertTrue(timers.isEmpty())
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        assertTrue(timers.containsValue(15000L))
        ble.setAutoReconnect(false)
        assertEquals(ConnectionPhase.DISCONNECTED, ble.state.phase)
        assertTrue(timers.isEmpty())
        verify(gatt).close()
    }

    @Test fun screenOffRestoreDoesNotRaceHomeScanOrReplayAnOldTarget() {
        `when`(prefs.getString("last_dev_addr", "")).thenReturn(target.address)
        `when`(prefs.getBoolean("auto_reconnect", true)).thenReturn(true)
        `when`(prefs.all).thenAnswer { mapOf(target.address to "OM7|A12345") }
        ble.setInBackground(true)
        ble.startScan(automatic = true)
        assertEquals(ConnectionPhase.DISCONNECTED, ble.state.phase)
        ble.restoreConnection {}
        ble.startScan(automatic = true)
        verify(device).connectGatt(eq(context), eq(true), any(), anyInt(), anyInt(), eq(handler))
        verify(adapter, never()).bluetoothLeScanner
        assertTrue(timers.isEmpty())
        assertTrue(sent.isEmpty())
        assertFalse(ble.state.canTrack)
        ble.disconnect()
        ble.restoreConnection {}
        assertEquals(ConnectionPhase.DISCONNECTED, ble.state.phase)
    }

    @Test fun stickyServiceOnlyRestoresVerifiedTargetWithAutoReconnectEnabled() {
        `when`(prefs.getString("last_dev_addr", "")).thenReturn(target.address)
        `when`(prefs.getBoolean("auto_reconnect", true)).thenReturn(true)
        ble.restoreConnection {}
        assertEquals(ConnectionPhase.DISCONNECTED, ble.state.phase)
        `when`(prefs.all).thenAnswer { mapOf(target.address to "OM7|A12345") }
        `when`(prefs.getBoolean("auto_reconnect", true)).thenReturn(false)
        ble.restoreConnection {}
        assertEquals(ConnectionPhase.DISCONNECTED, ble.state.phase)
        `when`(prefs.getBoolean("auto_reconnect", true)).thenReturn(true)
        ble.restoreConnection {}
        assertEquals(ConnectionPhase.CONNECTING, ble.state.phase)
        ble.disconnect()
        ble.restoreConnection {}
        assertEquals(ConnectionPhase.DISCONNECTED, ble.state.phase)
        assertTrue(sent.isEmpty())
    }

    @Test fun stopDiscardsPendingTrackingBox() {
        subscribe()
        receive(attitude())
        ble.sendVotBox(true, .3f, .5f, .1f, .2f)
        ble.sendVotBox(true, .4f, .5f, .1f, .2f)
        ble.sendVotBox(false, .5f, .5f, .1f, .2f)
        repeat(2) { callback.onCharacteristicWrite(gatt, write, 0) }
        assertEquals(listOf(1, 0), sent.map { it.payload[14].toInt() })
        assertTrue(sent.all { it.cmdSet == 0x23 && it.cmdId == 9 && it.encode().size == 81 })
        assertFalse(timers.containsValue(150L))
    }

    @Test fun stalledVisionThreadStopsEvenWithoutMoreFrames() {
        subscribe()
        receive(attitude())
        ble.sendVotBox(true, .4f, .5f, .1f, .2f)
        callback.onCharacteristicWrite(gatt, write, 0)
        nowNs += 40_000_000L
        ble.sendVotBox(true, .6f, .5f, .1f, .2f)
        callback.onCharacteristicWrite(gatt, write, 0)
        nowNs += 110_000_000L
        advance(150)
        assertEquals(2, sent.size)
        nowNs += 40_000_000L
        advance(40)
        assertEquals(listOf(1, 1, 0), sent.map { it.payload[14].toInt() })
        callback.onCharacteristicWrite(gatt, write, 0)
        ble.sendVotBox(true, .2f, .5f, .1f, .2f, nowNs - 160_000_000L)
        assertEquals(3, sent.size)
        ble.sendVotBox(true, .3f, .5f, .1f, .2f)
        assertEquals(1, sent.last().payload[14].toInt())
    }

    @Test fun delayedWriteDropsOldBoxAndSendsStopBeforeOtherControls() {
        subscribe()
        receive(attitude())
        ble.sendVotBox(true, .4f, .5f, .1f, .2f)
        ble.sendVotBox(true, .6f, .5f, .1f, .2f)
        ble.sendReturnCenter()
        nowNs += 151_000_000L
        repeat(3) { callback.onCharacteristicWrite(gatt, write, 0) }
        assertEquals(listOf(9, 9, 0x4c), sent.map { it.cmdId })
        assertEquals(0, sent[1].payload[14].toInt())
        assertFalse(timers.containsValue(150L))
    }

    @Test fun disconnectCancelsTrackingDeadlineAndPendingStop() {
        subscribe()
        receive(attitude())
        ble.sendVotBox(true, .4f, .5f, .1f, .2f, nowNs - 30_000_000L)
        assertTrue(timers.containsValue(120L))
        ble.disconnect()
        assertTrue(timers.isEmpty())
        assertEquals(9, sent.single().cmdId)
        sent.clear()
        subscribe()
        receive(attitude())
        ble.sendReturnCenter()
        assertEquals(0x4c, sent.single().cmdId)
    }

    @Test fun expiredScanCannotStopNextRound() {
        val scanner = mock(BluetoothLeScanner::class.java)
        `when`(adapter.bluetoothLeScanner).thenReturn(scanner)
        val settings = mock(ScanSettings::class.java)
        mockConstruction(ScanSettings.Builder::class.java) { builder, _ ->
            `when`(builder.setScanMode(anyInt())).thenReturn(builder)
            `when`(builder.build()).thenReturn(settings)
        }.use {
            ble.startScan()
            val first = timers.keys.single()
            ble.startScan()
            first.run()
        }
        verify(scanner, times(2)).startScan(isNull(), any(ScanSettings::class.java), any(ScanCallback::class.java))
        verify(scanner, times(1)).stopScan(any(ScanCallback::class.java))
        advance(12_000)
        verify(scanner, times(2)).stopScan(any(ScanCallback::class.java))
    }
}
