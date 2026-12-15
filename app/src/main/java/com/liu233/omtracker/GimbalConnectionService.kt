package com.liu233.omtracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/** Keeps the existing BLE client alive independently of camera capture. Never issues motor commands. */
class GimbalConnectionService : Service(), GimbalBleClient.Listener {
    companion object {
        private const val CHANNEL = "gimbal_connection"
        private const val NOTIFICATION = 102
        private const val DISCONNECT = "omtracker.disconnect"
        private var running = false

        // Called by the resumed activity for a live link or screen-off restoration.
        fun ensureStarted(context: Context) {
            if (running) return
            try {
                context.startForegroundService(Intent(context, GimbalConnectionService::class.java))
            } catch (error: RuntimeException) {
                Log.w("OmGimbal", "Cannot start connected device service", error)
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val ble by lazy { GimbalBleClient.get(this) }
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val lock by lazy {
        power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OMTracker:GimbalLink").apply {
            setReferenceCounted(false)
        }
    }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refreshLock.run()
    }
    private val refreshLock = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            // A bounded lease covers heartbeat scheduling while the screen is off.
            // Never hold it while scanning, waiting for the device, or after disconnect.
            if (ble.isReady && !power.isInteractive) {
                lock.acquire(60_000L)
                main.postDelayed(this, 30_000L)
            } else if (lock.isHeld) lock.release()
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "云台连接", NotificationManager.IMPORTANCE_LOW)
        )
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == DISCONNECT) {
            ble.disconnect()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!running) {
            try {
                showConnection(ble.state)
            } catch (error: RuntimeException) {
                Log.w("OmGimbal", "Cannot maintain connection in background", error)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            running = true
            if (intent == null || ble.state.phase == ConnectionPhase.DISCONNECTED) {
                ble.restoreConnection { main.post { if (running) ble.addListener(this) } }
            } else ble.addListener(this)
        }
        return START_STICKY
    }

    private fun showConnection(state: ConnectionState) {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, GimbalConnectionService::class.java).setAction(DISCONNECT), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(state.target?.model?.title ?: "OM Tracker")
            .setContentText(if (state.canTrack) "正在保持云台连接" else state.message)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "断开连接", stop).build())
            .build()
        startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    override fun onStateChanged(state: ConnectionState) {
        main.post {
            if (state !== ble.state || !running) return@post
            refreshLock.run()
            if (state.phase == ConnectionPhase.DISCONNECTED) stopSelf() else showConnection(state)
        }
    }

    override fun onAttitude(yaw: Float, pitch: Float, roll: Float, mode: Int) = Unit

    override fun onDestroy() {
        running = false
        ble.removeListener(this)
        unregisterReceiver(screen)
        main.removeCallbacksAndMessages(null)
        if (lock.isHeld) lock.release()
        super.onDestroy()
    }
}
