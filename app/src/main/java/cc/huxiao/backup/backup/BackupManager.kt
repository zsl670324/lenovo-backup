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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 本次 MVP：无 root 引擎（第①档） */
class RootlessEngine(private val ctx: Context) : BackupEngine {
    override val mode = EngineMode.ROOTLESS
    override suspend fun backupApk(sel: BackupSelection, outDir: File) = runCatching {
        val item = ItemManifest("apk", true, "", 0)
        val apps = ApkBackup.listThirdPartyApps(ctx).filter { it.pkg in sel.apkPkgs }
        val apkDir = File(outDir, "apk").apply { mkdirs() }
        for (app in apps) {
            val r = ApkBackup.export(ctx, app, apkDir)
            if (r.ok) { for (i in 0 until r.entries.length()) item.add(r.entries.getJSONObject(i)) } else item.fail("应用 ${app.label} 导出失败")
        }
        if (item.ok) item.detail = "已导出 ${apps.size} 个应用（含 split APK）"
        item
    }.getOrElse { ItemManifest("apk", false, "APK 备份失败: ${it.message}", 0) }

    override suspend fun backupContacts(outDir: File) = runCatching {
        ContactsBackup.export(ctx, outDir)
    }.getOrElse { ItemManifest("contacts", false, "通讯录备份失败: ${it.message}", 0) }

    override suspend fun backupCallLog(outDir: File) = runCatching {
        CallLogBackup.export(ctx, outDir)
    }.getOrElse { ItemManifest("calllog", false, "通话记录备份失败: ${it.message}", 0) }

    override suspend fun backupSms(outDir: File) = runCatching {
        SmsBackup.export(ctx, outDir)
    }.getOrElse { ItemManifest("sms", false, "短信备份失败: ${it.message}", 0) }

    override suspend fun backupMedia(outDir: File, sel: BackupSelection) = runCatching {
        MediaBackup.export(ctx, outDir, sel.mediaTreeUris)
    }.getOrElse { ItemManifest("media", false, "媒体备份失败: ${it.message}", 0) }
}

data class BackupOutcome(val zipName: String, val zipSize: Long, val zipSha256: String,
                         val items: List<ItemManifest>)

object BackupManager {

    data class LastBackup(val time: String, val name: String, val size: Long)

    /** 在 cacheDir/backup/<ts> 打包，再写入 Downloads/HuxiaoBackup/<ts>.zip */
    suspend fun runBackup(ctx: Context, engine: BackupEngine, sel: BackupSelection,
                  onProgress: (String) -> Unit): BackupOutcome {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val stage = File(ctx.cacheDir, "backup/$ts").apply { mkdirs() }
        val items = mutableListOf<ItemManifest>()
        if (sel.includeApk) { onProgress("备份应用 APK…"); items += engine.backupApk(sel, stage) }
        if (sel.includeContacts) { onProgress("导出通讯录…"); items += engine.backupContacts(stage) }
        if (sel.includeCallLog) { onProgress("导出通话记录…"); items += engine.backupCallLog(stage) }
        if (sel.includeSms) { onProgress("导出短信…"); items += engine.backupSms(stage) }
        if (sel.includeMedia) { onProgress("备份照片/视频/下载文件…"); items += engine.backupMedia(stage, sel) }

        val manifest = JSONObject()
            .put("app", "虎啸备份")
            .put("app_version", "1.0.0")
            .put("backup_mode", engine.mode.name)
            .put("created_at", ts)
            .put("device", JSONObject()
                .put("model", Build.MODEL)
                .put("manufacturer", Build.MANUFACTURER)
                .put("android_version", Build.VERSION.RELEASE)
                .put("sdk_int", Build.VERSION.SDK_INT))
            .put("items", JSONArray(items.map { it.toJson() }))
        File(stage, "manifest.json").writeText(manifest.toString(2))

        onProgress("打包 Zip…")
        val zip = File(ctx.cacheDir, "backup/huxiao-backup-$ts.zip")
        ZipUtil.zipDir(stage, zip)

        onProgress("写入下载目录…")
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
        val size = zip.length()
        val sha = HashUtil.sha256(zip)
        stage.deleteRecursively()
        return BackupOutcome(name, size, sha, items)
    }
}
