package com.wantox86.kangfilex.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.wantox86.kangfilex.MainActivity
import com.wantox86.kangfilex.data.transfer.TransferOutcome
import com.wantox86.kangfilex.data.transfer.TransferOutcomeTexts
import com.wantox86.kangfilex.data.transfer.TransferQueueManager
import com.wantox86.kangfilex.data.transfer.TransferUiState
import com.wantox86.kangfilex.domain.transfer.ProgressMath
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

class TransferForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var outcomeCollectorStarted = false
    private var stateCollectorStarted = false
    private var lastProgressNotifyMs = 0L
    private var lastNotifiedJobId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannels()

        val manager = TransferQueueManager.getInstance()
        startForegroundCompat(buildProgressNotification(manager.state.value))

        if (!outcomeCollectorStarted) {
            outcomeCollectorStarted = true
            startOutcomeObserver(manager)
        }

        if (intent?.action == ACTION_CANCEL) {
            manager.cancelActive()
            if (!manager.state.value.isBusy) {
                drainOutcomesAndStop(manager)
                return START_NOT_STICKY
            }
        }

        if (!manager.state.value.isBusy) {
            drainOutcomesAndStop(manager)
            return START_NOT_STICKY
        }

        if (!stateCollectorStarted) {
            stateCollectorStarted = true
            startStateObserver(manager)
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { drainPendingOutcomes(TransferQueueManager.getInstance()) }
            .onFailure { Log.w("TransferFgService", "Gagal drain outcome saat onDestroy: ${it.javaClass.simpleName}") }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startOutcomeObserver(manager: TransferQueueManager) {
        serviceScope.launch {
            manager.outcomeSignals.collect {
                drainPendingOutcomes(manager)
            }
        }
    }

    private fun startStateObserver(manager: TransferQueueManager) {
        serviceScope.launch {
            manager.state.collect { uiState ->
                if (!uiState.isBusy) {
                    drainOutcomesAndStop(manager)
                    return@collect
                }

                val now = SystemClock.elapsedRealtime()
                val currentJobId = uiState.activeJob?.jobId
                val jobChanged = currentJobId != null && currentJobId != lastNotifiedJobId
                if (jobChanged || (now - lastProgressNotifyMs) >= NOTIFICATION_THROTTLE_MS) {
                    lastProgressNotifyMs = now
                    lastNotifiedJobId = currentJobId
                    notifySafe(NOTIFICATION_ID_PROGRESS, buildProgressNotification(uiState))
                }
            }
        }
    }

    private fun drainPendingOutcomes(manager: TransferQueueManager) {
        val batch = mutableListOf<TransferOutcome>()
        while (true) {
            val outcome = manager.pollNotificationOutcome() ?: break
            // Tag per job: id tetap tidak menimpa hasil lama, juga setelah proses baru.
            notifySafe(NOTIFICATION_ID_RESULT, buildResultNotification(outcome), tag = outcome.jobId)
            batch += outcome
        }
        if (batch.isEmpty()) return
        val detailJobId = TransferNotificationIntents.summaryDetailJobId(activeResultChildren(), batch)
        notifySafe(NOTIFICATION_ID_RESULT_SUMMARY, buildResultSummaryNotification(detailJobId))
    }

    /**
     * Anak grup hasil yang masih tampil, terlama dulu: (jobId, punya laporan Detail). Dibaca dari
     * sistem (bukan field service) karena service berhenti setelah tiap antrean habis.
     */
    private fun activeResultChildren(): List<Pair<String?, Boolean>> {
        val nm = getSystemService(NotificationManager::class.java) ?: return emptyList()
        return resultChildren(nm)
            .sortedBy { it.postTime }
            .map {
                val extras = it.notification.extras
                extras.getString(TransferNotificationIntents.EXTRA_TRANSFER_JOB_ID) to
                    extras.getBoolean(TransferNotificationIntents.EXTRA_HAS_REPORT)
            }
    }

    /**
     * Ringkasan grup milik sendiri. Tanpa ini sistem membuat grup otomatis yang tap-nya hanya
     * membuka launcher tanpa jobId; di sini tap kartu grup membuka Detail job terakhir yang punya
     * laporan (atau sekadar aplikasi bila tidak ada).
     * Sengaja tanpa nama berkas dan tanpa autoCancel (membatalkan ringkasan ikut menghapus
     * seluruh notifikasi hasil di grup).
     */
    private fun buildResultSummaryNotification(detailJobId: String?): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID_RESULT)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Hasil transfer")
            .setContentText(
                if (detailJobId != null) "Ketuk untuk detail transfer bermasalah" else "Ketuk untuk membuka aplikasi"
            )
            .setContentIntent(
                detailJobId?.let { createResultPendingIntent(it, hasReport = true) } ?: createMainActivityPendingIntent()
            )
            .setGroup(GROUP_KEY_RESULT)
            .setGroupSummary(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()

    private fun drainOutcomesAndStop(manager: TransferQueueManager) {
        drainPendingOutcomes(manager)
        stopForegroundCompat()
        stopSelf()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return

        // Pengaturan channel yang sudah dibuat tidak bisa diubah ulang oleh aplikasi;
        // visibility tingkat-notifikasi pada builder tetap berlaku untuk channel lama.
        val progressChannel = NotificationChannel(
            CHANNEL_ID_PROGRESS,
            "Progres Transfer",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Menampilkan progres penyalinan dan pemindahan file"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }

        val resultChannel = NotificationChannel(
            CHANNEL_ID_RESULT,
            "Hasil Transfer",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Ringkasan hasil transfer file yang selesai, gagal, atau dibatalkan"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }

        nm.createNotificationChannel(progressChannel)
        nm.createNotificationChannel(resultChannel)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID_PROGRESS,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID_PROGRESS, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun buildProgressNotification(state: TransferUiState): Notification {
        val activeJob = state.activeJob
        val progress = activeJob?.progress
        val verb = when (activeJob?.operation) {
            TransferOperation.MOVE -> "Memindahkan"
            else -> "Menyalin"
        }

        val title = when {
            progress != null && progress.totalFiles > 0 ->
                "$verb ${progress.filesCompleted}/${progress.totalFiles}"
            activeJob != null ->
                "$verb file..."
            else ->
                "Menyiapkan transfer..."
        }

        val contentText = when {
            progress != null -> {
                val speed = formatSpeed(progress.speedBytesPerSec)
                val fileName = progress.currentFileName
                if (fileName.isNotBlank()) "$fileName • $speed" else speed
            }
            state.queuedCount > 0 ->
                "${state.queuedCount} tugas dalam antrean"
            else ->
                "Menghitung file..."
        }

        val cancelIntent = Intent(this, TransferForegroundService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_CANCEL,
            cancelIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(createMainActivityPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                buildPublicNotification(
                    CHANNEL_ID_PROGRESS,
                    android.R.drawable.stat_sys_download,
                    TransferNotificationPublicText.RUNNING
                )
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Batal",
                cancelPendingIntent
            )

        when {
            progress != null && progress.totalBytes > 0L -> {
                val percent = ProgressMath.percent(progress.bytesTransferred, progress.totalBytes)
                builder.setProgress(100, percent, false)
            }
            progress != null && progress.totalFiles > 0 -> {
                val percent = (progress.filesCompleted.coerceIn(0, progress.totalFiles) * 100) /
                    progress.totalFiles
                builder.setProgress(100, percent, false)
            }
            else -> {
                builder.setProgress(0, 0, true)
            }
        }

        if (state.queuedCount > 0) {
            builder.setSubText("+${state.queuedCount} antrean")
        }

        return builder.build()
    }

    /**
     * Membangun notifikasi hasil transfer dengan visibility privat dan versi publik generik
     * agar nama berkas, alasan kegagalan, maupun pesan server tidak tampil di lock screen.
     */
    private fun buildResultNotification(outcome: TransferOutcome): Notification {
        val text = TransferOutcomeTexts.notification(outcome)
        val icon = when (outcome) {
            is TransferOutcome.Completed -> android.R.drawable.stat_sys_download_done
            is TransferOutcome.Failed -> android.R.drawable.stat_notify_error
            is TransferOutcome.Cancelled -> android.R.drawable.ic_menu_close_clear_cancel
        }

        val hasReport = TransferNotificationIntents.hasReport(outcome)

        return NotificationCompat.Builder(this, CHANNEL_ID_RESULT)
            .setSmallIcon(icon)
            .setContentTitle(text.title)
            .setContentText(text.collapsed)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.expanded))
            .setContentIntent(createResultPendingIntent(outcome.jobId, hasReport))
            .setGroup(GROUP_KEY_RESULT)
            .addExtras(
                Bundle().apply {
                    putString(TransferNotificationIntents.EXTRA_TRANSFER_JOB_ID, outcome.jobId)
                    putBoolean(TransferNotificationIntents.EXTRA_HAS_REPORT, hasReport)
                }
            )
            .setAutoCancel(true)
            .setOngoing(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                buildPublicNotification(
                    CHANNEL_ID_RESULT,
                    icon,
                    TransferNotificationPublicText.forOutcome(outcome)
                )
            )
            .build()
    }

    private fun buildPublicNotification(
        channelId: String,
        smallIcon: Int,
        title: String
    ): Notification = NotificationCompat.Builder(this, channelId)
        .setSmallIcon(smallIcon)
        .setContentTitle(title)
        .setSilent(true)
        .build()

    private fun createMainActivityPendingIntent(): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN_APP,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /**
     * Membangun PendingIntent khusus notifikasi hasil transfer dengan hanya menyertakan
     * jobId (tanpa nama berkas maupun alasan kegagalan) agar tap notifikasi membuka dialog
     * detail untuk job terkait.
     */
    private fun createResultPendingIntent(jobId: String, hasReport: Boolean): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(TransferNotificationIntents.EXTRA_TRANSFER_JOB_ID, jobId)
            putExtra(TransferNotificationIntents.EXTRA_HAS_REPORT, hasReport)
            // Data unik per job: filterEquals mengabaikan extras, jadi tanpa ini tabrakan hash
            // requestCode bisa membuat tap job A membuka job B. MainActivity tetap baca dari extra.
            TransferNotificationIntents.jobUriString(jobId)?.let { data = Uri.parse(it) }
        }
        return PendingIntent.getActivity(
            this,
            TransferNotificationIntents.requestCodeForJob(jobId),
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    @SuppressLint("MissingPermission")
    private fun notifySafe(id: Int, notification: Notification, tag: String? = null) {
        val nm = NotificationManagerCompat.from(this)
        if (!nm.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        nm.notify(tag, id, notification)
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        val safe = bytesPerSec.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L ->
                String.format(Locale.US, "%.1f MB/s", safe.toDouble() / (1024.0 * 1024.0))
            safe >= 1024L ->
                String.format(Locale.US, "%.0f KB/s", safe.toDouble() / 1024.0)
            else ->
                "$safe B/s"
        }
    }

    companion object {
        const val ACTION_CANCEL = "com.wantox86.kangfilex.action.CANCEL_TRANSFER"
        const val CHANNEL_ID_PROGRESS = "kangfilex_transfer_progress"
        const val CHANNEL_ID_RESULT = "kangfilex_transfer_result"
        const val NOTIFICATION_ID_PROGRESS = 1001
        private const val NOTIFICATION_ID_RESULT_SUMMARY = 1002
        private const val NOTIFICATION_ID_RESULT = 2000
        private const val GROUP_KEY_RESULT = "com.wantox86.kangfilex.group.TRANSFER_RESULT"

        private const val REQUEST_CODE_CANCEL = 101
        private const val REQUEST_CODE_OPEN_APP = 102
        private const val NOTIFICATION_THROTTLE_MS = 500L

        private fun resultChildren(nm: NotificationManager) = nm.activeNotifications
            .filter { it.id != NOTIFICATION_ID_RESULT_SUMMARY && it.notification.group == GROUP_KEY_RESULT }

        /**
         * Dipanggil saat notifikasi hasil dibuka. autoCancel anak terakhir tidak ikut menghapus
         * ringkasan grup, sehingga ringkasan yatim dibatalkan di sini. Anak milik [openedJobId]
         * diabaikan karena pembatalannya oleh sistem bisa belum selesai.
         */
        fun dismissOrphanResultSummary(context: Context, openedJobId: String) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val childJobIds = resultChildren(nm)
                .map { it.notification.extras.getString(TransferNotificationIntents.EXTRA_TRANSFER_JOB_ID) }
            if (TransferNotificationIntents.isSummaryOrphan(childJobIds, openedJobId)) {
                nm.cancel(NOTIFICATION_ID_RESULT_SUMMARY)
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, TransferForegroundService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
