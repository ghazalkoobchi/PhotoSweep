package com.duplioclean.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat

/** Keeps Android's process priority elevated while a user-requested storage scan runs. */
class GalleryScanService : Service() {
    override fun onCreate() {
        super.onCreate()
        val localizedContext = AppLocale.wrap(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, localizedContext.getString(R.string.scan_notification_channel), NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_PROGRESS -> updateProgress(
                intent.getIntExtra(EXTRA_DONE, 0),
                intent.getIntExtra(EXTRA_TOTAL, 0),
                intent.getBooleanExtra(EXTRA_IS_FILES, false)
            )
            else -> startForegroundScan()
        }
        return START_NOT_STICKY
    }

    private fun startForegroundScan() {
        val localizedContext = AppLocale.wrap(this)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(localizedContext.getString(R.string.notification_preparing), 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    private fun updateProgress(done: Int, total: Int, isFiles: Boolean) {
        val localizedContext = AppLocale.wrap(this)
        val text = when {
            total > 0 && isFiles -> localizedContext.getString(R.string.files_hashing_status, done, total)
            total > 0 -> localizedContext.getString(R.string.notification_scanning, done, total)
            isFiles -> localizedContext.getString(R.string.files_listing_status)
            else -> localizedContext.getString(R.string.notification_listing)
        }
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text, done, total))
    }

    private fun buildNotification(text: String, done: Int, total: Int): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        builder.setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (total > 0) builder.setProgress(total, done.coerceIn(0, total), false) else builder.setProgress(0, 0, true)
        return builder.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_PROGRESS = "com.duplioclean.app.action.SCAN_PROGRESS"
        const val ACTION_STOP = "com.duplioclean.app.action.STOP_SCAN_NOTIFICATION"
        const val EXTRA_DONE = "done"
        const val EXTRA_TOTAL = "total"
        const val EXTRA_IS_FILES = "is_files"
        private const val CHANNEL_ID = "gallery_scan"
        private const val NOTIFICATION_ID = 2401
    }
}
