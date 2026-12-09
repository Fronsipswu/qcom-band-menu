package dev.qcom.bandmenu

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps the process running while replay is on, so the Network page keeps
 * polling and recording with the app in the background. It does no work of
 * its own: the poller lives in [DaemonHolder]. Closing the app (Back, or
 * swiping it away) stops it.
 */
class ReplayService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val languageContext = AppLanguage.wrap(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, languageContext.getString(R.string.display_notification_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_replay)
            .setContentTitle(languageContext.getString(R.string.display_notification_title))
            .setContentText(languageContext.getString(R.string.display_notification_text))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        // Android 10-13 don't know the specialUse type (Android 10 rejects it).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else
            startForeground(1, n)
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopSelf()
    }

    companion object {
        private const val TAG = "ReplayService"
        private const val CHANNEL = "replay"

        fun start(context: Context): Boolean = runCatching {
            context.startForegroundService(Intent(context, ReplayService::class.java))
            true
        }.onFailure { e ->
            // On Android 12+, ForegroundServiceStartNotAllowedException can be
            // thrown if a preference emission races backgrounding/finishing.
            AppLog.w(TAG, "Could not start ReplayService", e)
        }.getOrDefault(false)

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, ReplayService::class.java))
            }.onFailure { e ->
                AppLog.w(TAG, "Could not stop ReplayService", e)
            }
        }
    }
}
