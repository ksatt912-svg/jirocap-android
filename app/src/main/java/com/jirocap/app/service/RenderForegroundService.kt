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
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class RenderServiceState(
    val isRunning: Boolean = false,
    val message: String = "",
    val percent: Int = 0
)

/**
 * Foreground Service with rolling 15-minute PARTIAL_WAKE_LOCK renewed every 5 minutes
 * (preventing the 1-hour WakeLock cutoff on 60-90+ min movies) and throttled NotificationManager
 * updates instead of hammering startForegroundService on every progress tick.
 */
class RenderForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private var heartbeatJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopHeartbeatAndReleaseWakeLock()
                isForegroundActive = false
                activeInstance = null
                _state.value = RenderServiceState()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> {
                val msg = intent?.getStringExtra(EXTRA_MESSAGE) ?: "JiroCap Processing..."
                val pct = intent?.getIntExtra(EXTRA_PERCENT, 0) ?: 0
                activeInstance = this
                renewWakeLock()
                startWakeLockHeartbeat()
                ensureChannel()
                if (!isForegroundActive) {
                    startForeground(NOTIF_ID, buildNotification(msg, pct))
                    isForegroundActive = true
                } else {
                    notifyProgressInternal(msg, pct, force = true)
                }
                _state.value = RenderServiceState(true, msg, pct)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopHeartbeatAndReleaseWakeLock()
        isForegroundActive = false
        if (activeInstance === this) activeInstance = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startWakeLockHeartbeat() {
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                delay(WAKELOCK_RENEW_INTERVAL_MS)
                renewWakeLock()
            }
        }
    }

    private fun renewWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        synchronized(this) {
            val existing = wakeLock
            if (existing == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JiroCap::RenderWakeLock").apply {
                    setReferenceCounted(false)
                    acquire(WAKELOCK_WINDOW_MS)
                }
            } else {
                // setReferenceCounted(false): re-acquiring extends timeout cleanly to now + 15 min
                runCatching { existing.acquire(WAKELOCK_WINDOW_MS) }
            }
        }
    }

    private fun stopHeartbeatAndReleaseWakeLock() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        synchronized(this) {
            runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
            wakeLock = null
        }
    }

    internal fun notifyProgressInternal(message: String, percent: Int, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        val prev = _state.value
        _state.value = RenderServiceState(true, message, percent)
        if (!force && prev.message == message && now - lastNotifyElapsedMs < NOTIFY_THROTTLE_MS && percent in 1..99) {
            return
        }
        lastNotifyElapsedMs = now
        renewWakeLock()
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildNotification(message, percent))
        }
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
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceIn(0, 100), percent <= 0)
            .build()

    companion object {
        private const val CHANNEL_ID = "jirocap_render_channel"
        private const val NOTIF_ID = 9901
        private const val ACTION_START = "com.jirocap.app.RENDER_START"
        private const val ACTION_STOP = "com.jirocap.app.RENDER_STOP"
        private const val EXTRA_MESSAGE = "msg"
        private const val EXTRA_PERCENT = "pct"
        internal const val WAKELOCK_WINDOW_MS = 15L * 60L * 1000L // 15-minute rolling window
        internal const val WAKELOCK_RENEW_INTERVAL_MS = 5L * 60L * 1000L // renewed every 5 minutes
        private const val NOTIFY_THROTTLE_MS = 300L

        @Volatile
        private var isForegroundActive: Boolean = false

        @Volatile
        private var activeInstance: RenderForegroundService? = null

        @Volatile
        private var lastNotifyElapsedMs: Long = 0L

        private val _state = MutableStateFlow(RenderServiceState())
        val stateFlow: StateFlow<RenderServiceState> = _state.asStateFlow()

        fun updateProgress(context: Context, message: String, percent: Int) {
            val inst = activeInstance
            if (isForegroundActive && inst != null) {
                inst.notifyProgressInternal(message, percent)
                return
            }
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
