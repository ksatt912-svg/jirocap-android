package com.jirocap.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class RenderServiceState(
    val isRunning: Boolean = false,
    val message: String = "",
    val percent: Int = 0
)

/**
 * Foreground Service with WakeLock keeping GPU Render & AI pipelines alive
 * on HyperOS (Redmi K80 Pro) and Android 14/15 background restrictions.
 */
class RenderForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                releaseWakeLock()
                _state.value = RenderServiceState()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> {
                val msg = intent?.getStringExtra(EXTRA_MESSAGE) ?: "JiroCap Processing..."
                val pct = intent?.getIntExtra(EXTRA_PERCENT, 0) ?: 0
                acquireWakeLock()
                ensureChannel()
                startForeground(NOTIF_ID, buildNotification(msg, pct))
                _state.value = RenderServiceState(true, msg, pct)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JiroCap::RenderWakeLock").apply {
            acquire(60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(CHANNEL_ID, "JiroCap Render", NotificationManager.IMPORTANCE_LOW)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String, percent: Int): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("JiroCap Studio")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setProgress(100, percent.coerceIn(0, 100), percent <= 0)
            .build()

    companion object {
        private const val CHANNEL_ID = "jirocap_render_channel"
        private const val NOTIF_ID = 9901
        private const val ACTION_START = "com.jirocap.app.RENDER_START"
        private const val ACTION_STOP = "com.jirocap.app.RENDER_STOP"
        private const val EXTRA_MESSAGE = "msg"
        private const val EXTRA_PERCENT = "pct"

        private val _state = MutableStateFlow(RenderServiceState())
        val stateFlow: StateFlow<RenderServiceState> = _state.asStateFlow()

        fun updateProgress(context: Context, message: String, percent: Int) {
            val intent = Intent(context, RenderForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MESSAGE, message)
                putExtra(EXTRA_PERCENT, percent)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, RenderForegroundService::class.java).apply { action = ACTION_STOP }
            runCatching { context.startService(intent) }
        }
    }
}
