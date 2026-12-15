package com.liu233.omtracker

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.*
import android.os.Handler

/** All state, including scan callbacks and expiration, is serialized on the BLE handler. */
@SuppressLint("MissingPermission")
internal class GimbalScanner(
    private val adapter: BluetoothAdapter?,
    private val handler: Handler,
    private val publish: (ScanSnapshot) -> Unit
) {
    private var round: Round? = null
    // Preserve the LE address type and transport metadata supplied by ScanResult.
    private val devices = mutableMapOf<String, BluetoothDevice>()
    fun deviceFor(target: GimbalTarget) = devices[target.address]

    fun bluetoothOff() {
        stop()
        devices.clear()
        publish(ScanSnapshot(ScanState.BLUETOOTH_OFF))
    }

    fun start(discovery: GimbalDiscovery) {
        stop()
        devices.clear()
        try {
            val scanner = adapter?.bluetoothLeScanner
            if (scanner == null) {
                publish(ScanSnapshot(ScanState.BLUETOOTH_OFF))
                return
            }
            val active = Round(scanner, discovery)
            round = active
            active.emit(ScanState.SEARCHING)
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner.startScan(null, settings, active)
            handler.postDelayed(active.timeout, 12_000)
        } catch (_: SecurityException) {
            stop()
            publish(ScanSnapshot(ScanState.PERMISSION_REQUIRED))
        } catch (_: IllegalStateException) {
            stop()
            publish(ScanSnapshot(ScanState.FAILED))
        }
    }

    fun stop() {
        val active = round ?: return
        round = null
        handler.removeCallbacks(active.timeout)
        runCatching { active.scanner.stopScan(active) }
        active.emit(ScanState.COMPLETE)
    }

    private inner class Round(val scanner: BluetoothLeScanner, val discovery: GimbalDiscovery) : ScanCallback() {
        val timeout = Runnable { if (round === this) stop() }

        fun emit(state: ScanState) = publish(ScanSnapshot(state, discovery.results(), discovery.query.isNotEmpty()))

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                if (round !== this) return@post
                round = null
                handler.removeCallbacks(timeout)
                emit(ScanState.FAILED)
            }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
        }

        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler.post {
                if (round !== this || !result.isConnectable) return@post
                val record = result.scanRecord
                val device = result.device
                try {
                    val cached = if (record?.deviceName.isNullOrBlank()) device.name else null
                    val service = record?.serviceUuids?.any { it.uuid == MAIN_SERVICE } == true
                    if (discovery.observe(device.address, record?.deviceName, cached, result.rssi, service)) {
                        devices[device.address] = device
                        emit(ScanState.SEARCHING)
                    }
                } catch (_: SecurityException) {
                    stop()
                    publish(ScanSnapshot(ScanState.PERMISSION_REQUIRED))
                }
            }
        }
    }

    companion object {
        private val MAIN_SERVICE = bluetoothUuid("fff0")
    }
}
