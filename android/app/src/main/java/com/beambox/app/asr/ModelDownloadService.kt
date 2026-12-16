package com.beambox.app.asr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.beambox.app.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Downloads a model while the app is in the background. Whisper weights run from
 * 32 MB to over half a gigabyte; a plain coroutine would be killed as soon as the
 * user switched away, leaving a part-file and no explanation.
 */
class ModelDownloadService : Service() {

    companion object {
        const val EXTRA_MODEL_ID = "model_id"
        private const val CHANNEL = "model_download"
        private const val NOTIFICATION_ID = 42
    }

    private val scope = CoroutineScope(SupervisorJob())
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Model downloads", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Progress while a speech model downloads" },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val model = WhisperModel.entries
            .firstOrNull { it.id == intent?.getStringExtra(EXTRA_MODEL_ID) }
            ?: run { stopSelf(); return START_NOT_STICKY }

        startForegroundCompat(notification(model, 0f))

        // ModelDownloader serializes starts. Keep this defensive guard so an
        // unexpected duplicate intent cannot silently cancel a large transfer.
        if (job?.isActive == true) {
            ModelDownloader.publish(
                model, DownloadState.Failed("Another model download is already running"),
            )
            return START_NOT_STICKY
        }
        job = scope.launch {
            val store = ModelStore(applicationContext)
            var lastShown = 0L
            store.download(model) { got, total ->
                ModelDownloader.publish(model, DownloadState.Downloading(got, total))
                // Notification updates are rate-limited; the system drops them if
                // posted faster than a few per second anyway.
                val now = System.currentTimeMillis()
                if (now - lastShown > 500) {
                    lastShown = now
                    val frac = if (total > 0) got.toFloat() / total else 0f
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, notification(model, frac))
                }
            }.fold(
                onSuccess = { ModelDownloader.publish(model, DownloadState.Present) },
                onFailure = {
                    ModelDownloader.publish(
                        model, DownloadState.Failed(it.message ?: "Download failed"),
                    )
                },
            )
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun notification(model: WhisperModel, frac: Float): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Downloading ${model.label} model")
            .setContentText("${(frac * 100).toInt()}%  ·  ${model.totalBytes / 1_000_000} MB")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setProgress(100, (frac * 100).toInt(), frac <= 0f)
            .setOngoing(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        // A cancelled transfer must not look finished; ModelStore removes the
        // .part file, and anything still marked Downloading is now stale.
        WhisperModel.entries.forEach { m ->
            if (ModelDownloader.stateOf(m) is DownloadState.Downloading) {
                ModelDownloader.publish(m, DownloadState.Absent)
            }
        }
        scope.cancel()
        super.onDestroy()
    }
}
