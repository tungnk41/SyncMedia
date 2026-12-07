package com.appx.syncmedia

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.annotation.RequiresPermission
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SyncForegroundService : Service(), FileSyncer.SyncProgressListener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fileSyncer = FileSyncer()

    private var sourceName: String = "source"
    private var destName: String = "destination"
    private var isFlush: Boolean = false

    @RequiresPermission(Manifest.permission.POST_NOTIFICATIONS)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isServiceRunning = true
        createNotificationChannel()

        val sourceUriString = intent?.getStringExtra(EXTRA_SOURCE_URI)
        val destUriString = intent?.getStringExtra(EXTRA_DEST_URI)
        isFlush = intent?.getBooleanExtra(EXTRA_FLUSH, false) ?: false

        if (sourceUriString.isNullOrEmpty() || destUriString.isNullOrEmpty()) {
            notifyFailure("Invalid source or destination folder")
            stopSelf()
            return START_NOT_STICKY
        }

        startAsForeground(buildProgressNotification(0, 0, 0))
        sendSyncStartedBroadcast()

        serviceScope.launch {
            try {
                val sourceUri = Uri.parse(sourceUriString)
                val destUri = Uri.parse(destUriString)
                val sourceDir = DocumentFile.fromTreeUri(this@SyncForegroundService, sourceUri)
                val destDir = DocumentFile.fromTreeUri(this@SyncForegroundService, destUri)

                if (sourceDir == null || destDir == null) {
                    notifyFailure("Cannot access selected folders")
                    stopSelf()
                    return@launch
                }

                sourceName = sourceDir.name ?: "source"
                destName = destDir.name ?: "destination"

                fileSyncer.sync(this@SyncForegroundService, sourceDir, destDir, this@SyncForegroundService, isFlush)
            } catch (e: Exception) {
                Log.e(TAG, "Sync failed", e)
                notifyFailure(e.message ?: "Unknown sync error")
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    @RequiresPermission(Manifest.permission.POST_NOTIFICATIONS)
    override fun onProgressUpdate(progress: Int, current: Int, total: Int) {
        NotificationManagerCompat.from(this).notify(
            NOTIFICATION_PROGRESS_ID,
            buildProgressNotification(progress, current, total)
        )
        sendProgressBroadcast(progress, current, total)
    }

    @RequiresPermission(Manifest.permission.POST_NOTIFICATIONS)
    override fun onSyncComplete(synced: Int, total: Int) {
        serviceScope.launch(Dispatchers.Main) {
            val message = if (synced == total) {
                "Sync complete! $total files have been copied to $destName"
            } else {
                "Sync finished. $synced of $total files were copied to $destName"
            }
            Toast.makeText(this@SyncForegroundService, message, Toast.LENGTH_LONG).show()
        }
        val completeNotification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Sync complete")
            .setContentText("Synced $synced of $total files from $sourceName to $destName")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(createMainActivityPendingIntent())
            .build()

        NotificationManagerCompat.from(this).notify(NOTIFICATION_COMPLETE_ID, completeNotification)
        sendSyncCompleteBroadcast(synced, total)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun sendProgressBroadcast(progress: Int, current: Int, total: Int) {
        val intent = Intent(ACTION_SYNC_PROGRESS).apply {
            setPackage(packageName)
            putExtra(EXTRA_PROGRESS, progress)
            putExtra(EXTRA_CURRENT, current)
            putExtra(EXTRA_TOTAL, total)
        }
        sendBroadcast(intent)
    }

    private fun sendSyncCompleteBroadcast(synced: Int, total: Int) {
        val intent = Intent(ACTION_SYNC_COMPLETE).apply {
            setPackage(packageName)
            putExtra(EXTRA_SYNCED, synced)
            putExtra(EXTRA_TOTAL, total)
        }
        sendBroadcast(intent)
    }

    private fun sendSyncStartedBroadcast() {
        val intent = Intent(ACTION_SYNC_STARTED).apply {
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        isServiceRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startAsForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_PROGRESS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_PROGRESS_ID, notification)
        }
    }

    private fun buildProgressNotification(progress: Int, current: Int, total: Int): Notification {
        val contentText = if (total > 0) {
            "Synchronizing files... $current/$total ($progress%)"
        } else {
            "Synchronizing files... $progress%"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(if (isFlush) "Flush sync in progress" else "Sync in progress")
            .setContentText(contentText)
            .setProgress(100, progress.coerceIn(0, 100), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(createMainActivityPendingIntent())
            .build()
    }

    @RequiresPermission(Manifest.permission.POST_NOTIFICATIONS)
    private fun notifyFailure(message: String) {
        serviceScope.launch(Dispatchers.Main) {
            Toast.makeText(this@SyncForegroundService, "Sync failed: $message", Toast.LENGTH_LONG).show()
        }
        val failedNotification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Sync failed")
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(createMainActivityPendingIntent())
            .build()

        NotificationManagerCompat.from(this).notify(NOTIFICATION_COMPLETE_ID, failedNotification)
        sendSyncCompleteBroadcast(0, 0)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun createMainActivityPendingIntent(): PendingIntent {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        return PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }

        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sync status",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows file synchronization progress and results"
        }

        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "SyncForegroundService"
        private const val CHANNEL_ID = "sync_status_channel"
        private const val NOTIFICATION_PROGRESS_ID = 1001
        private const val NOTIFICATION_COMPLETE_ID = 1002

        private const val EXTRA_SOURCE_URI = "extra_source_uri"
        private const val EXTRA_DEST_URI = "extra_dest_uri"
        private const val EXTRA_FLUSH = "extra_flush"

        fun createStartIntent(context: Context, sourceUri: Uri, destUri: Uri, flush: Boolean = false): Intent {
            return Intent(context, SyncForegroundService::class.java).apply {
                putExtra(EXTRA_SOURCE_URI, sourceUri.toString())
                putExtra(EXTRA_DEST_URI, destUri.toString())
                putExtra(EXTRA_FLUSH, flush)
            }
        }

        const val ACTION_SYNC_PROGRESS = "com.appx.syncmedia.ACTION_SYNC_PROGRESS"
        const val ACTION_SYNC_COMPLETE = "com.appx.syncmedia.ACTION_SYNC_COMPLETE"
        const val ACTION_SYNC_STARTED = "com.appx.syncmedia.ACTION_SYNC_STARTED"

        const val EXTRA_PROGRESS = "extra_progress"
        const val EXTRA_CURRENT = "extra_current"
        const val EXTRA_TOTAL = "extra_total"
        const val EXTRA_SYNCED = "extra_synced"

        @Volatile
        var isServiceRunning = false
    }
}

private object ServiceInfoCompat {
    const val FOREGROUND_SERVICE_TYPE_DATA_SYNC = 0x00000001
}
