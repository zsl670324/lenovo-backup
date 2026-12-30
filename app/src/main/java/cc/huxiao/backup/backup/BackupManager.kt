package cc.huxiao.backup.backup

import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.content.ContentValues
import cc.huxiao.backup.core.BackupEngine
import cc.huxiao.backup.core.BackupSelection
import cc.huxiao.backup.core.EngineMode
import cc.huxiao.backup.core.HashUtil
import cc.huxiao.backup.core.ItemManifest
import cc.huxiao.backup.core.ZipUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 本次 MVP：无 root 引擎（第①档） */
class RootlessEngine(private val ctx: Context) : BackupEngine {
    override val mode = EngineMode.ROOTLESS
    override suspend fun backupApk(sel: BackupSelection, outDir: File,
                                   onAppProgress: ((done: Int, total: Int) -> Unit)?) = runCatching {
        val item = ItemManifest("apk", true, "", 0)
        val apps = ApkBackup.listAllApps(ctx).filter { it.pkg in sel.apkPkgs }
        val apkDir = File(outDir, "apk").apply { mkdirs() }
        onAppProgress?.invoke(0, apps.size)
        for ((index, app) in apps.withIndex()) {
            val r = ApkBackup.export(ctx, app, apkDir)
            if (r.ok) { for (i in 0 until r.entries.length()) item.add(r.entries.getJSONObject(i)) } else item.fail("应用 ${app.label} 导出失败")
            onAppProgress?.invoke(index + 1, apps.size)
        }
        if (item.ok) item.detail = "已导出 ${apps.size} 个应用（含 split APK）"
        item
    }.getOrElse { if (it is CancellationException) throw it; ItemManifest("apk", false, "APK 备份失败: ${it.message}", 0) }

    override suspend fun backupContacts(outDir: File) = runCatching {
        ContactsBackup.export(ctx, outDir)
    }.getOrElse { if (it is CancellationException) throw it; ItemManifest("contacts", false, "通讯录备份失败: ${it.message}", 0) }

    override suspend fun backupCallLog(outDir: File) = runCatching {
        CallLogBackup.export(ctx, outDir)
    }.getOrElse { if (it is CancellationException) throw it; ItemManifest("calllog", false, "通话记录备份失败: ${it.message}", 0) }

    override suspend fun backupMedia(outDir: File, sel: BackupSelection) = runCatching {
        MediaBackup.export(ctx, outDir, sel.mediaTreeUris)
    }.getOrElse { if (it is CancellationException) throw it; ItemManifest("media", false, "媒体备份失败: ${it.message}", 0) }
}

data class BackupOutcome(val zipName: String, val zipSize: Long, val zipSha256: String,
                         val items: List<ItemManifest>, val completedAtMillis: Long)

object BackupManager {

    data class LastBackup(val time: String, val name: String, val size: Long)

    /** 在 cacheDir/backup/<ts> 打包，再写入 Downloads/HuxiaoBackup/<ts>.zip */
    suspend fun runBackup(ctx: Context, engine: BackupEngine, sel: BackupSelection,
                  onProgress: (text: String, percent: Int) -> Unit): BackupOutcome {
        // 百分比按阶段加权：勾选的每个类别 + 打包 Zip + 写入下载目录，共 totalSteps 步
        val categoryCount = listOf(sel.includeApk, sel.includeContacts,
            sel.includeCallLog, sel.includeMedia).count { it }
        val totalSteps = categoryCount + 2
        var completedSteps = 0
        var lastPercent = 0
        val job = currentCoroutineContext()[Job]
        fun report(text: String, stepFraction: Float = 0f) {
            if (job?.isActive == false) throw CancellationException("备份已取消") // 取消检查点
            val percent = (((completedSteps + stepFraction) * 100f) / totalSteps)
                .toInt().coerceIn(0, 100)
            lastPercent = maxOf(lastPercent, percent) // 只增不减
            onProgress(text, lastPercent)
        }
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        // 清理历史残留（旧 ts 目录与旧打包 zip），避免缓存越积越大
        File(ctx.cacheDir, "backup").deleteRecursively()
        val stage = File(ctx.cacheDir, "backup/$ts").apply { mkdirs() }
        val zip = File(ctx.cacheDir, "backup/huxiao-backup-$ts.zip")
        try {
        val items = mutableListOf<ItemManifest>()
        if (sel.includeApk) {
            report("备份应用 APK…")
            items += engine.backupApk(sel, stage) { done, total ->
                report("备份应用 APK（$done/$total）…",
                    if (total > 0) done.toFloat() / total else 1f)
            }
            completedSteps++
        }
        if (sel.includeContacts) { report("导出通讯录…"); items += engine.backupContacts(stage); completedSteps++ }
        if (sel.includeCallLog) { report("导出通话记录…"); items += engine.backupCallLog(stage); completedSteps++ }
        if (sel.includeMedia) { report("备份照片/视频/下载文件…"); items += engine.backupMedia(stage, sel); completedSteps++ }

        val manifest = JSONObject()
            .put("app", "虎啸备份")
            .put("app_version", "1.3.1")
            .put("backup_mode", engine.mode.name)
            .put("created_at", ts)
            .put("device", JSONObject()
                .put("model", Build.MODEL)
                .put("manufacturer", Build.MANUFACTURER)
                .put("android_version", Build.VERSION.RELEASE)
                .put("sdk_int", Build.VERSION.SDK_INT))
            .put("items", JSONArray(items.map { it.toJson() }))
        File(stage, "manifest.json").writeText(manifest.toString(2))

        report("打包 Zip…")
        ZipUtil.zipDir(stage, zip)
        completedSteps++

        report("写入下载目录…")
        val name = "huxiao-backup-$ts.zip"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/HuxiaoBackup")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("无法写入 Download 目录")
        ctx.contentResolver.openOutputStream(uri)?.use { out ->
            zip.inputStream().use { inp -> inp.copyTo(out) }
        }
        val completedAt = System.currentTimeMillis() // 写入完成时刻，状态卡/恢复页共用
        val size = zip.length()
        val sha = HashUtil.sha256(zip)
        completedSteps++
        report("备份完成")
        return BackupOutcome(name, size, sha, items, completedAt)
        } finally {
            // 成功/失败/中断都清理 stage 与打包 zip，缓存不残留
            stage.deleteRecursively()
            zip.delete()
        }
    }
}
