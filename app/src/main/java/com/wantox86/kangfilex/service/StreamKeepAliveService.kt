package com.wantox86.kangfilex.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.wantox86.kangfilex.di.AppContainer
import com.wantox86.kangfilex.domain.stream.StreamIdlePolicy

/**
 * Menahan proses tetap hidup (tidak dibekukan/dibunuh) selama player eksternal membaca stream. Berhenti sesuai
 * [StreamIdlePolicy] atau lewat tombol Stop. Tidak menyimpan apa pun: keadaan ada di StreamHub.
 */
class StreamKeepAliveService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var shownLost = false
    private var lastStartId = 0

    private val tick = object : Runnable {
        override fun run() {
            val hub = AppContainer.instance?.streamHub ?: return finish()
            val state = hub.state()
            if (StreamIdlePolicy.shouldStop(state)) {
                if (state.liveStreams > 0) hub.stopAll()
                finish()
                return
            }
            val lost = state.connectionLost && state.liveStreams == 0
            if (lost != shownLost) {
                shownLost = lost
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(lost))
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_STOP) {
            AppContainer.instance?.streamHub?.stopAll()
            finish()
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Streaming video", NotificationManager.IMPORTANCE_LOW)
        )
        shownLost = false
        try {
            startForeground(
                NOTIFICATION_ID,
                notification(false),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } catch (_: RuntimeException) {
            // Sistem menolak FGS (dimulai dari background).
            stopSelf(startId)
            return START_NOT_STICKY
        }
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, TICK_MS)
        return START_NOT_STICKY
    }

    private fun notification(lost: Boolean): Notification {
        val stop = PendingIntent.getService(
            this,
            0,
            Intent(this, StreamKeepAliveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // Tanpa nama berkas/server: aman tampil di layar kunci.
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (lost) "Koneksi streaming terputus" else "Streaming video dari server")
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Stop", stop
                ).build()
            )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun finish() {
        handler.removeCallbacks(tick)
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Dengan startId: start() yang sedang antre tidak ikut dimatikan.
        stopSelf(lastStartId)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "stream"
        private const val NOTIFICATION_ID = 4501
        private const val TICK_MS = 2_000L
        private const val ACTION_STOP = "com.wantox86.kangfilex.stream.STOP"

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, StreamKeepAliveService::class.java)) }
        }
    }
}
