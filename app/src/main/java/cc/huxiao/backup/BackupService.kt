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
 * 备份/恢复前台服务（v1.4.4 备份，v1.4.5 恢复复用）：长任务（10GB 打包/加密/
 * 解密/解压/批量安装/媒体恢复）切后台、息屏时进程不被系统回收。
 * 通知显示当前阶段/文件名与进度，带取消按钮；完成/失败另发结果通知。
 * 逻辑仍在 MainViewModel 协程里，本服务只负责保活+通知。
 * 备份与恢复互斥（ViewModel 守卫），同一时刻只有一个任务占用本服务。
 */
class BackupService : Service() {
    private var title = "一键备份"
    private var cancelLabel = "取消备份"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            onCancel?.invoke()
            return START_NOT_STICKY
        }
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "正在备份…"
        val percent = intent?.getIntExtra(EXTRA_PERCENT, 0) ?: 0
        intent?.getStringExtra(EXTRA_TITLE)?.let { title = it }
        intent?.getStringExtra(EXTRA_CANCEL_LABEL)?.let { cancelLabel = it }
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
            CHANNEL_ID, "备份/恢复进度", NotificationManager.IMPORTANCE_LOW))
        val openIntent = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val cancelIntent = PendingIntent.getService(this, 1,
            Intent(this, BackupService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, percent.coerceIn(0, 100), percent <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, cancelLabel, cancelIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "backup_progress"
        private const val NOTIF_ID = 1001
        private const val ACTION_CANCEL = "cc.huxiao.backup.ACTION_CANCEL_BACKUP"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_PERCENT = "percent"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_CANCEL_LABEL = "cancel_label"
        private const val RESULT_CHANNEL_ID = "task_result"
        private const val RESULT_NOTIF_ID = 1002
        @Volatile var onCancel: (() -> Unit)? = null
        @Volatile private var lastUpdateAt = 0L

        fun start(ctx: Context, title: String = "一键备份",
                  text: String = "正在备份…", cancelLabel: String = "取消备份") {
            lastUpdateAt = 0L
            runCatching {
                ctx.startForegroundService(Intent(ctx, BackupService::class.java)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_TEXT, text)
                    .putExtra(EXTRA_CANCEL_LABEL, cancelLabel))
            }
        }

        /** 节流 1 秒更新通知，避免打包小文件时频繁刷新 */
        fun update(ctx: Context, text: String, percent: Int,
                   title: String? = null, cancelLabel: String? = null) {
            val now = System.currentTimeMillis()
            if (now - lastUpdateAt < 1000) return
            lastUpdateAt = now
            runCatching {
                ctx.startService(Intent(ctx, BackupService::class.java)
                    .putExtra(EXTRA_TEXT, text).putExtra(EXTRA_PERCENT, percent)
                    .apply {
                        title?.let { putExtra(EXTRA_TITLE, it) }
                        cancelLabel?.let { putExtra(EXTRA_CANCEL_LABEL, it) }
                    })
            }
        }

        /** 完成/失败结果通知（可点开 App，自动消失）；前台进度通知由 stop 移除 */
        fun showResult(ctx: Context, title: String, text: String) {
            runCatching {
                val nm = ctx.getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(NotificationChannel(
                    RESULT_CHANNEL_ID, "备份/恢复结果", NotificationManager.IMPORTANCE_DEFAULT))
                val openIntent = PendingIntent.getActivity(ctx, 2,
                    Intent(ctx, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                nm.notify(RESULT_NOTIF_ID, NotificationCompat.Builder(ctx, RESULT_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .setContentIntent(openIntent)
                    .build())
            }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, BackupService::class.java)) }
        }
    }
}
