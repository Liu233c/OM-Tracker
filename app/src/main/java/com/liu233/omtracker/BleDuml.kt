package com.liu233.omtracker

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

object BleDuml {
    const val MAGIC = 0x55
    const val HEADER_LEN = 11
    const val VER_DEFAULT = 0x04

    const val ADDR_APP = 0x02
    const val ADDR_GIMBAL = 0x04
    const val ADDR_BLE_MOD = 0x27

    const val CMD_PUSH = 0x00
    const val CMD_REQ = 0x40
    const val CMD_RSP = 0x80

    private val crc8Table = IntArray(256) { i ->
        var c = i
        repeat(8) { c = if ((c and 1) != 0) (c ushr 1) xor 0x8C else c ushr 1 }
        c and 0xFF
    }

    private val crc16Table = IntArray(256) { i ->
        var c = i
        repeat(8) { c = if ((c and 1) != 0) (c ushr 1) xor 0x8408 else c ushr 1 }
        c and 0xFFFF
    }

    fun crc8(data: ByteArray, off: Int, len: Int): Int {
        var crc = 0x77
        for (i in 0 until len) {
            crc = crc8Table[(crc xor (data[off + i].toInt() and 0xFF)) and 0xFF]
        }
        return crc and 0xFF
    }

    fun crc16(data: ByteArray, off: Int, len: Int): Int {
        var crc = 0x3692
        for (i in 0 until len) {
            crc = ((crc ushr 8) xor crc16Table[(crc xor (data[off + i].toInt() and 0xFF)) and 0xFF]) and 0xFFFF
        }
        return crc and 0xFFFF
    }

    data class Frame(
        val sender: Int,
        val receiver: Int,
        val seq: Int,
        val cmdType: Int,
        val cmdSet: Int,
        val cmdId: Int,
        val payload: ByteArray = ByteArray(0),
        val ver: Int = VER_DEFAULT
    ) {
        fun encode(): ByteArray {
            val total = HEADER_LEN + payload.size + 2
            val buf = ByteArray(total)
            buf[0] = MAGIC.toByte()
            buf[1] = total.toByte()
            buf[2] = ver.toByte()
            buf[3] = crc8(buf, 0, 3).toByte()
            buf[4] = sender.toByte()
            buf[5] = receiver.toByte()
            buf[6] = (seq and 0xFF).toByte()
            buf[7] = ((seq ushr 8) and 0xFF).toByte()
            buf[8] = cmdType.toByte()
            buf[9] = cmdSet.toByte()
            buf[10] = cmdId.toByte()
            if (payload.isNotEmpty()) {
                System.arraycopy(payload, 0, buf, HEADER_LEN, payload.size)
            }
            val c16 = crc16(buf, 0, total - 2)
            buf[total - 2] = (c16 and 0xFF).toByte()
            buf[total - 1] = ((c16 ushr 8) and 0xFF).toByte()
            return buf
        }
    }

    /** BLE notifications may split a DUML frame or contain several frames. */
    class Decoder {
        private var pending = ByteArray(0)

        fun accept(chunk: ByteArray, onFrame: (Frame) -> Unit) {
            val data = if (pending.isEmpty()) chunk else pending + chunk
            var i = 0
            fun u(offset: Int) = data[i + offset].toInt() and 0xff
            while (i + 4 <= data.size) {
                val length = u(1)
                if (u(0) != MAGIC || length < HEADER_LEN + 2 || u(2) != VER_DEFAULT ||
                    crc8(data, i, 3) != u(3)
                ) { i++; continue }
                if (i + length > data.size) break
                val check = u(length - 2) or (u(length - 1) shl 8)
                if (crc16(data, i, length - 2) != check) { i++; continue }
                onFrame(Frame(u(4), u(5), u(6) or (u(7) shl 8), u(8), u(9), u(10),
                    data.copyOfRange(i + HEADER_LEN, i + length - 2)))
                i += length
            }
            pending = data.copyOfRange(i, data.size)
        }
    }

    // Mimo's camera UI may stay portrait while the clamp is horizontal. On Mobile 7,
    // roll near 180° and display rotation 0, +VOT X moves a static image up and
    // +VOT Y moves it right. Compensate the display's rotation separately from roll.
    fun autoVotAxis(
        model: GimbalModel?, mount: Int, displayRotation: Int, portraitBuffer: Boolean = displayRotation % 2 == 0
    ): Int {
        if (mount !in 3..4) return mount
        if (model != GimbalModel.OM7) {
            // Upstream landscape fix for cameras whose display buffer stays portrait.
            return if (!portraitBuffer) mount else if (mount == 4) 1 else 2
        }
        return when ((displayRotation + if (mount == 3) 2 else 0) and 3) {
            0 -> 1
            1 -> 3
            2 -> 2
            else -> 4
        }
    }

    // Yaw is firmware X with a landscape clamp, Y with a portrait clamp.
    // mapVotBox swaps X/Y for modes 1 and 2, including a portrait-locked camera UI.
    fun yawUsesScreenX(mount: Int, axis: Int): Boolean = (mount in 3..4) == (axis in 3..4)

    // In landscape a rightward pan corresponds to increasing firmware X. In
    // portrait it corresponds to decreasing firmware Y. Match mapVotBox below.
    fun positivePanRight(mount: Int, axis: Int): Boolean =
        if (mount in 3..4) axis == 1 || axis == 3 else axis == 1 || axis == 4

    // The firmware consumes a landscape reference frame regardless of phone orientation.
    inline fun mapVotBox(
        axis: Int, x: Float, y: Float, width: Float, height: Float,
        send: (Float, Float, Float, Float) -> Unit
    ) {
        when (axis) {
            1 -> send(y, 1f - x, height, width)
            2 -> send(1f - y, x, height, width)
            3 -> send(x, y, width, height)
            4 -> send(1f - x, 1f - y, width, height)
        }
    }

    fun buildVotPayload(
        timestampUs: Long, imgW: Int, imgH: Int,
        valid: Boolean, cx: Float, cy: Float, w: Float, h: Float
    ): ByteArray {
        val bb = ByteBuffer.allocate(68).order(ByteOrder.LITTLE_ENDIAN)
        bb.putLong(timestampUs)
        bb.putShort(imgW.toShort())
        bb.putShort(imgH.toShort())
        bb.put(2.toByte())
        bb.put(4.toByte())
        bb.put(if (valid) 1.toByte() else 0.toByte())
        bb.put(0.toByte())
        bb.putInt(100)
        bb.putFloat(cx.coerceIn(0.01f, 0.99f))
        bb.putFloat(cy.coerceIn(0.01f, 0.99f))
        bb.putFloat(w.coerceIn(0.02f, 0.98f))
        bb.putFloat(h.coerceIn(0.02f, 0.98f))
        return bb.array()
    }

    fun buildCameraInfoPayload(fovV: Int, fovH: Int, zoom: Float, flags: Int): ByteArray {
        val bb = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(fovV.toByte())
        bb.put(fovH.toByte())
        bb.putFloat(zoom)
        bb.put(flags.toByte())
        return bb.array()
    }

    data class Attitude0405(
        val yaw: Float,
        val pitch: Float,
        val roll: Float,
        val workMode: Int,
        val isCalibrating: Boolean = false,
        val calibSuccess: Boolean = false,
        val calibProgress: Int = -1
    )

    /**
     * Decode 0x04/0x05 telemetry:
     *   byte 6 bits 6..7 -> current gimbal work mode (0/1/2)
     *   byte 7 bit 4/3   -> auto-calibration active / result flags
     *   byte 11          -> auto-calibration progress (0..100 when active)
     *   offset 24..39    -> unit quaternion (w, x, y, z)
     */
    fun decodeAttitude0405(payload: ByteArray): Attitude0405? {
        if (payload.size < 40) return null
        val mode = ((payload[6].toInt() and 0xFF) ushr 6) and 0x03
        val flag7 = payload[7].toInt() and 0xFF
        val isCalib = (flag7 and 0x10) != 0
        val calibOk = (flag7 and 0x08) != 0
        val rawProg = payload[11].toInt() and 0xFF
        val calibProg = if (isCalib && rawProg in 0..100) rawProg else -1
        val bb = ByteBuffer.wrap(payload, 24, 16).order(ByteOrder.LITTLE_ENDIAN)
        val w = bb.float
        val x = bb.float
        val y = bb.float
        val z = bb.float
        val norm = sqrt((w * w + x * x + y * y + z * z).toDouble())
        if (!norm.isFinite() || norm < 0.8 || norm > 1.2) return null
        val yaw = Math.toDegrees(atan2(2.0 * (w * z + x * y), 1.0 - 2.0 * (y * y + z * z)))
        val sinp = (2.0 * (w * y - z * x)).coerceIn(-1.0, 1.0)
        val pitch = Math.toDegrees(asin(sinp))
        val roll = Math.toDegrees(atan2(2.0 * (w * x + y * z), 1.0 - 2.0 * (x * x + y * y)))
        return Attitude0405(yaw.toFloat(), pitch.toFloat(), roll.toFloat(), mode, isCalib, calibOk, calibProg)
    }
}
