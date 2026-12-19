package com.example.livemic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MicForegroundService : Service() {

    private lateinit var engine: AudioPassThroughEngine
    private var wakeLock: PowerManager.WakeLock? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watchJob: Job? = null
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        engine = AudioPassThroughEngine.get(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startStreaming()
            else -> shutdown() // ACTION_STOP veya boş intent
        }
        return START_NOT_STICKY
    }

    private fun startStreaming() {
        if (started) return

        // startForegroundService() sonrası süre dolmadan startForeground çağrılmalıdır.
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: Exception) {
            engine.reportError("Arka plan servisi başlatılamadı: ${e.message ?: "izin eksik olabilir"}")
            stopSelf()
            return
        }

        acquireWakeLock()

        if (!engine.start()) {
            shutdown()
            return
        }
        started = true

        // Motor kendiliğinden durursa (hata, cihaz kopması) servis de kapanır.
        watchJob?.cancel()
        watchJob = scope.launch {
            engine.isRunning.collect { running ->
                if (!running) shutdown()
            }
        }
    }

    private fun shutdown() {
        watchJob?.cancel()
        watchJob = null
        engine.stop()
        releaseWakeLock()
        started = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        watchJob?.cancel()
        engine.stop()
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiveMic:AudioPassThrough").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Canlı mikrofon",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Canlı mikrofon aktarımı sürerken gösterilir."
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MicForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Canlı mikrofon aktif")
            .setContentText("Mikrofon sesi hoparlöre aktarılıyor.")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Durdur", stopIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "com.example.livemic.action.START"
        const val ACTION_STOP = "com.example.livemic.action.STOP"
        private const val CHANNEL_ID = "live_mic_channel"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, MicForegroundService::class.java).setAction(ACTION_START)
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, MicForegroundService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
