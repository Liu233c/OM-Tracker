package com.liu233.omtracker

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.SystemClock
import kotlin.math.asin
import kotlin.math.atan2

/** Read the rear camera's optical axis in world coordinates, independent of display rotation. */
internal class PhoneOrientation(context: Context, private val handler: Handler) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val sensor = sensors?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val matrix = FloatArray(9)
    private var listening = false
    private var sampleNs = 0L
    private var heading = Float.NaN
    private var elevation = 0f
    val motion = PanMotion()

    fun start() {
        motion.reset()
        sampleNs = 0L
        if (!listening && sensor != null) {
            listening = runCatching { sensors?.registerListener(this, sensor, 20_000, handler) == true }.getOrDefault(false)
        }
    }

    fun stop() {
        if (listening) sensors?.unregisterListener(this)
        listening = false
        sampleNs = 0L
        motion.reset()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        if (!listening) return
        SensorManager.getRotationMatrixFromVector(matrix, event.values)
        sampleNs = event.timestamp
        // The optical axis is -Z. Avoid the azimuth singularity when pointing straight up/down.
        heading = if (kotlin.math.abs(matrix[8]) < .95f)
            Math.toDegrees(atan2(-matrix[2], -matrix[5]).toDouble()).toFloat() else Float.NaN
        elevation = Math.toDegrees(asin((-matrix[8]).coerceIn(-1f, 1f)).toDouble()).toFloat()
    }

    fun frame(nowNs: Long, yaw: Float, fixNs: Long) {
        val fresh = SystemClock.elapsedRealtimeNanos() - sampleNs in 0L..90_000_000L
        motion.frame(nowNs, if (fresh) heading else Float.NaN, elevation, yaw, fixNs)
    }
}
