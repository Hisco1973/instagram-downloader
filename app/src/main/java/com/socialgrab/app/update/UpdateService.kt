package com.socialgrab.app.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.socialgrab.app.MainActivity
import com.socialgrab.app.core.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * v1.2.3 (richiesta di Ale): il download dell'aggiornamento vive qui, in un
 * foreground service dataSync, non piu' in una coroutine dell'activity.
 * - sopravvive al background: Android non puo' ammazzarlo (era la causa del
 *   download che spariva appena mettevi l'app in background)
 * - notifica persistente con la percentuale (visibile anche fuori dall'app)
 * - l'app resta USABILE mentre scarica: in alto compare solo la barra
 */
class UpdateService : Service() {

    companion object {
        const val EXTRA_URL = "url"
        const val CHANNEL_UPDATES = "updates"
        private const val NOTIF_ID = 4242

        fun start(context: Context, url: String) {
            UpdateBus.download.value = UpdateBus.DownloadState(0)
            val intent = Intent(context, UpdateService::class.java).putExtra(EXTRA_URL, url)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            UpdateBus.download.value = null
            context.stopService(Intent(context, UpdateService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_UPDATES,
                    "Aggiornamenti dell'app",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "Avanzamento del download degli aggiornamenti" }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val url = intent?.getStringExtra(EXTRA_URL)
        if (url.isNullOrBlank()) {
            UpdateBus.download.value = null
            stopSelf()
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notifica(0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notifica(0))
        }
        AppLogger.log("UPDATE", "Download aggiornamento partito (foreground service)")
        scope.launch {
            val file = UpdateChecker.downloadApkToCache(applicationContext, url) { pct, done, total ->
                UpdateBus.download.value = UpdateBus.DownloadState(pct, done, total)
                runCatching { notificaAggiornata(pct, done, total) }
            }
            if (file == null) {
                AppLogger.log("UPDATE", "Download aggiornamento NON riuscito")
                UpdateBus.download.value = null
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(
                        applicationContext,
                        "Download dell'aggiornamento non riuscito, riprova",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
                stopSelf()
                return@launch
            }
            AppLogger.log("UPDATE", "APK scaricato: lancio l'installazione")
            // dentro: chiude lavori e notifiche e killo il processo (come sempre)
            UpdateChecker.launchInstaller(applicationContext, file)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notifica(progress: Int, doneBytes: Long = 0L, totalBytes: Long = 0L): android.app.Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_UPDATES)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Aggiornamento SocialGrab")
            // v1.2.26 (richiesta di Ale): "10% di 300 MB", non solo la
            // percentuale
            .setContentText(
                if (totalBytes > 0L) "Scarico l'aggiornamento... $progress% di ${totalBytes / 1048576L} MB"
                else "Scarico l'aggiornamento... $progress%"
            )
            .setProgress(100, progress, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    private fun notificaAggiornata(progress: Int, doneBytes: Long, totalBytes: Long) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, notifica(progress, doneBytes, totalBytes))
    }
}
