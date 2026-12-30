package cc.huxiao.backup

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
import androidx.core.app.NotificationCompat

/**
 * 备份前台服务（v1.4.4）：长备份（10GB 打包/加密）切后台、息屏时
 * 进程不被系统回收。通知显示当前阶段/文件名与进度，带取消按钮。
 * 备份逻辑仍在 MainViewModel 协程里，本服务只负责保活+通知。
 */
class BackupService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            onCancel?.invoke()
            return START_NOT_STICKY
        }
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "正在备份…"
        val percent = intent?.getIntExtra(EXTRA_PERCENT, 0) ?: 0
        val notif = buildNotification(text, percent)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(text: String, percent: Int): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL_ID, "备份进度", NotificationManager.IMPORTANCE_LOW))
        val openIntent = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val cancelIntent = PendingIntent.getService(this, 1,
            Intent(this, BackupService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("一键备份")
            .setContentText(text)
            .setProgress(100, percent.coerceIn(0, 100), percent <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "取消备份", cancelIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "backup_progress"
        private const val NOTIF_ID = 1001
        private const val ACTION_CANCEL = "cc.huxiao.backup.ACTION_CANCEL_BACKUP"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_PERCENT = "percent"
        @Volatile var onCancel: (() -> Unit)? = null
        @Volatile private var lastUpdateAt = 0L

        fun start(ctx: Context) {
            runCatching {
                ctx.startForegroundService(Intent(ctx, BackupService::class.java)
                    .putExtra(EXTRA_TEXT, "正在备份…"))
            }
        }

        /** 节流 1 秒更新通知，避免打包小文件时频繁刷新 */
        fun update(ctx: Context, text: String, percent: Int) {
            val now = System.currentTimeMillis()
            if (now - lastUpdateAt < 1000) return
            lastUpdateAt = now
            runCatching {
                ctx.startService(Intent(ctx, BackupService::class.java)
                    .putExtra(EXTRA_TEXT, text).putExtra(EXTRA_PERCENT, percent))
            }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, BackupService::class.java)) }
        }
    }
}
