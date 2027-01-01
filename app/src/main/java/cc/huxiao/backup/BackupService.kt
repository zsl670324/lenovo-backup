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
import android.os.PowerManager
import android.net.wifi.WifiManager
import androidx.core.app.NotificationCompat

/**
 * 备份/恢复前台服务（v1.4.4 备份，v1.4.5 恢复复用）：长任务（10GB 打包/加密/
 * 解密/解压/批量安装/媒体恢复）切后台、息屏时进程不被系统回收。
 * 通知显示当前阶段/文件名与进度，带取消按钮；完成/失败另发结果通知。
 * 逻辑仍在 MainViewModel 协程里，本服务只负责保活+通知。
 * 备份与恢复互斥（ViewModel 守卫），同一时刻只有一个任务占用本服务。
 */
class BackupService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private fun acquireLocks() {
        runCatching {
            if (wakeLock?.isHeld != true) {
                wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "huxiao:backup")
                    .apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
            }
        }
        runCatching {
            if (wifiLock?.isHeld != true) {
                @Suppress("DEPRECATION")
                wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "huxiao:backup")
                    .apply { setReferenceCounted(false); acquire() }
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wakeLock = null; wifiLock = null
    }

    override fun onDestroy() { releaseLocks(); super.onDestroy() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            onCancel?.invoke()
            return START_NOT_STICKY
        }
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "正在备份…"
        val percent = intent?.getIntExtra(EXTRA_PERCENT, 0) ?: 0
        intent?.getStringExtra(EXTRA_TITLE)?.let { currentTitle = it }
        intent?.getStringExtra(EXTRA_CANCEL_LABEL)?.let { currentCancelLabel = it }
        acquireLocks()
        val notif = buildNotification(this, text, percent)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        return START_NOT_STICKY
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
        @Volatile private var lastPercent = -1
        // 当前任务标题/取消文案：update 直发通知时复用，单一数据源
        @Volatile private var currentTitle = "一键备份"
        @Volatile private var currentCancelLabel = "取消备份"
        // 任务是否进行中：stop 后 update 不再重发通知，防完成通知被进度通知复活
        @Volatile private var running = false

        private fun buildNotification(ctx: Context, text: String, percent: Int): Notification {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "备份/恢复进度", NotificationManager.IMPORTANCE_LOW))
            val openIntent = PendingIntent.getActivity(ctx, 0,
                Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val cancelIntent = PendingIntent.getService(ctx, 1,
                Intent(ctx, BackupService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            return NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(currentTitle)
                .setContentText(text)
                .setProgress(100, percent.coerceIn(0, 100), percent <= 0)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openIntent)
                .addAction(0, currentCancelLabel, cancelIntent)
                .build()
        }

        fun start(ctx: Context, title: String = "一键备份",
                  text: String = "正在备份…", cancelLabel: String = "取消备份") {
            lastUpdateAt = 0L
            lastPercent = -1
            currentTitle = title
            currentCancelLabel = cancelLabel
            running = true
            runCatching {
                ctx.startForegroundService(Intent(ctx, BackupService::class.java)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_TEXT, text)
                    .putExtra(EXTRA_CANCEL_LABEL, cancelLabel))
            }
        }

        /**
         * 更新前台通知（v1.5.6）：直接 NotificationManager.notify 同一 ID，
         * 不再 startService 发 Intent——App 切后台后 startService 受后台启动
         * 限制、异常被吞，通知进度冻结、打开 App 才同步（手动上传实测）。
         * 节流：距上次 <500ms 且百分比变化 <1 且非 0/100 时跳过。
         */
        fun update(ctx: Context, text: String, percent: Int,
                   title: String? = null, cancelLabel: String? = null) {
            if (!running) return
            title?.let { currentTitle = it }
            cancelLabel?.let { currentCancelLabel = it }
            val now = System.currentTimeMillis()
            val p = percent.coerceIn(0, 100)
            if (now - lastUpdateAt < 500 && kotlin.math.abs(p - lastPercent) < 1
                && p != 0 && p != 100) return
            lastUpdateAt = now
            lastPercent = p
            runCatching {
                ctx.getSystemService(NotificationManager::class.java)
                    .notify(NOTIF_ID, buildNotification(ctx, text, p))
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
            running = false
            // v1.5.6 起进度通知由 NotificationManager.notify 直发，已与前台服务
            // 解绑，stopService 不再连带移除它——完成/失败/取消后通知残留带
            // 取消按钮（2026-12-31 真机）。必须显式 cancel 掉进度通知。
            runCatching {
                ctx.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
            }
            runCatching { ctx.stopService(Intent(ctx, BackupService::class.java)) }
        }
    }
}
