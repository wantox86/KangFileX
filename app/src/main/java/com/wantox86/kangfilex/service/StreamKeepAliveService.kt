package com.wantox86.kangfilex.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.wantox86.kangfilex.R
import java.util.concurrent.atomic.AtomicInteger

/**
 * KF-45: menahan proses tetap hidup (tidak dibekukan/dibunuh) selama player eksternal membaca stream.
 * Berhenti sendiri setelah [IDLE_STOP_MS] tanpa fd terbuka.
 */
class StreamKeepAliveService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var idleTicks = 0
    private val tick = object : Runnable {
        override fun run() {
            idleTicks = if (openCount.get() > 0) 0 else idleTicks + 1
            if (idleTicks * TICK_MS >= IDLE_STOP_MS) stopSelf() else handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Streaming video", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Streaming video dari server")
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        idleTicks = 0
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, TICK_MS)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "stream"
        private const val NOTIFICATION_ID = 4501
        private const val TICK_MS = 5_000L
        private const val IDLE_STOP_MS = 60_000L
        private val openCount = AtomicInteger()

        fun opened() {
            openCount.incrementAndGet()
        }

        fun released() {
            openCount.decrementAndGet()
        }

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, StreamKeepAliveService::class.java)) }
        }
    }
}
