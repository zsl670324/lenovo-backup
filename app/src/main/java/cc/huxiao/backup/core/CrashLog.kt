package cc.huxiao.backup.core

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃日志 + 备份面包屑（v1.4.4，定位 10GB 打包闪退）：
 * - 未捕获异常堆栈写 filesDir/crash_log.txt，下次启动设置页可查看/复制。
 * - 备份进行中把当前阶段/文件名写 filesDir/backup_breadcrumb.txt，
 *   正常结束/失败/取消时清除。若进程被系统杀掉（LMK/后台限制，异常处理器抓不到），
 *   下次启动能看到「上次备份中断于哪个文件」。
 */
object CrashLog {
    private const val CRASH_FILE = "crash_log.txt"
    private const val BREADCRUMB_FILE = "backup_breadcrumb.txt"
    private const val MAX_CRASH_BYTES = 256 * 1024
    @Volatile private var installed = false
    @Volatile private var lastBreadcrumbAt = 0L

    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val appCtx = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching { appendCrash(appCtx, thread, e) }
            previous?.uncaughtException(thread, e)
        }
    }

    private fun ts(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    fun appendCrash(ctx: Context, thread: Thread, e: Throwable) {
        val sw = StringWriter()
        e.printStackTrace(PrintWriter(sw))
        val f = File(ctx.filesDir, CRASH_FILE)
        if (f.exists() && f.length() > MAX_CRASH_BYTES) f.delete() // 防无限增长
        f.appendText("\n===== ${ts()} 线程 ${thread.name} =====\n$sw")
    }

    fun readCrashLog(ctx: Context): String = runCatching {
        val f = File(ctx.filesDir, CRASH_FILE)
        if (f.exists()) f.readText().takeLast(MAX_CRASH_BYTES) else ""
    }.getOrDefault("")

    fun clearCrashLog(ctx: Context) {
        runCatching { File(ctx.filesDir, CRASH_FILE).delete() }
    }

    /** 记录备份当前阶段/文件；节流 1 秒，避免小文件多时频繁写盘 */
    fun breadcrumb(ctx: Context, text: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastBreadcrumbAt < 1000) return
        lastBreadcrumbAt = now
        runCatching {
            File(ctx.filesDir, BREADCRUMB_FILE).writeText("${ts()} $text")
        }
    }

    fun readBreadcrumb(ctx: Context): String = runCatching {
        val f = File(ctx.filesDir, BREADCRUMB_FILE)
        if (f.exists()) f.readText().trim() else ""
    }.getOrDefault("")

    fun clearBreadcrumb(ctx: Context) {
        runCatching { File(ctx.filesDir, BREADCRUMB_FILE).delete() }
    }
}
