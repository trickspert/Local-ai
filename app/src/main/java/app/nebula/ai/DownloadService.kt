package app.nebula.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock

/**
 * Keeps model downloads alive while the app is in the background or the screen is off:
 * foreground service + partial wake lock + high-performance Wi-Fi lock, with a progress notification.
 */
class DownloadService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var lastNotify = 0L
    private val listener: (Downloads.Progress) -> Unit = { onProgress(it) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, getString(R.string.dl_channel), NotificationManager.IMPORTANCE_LOW))
        startForeground(ID, build("Preparing download…", 0, 0, true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nebula:download")
            .apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        @Suppress("DEPRECATION")
        wifi = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "nebula:download").apply { setReferenceCounted(false); acquire() }
        Downloads.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) Downloads.active().forEach { Downloads.cancel(it.id) }
        if (Downloads.active().isEmpty()) stopSelf()
        return START_NOT_STICKY
    }

    private fun onProgress(p: Downloads.Progress) {
        val active = Downloads.active()
        if (active.isEmpty()) { stopSelf(); return }
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotify < 1000 && p.state != "done") return
        lastNotify = now
        val a = active.first()
        val pct = if (a.total > 0) (a.done * 1000 / a.total).toInt() else 0
        val more = if (active.size > 1) " (+${active.size - 1} more)" else ""
        val text = if (a.total > 0) "${Downloads.fmt(a.done)} / ${Downloads.fmt(a.total)} · ${Downloads.fmt(a.speed.toLong())}/s$more" else "Starting…"
        getSystemService(NotificationManager::class.java).notify(ID, build("${a.name}$more", pct, 1000, a.total <= 0, text))
    }

    private fun build(title: String, progress: Int, max: Int, indeterminate: Boolean, text: String? = null): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text ?: "Downloading model")
            .setProgress(max, progress, indeterminate)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Pause", cancel).build())
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        Downloads.removeListener(listener)
        runCatching { wake?.release() }; runCatching { wifi?.release() }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {   // Android 15 dataSync time limit
        Downloads.active().forEach { Downloads.cancel(it.id) }   // pieces stay saved; tap again to resume
        stopSelf()
    }

    companion object {
        private const val CH = "downloads"
        private const val ID = 42
        private const val ACTION_CANCEL = "app.nebula.ai.CANCEL_ALL"

        fun ensureRunning(ctx: Context) {
            runCatching { ctx.startForegroundService(Intent(ctx, DownloadService::class.java)) }
        }
        fun refresh(ctx: Context) {
            if (Downloads.active().isEmpty()) runCatching { ctx.startService(Intent(ctx, DownloadService::class.java)) }
        }
    }
}
