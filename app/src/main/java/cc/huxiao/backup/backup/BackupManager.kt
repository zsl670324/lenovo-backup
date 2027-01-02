package cc.huxiao.backup.backup

import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.content.ContentValues
import androidx.documentfile.provider.DocumentFile
import android.os.StatFs
import cc.huxiao.backup.BackupService
import cc.huxiao.backup.core.BackupEngine
import cc.huxiao.backup.core.BackupSelection
import cc.huxiao.backup.core.CrashLog
import cc.huxiao.backup.core.CryptoUtil
import cc.huxiao.backup.core.EngineMode
import cc.huxiao.backup.core.HashUtil
import cc.huxiao.backup.core.ItemManifest
import cc.huxiao.backup.core.S3Client
import cc.huxiao.backup.core.SmbClient
import cc.huxiao.backup.core.TransferState
import cc.huxiao.backup.core.WebDavClient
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

    override suspend fun backupCalendar(outDir: File) = runCatching {
        CalendarBackup.export(ctx, outDir)
    }.getOrElse { if (it is CancellationException) throw it; ItemManifest("calendar", false, "日历备份失败: ${it.message}", 0) }

    override suspend fun backupSettings(outDir: File) = runCatching {
        SettingsBackup.export(ctx, outDir)
    }.getOrElse { if (it is CancellationException) throw it; ItemManifest("settings", false, "系统设置备份失败: ${it.message}", 0) }

    override suspend fun backupLauncher(outDir: File) = runCatching {
        LauncherBackup.export(ctx, outDir)
    }.getOrElse { if (it is CancellationException) throw it; ItemManifest("launcher", false, "桌面清单导出失败: ${it.message}", 0) }
}

data class BackupOutcome(val zipName: String, val zipSize: Long, val zipSha256: String,
                         val items: List<ItemManifest>, val completedAtMillis: Long,
                         val extraNote: String = "")

object BackupManager {

    data class LastBackup(val time: String, val name: String, val size: Long)

    private const val INDEX_FILE = "last_backup_index.json"

    /** 上次备份索引：path -> sha256（仅 apk/media 大文件），增量比对用 */
    private fun loadIndex(ctx: Context): Pair<String, Map<String, String>> {
        val f = File(ctx.filesDir, INDEX_FILE)
        if (!f.exists()) return "" to emptyMap<String, String>()
        return runCatching {
            val o = JSONObject(f.readText())
            val entries = o.optJSONObject("entries") ?: JSONObject()
            val map = mutableMapOf<String, String>()
            val keys = entries.keys()
            while (keys.hasNext()) { val k = keys.next(); map[k] = entries.optString(k) }
            o.optString("base_name") to map
        }.getOrDefault("" to emptyMap<String, String>())
    }

    private fun saveIndex(ctx: Context, baseName: String, items: List<ItemManifest>) {
        runCatching {
            val entries = JSONObject()
            for (item in items) {
                if (item.type != "apk" && item.type != "media") continue
                for (i in 0 until item.entries.length()) {
                    val e = item.entries.getJSONObject(i)
                    val path = e.optString("path"); val sha = e.optString("sha256")
                    if (path.isNotEmpty() && sha.isNotEmpty()) entries.put(path, sha)
                }
            }
            File(ctx.filesDir, INDEX_FILE).writeText(
                JSONObject().put("base_name", baseName).put("entries", entries).toString())
        }
    }

    /**
     * 增量剪枝：apk/media 条目 SHA-256 与上次索引相同 → 删暂存文件、条目标记 skipped，
     * 恢复时从基础包按 path 拼回。返回跳过数量。
     * 注意仍需先导出算哈希，省的是包体积不是时间（降级说明见设置页）。
     */
    private fun pruneUnchanged(stage: File, items: List<ItemManifest>,
                               index: Map<String, String>): Int {
        var skipped = 0
        for (item in items) {
            if (item.type != "apk" && item.type != "media") continue
            for (i in 0 until item.entries.length()) {
                val e = item.entries.getJSONObject(i)
                val path = e.optString("path"); val sha = e.optString("sha256")
                if (path.isNotEmpty() && sha.isNotEmpty() && index[path] == sha) {
                    val f = File(stage, path)
                    if (f.exists() && f.delete()) {
                        e.put("skipped", true)
                        skipped++
                    }
                }
            }
            if (skipped > 0) item.detail += "（增量跳过未变文件，恢复时从基础包拼齐）"
        }
        return skipped
    }

    /**
     * 索引缺失时从最新本地备份包的 manifest 重建索引（旧版加密备份没存索引）。
     * 加密包用本次备份密码解密（须同密码）；失败返回空索引，本次全量。
     */
    private fun rebuildIndex(ctx: Context, sel: BackupSelection): Pair<String, Map<String, String>> {
        return runCatching {
            // 找最新备份包：SAF 位置与 Download/HuxiaoBackup 按文件名时间戳取最新
            var bestName = ""; var bestUri: android.net.Uri? = null
            sel.destTreeUri?.let { tree ->
                DocumentFile.fromTreeUri(ctx, tree)?.listFiles()?.forEach { f ->
                    val n = f.name ?: ""
                    if (f.isFile && (n.startsWith("huxiao-backup-") || n.startsWith("huxiao-photos-")) &&
                        (n.endsWith(".zip") || n.endsWith(".zip.enc")) && n > bestName) {
                        bestName = n; bestUri = f.uri
                    }
                }
            }
            val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            ctx.contentResolver.query(base,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? OR ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                arrayOf("huxiao-backup-%.zip", "huxiao-backup-%.zip.enc", "huxiao-photos-%.zip", "huxiao-photos-%.zip.enc"),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                while (c.moveToNext()) {
                    val n = c.getString(1)
                    if (n > bestName) {
                        bestName = n
                        bestUri = android.content.ContentUris.withAppendedId(base, c.getLong(0))
                    }
                }
            }
            val uri = bestUri ?: return "" to emptyMap<String, String>()
            val tmpIn = File(ctx.cacheDir, "index_rebuild_in.tmp")
            val tmpZip = File(ctx.cacheDir, "index_rebuild.zip")
            try {
                ctx.contentResolver.openInputStream(uri)?.use { ins ->
                    tmpIn.outputStream().buffered(262144).use { ins.copyTo(it, 262144) }
                } ?: return "" to emptyMap<String, String>()
                if (CryptoUtil.isEncrypted(tmpIn)) {
                    val pwd = sel.encryptPassword
                    if (pwd == null || pwd.isEmpty()) return "" to emptyMap<String, String>()
                    CryptoUtil.decryptFile(tmpIn, tmpZip, pwd.copyOf())
                } else tmpIn.copyTo(tmpZip, overwrite = true)
                val manifestText = java.util.zip.ZipFile(tmpZip).use { zf ->
                    val e = zf.getEntry("manifest.json") ?: return "" to emptyMap<String, String>()
                    zf.getInputStream(e).bufferedReader().readText()
                }
                val items = JSONObject(manifestText).optJSONArray("items") ?: JSONArray()
                val map = mutableMapOf<String, String>()
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    val type = item.optString("type")
                    if (type != "apk" && type != "media") continue
                    val entries = item.optJSONArray("entries") ?: continue
                    for (j in 0 until entries.length()) {
                        val e = entries.getJSONObject(j)
                        val path = e.optString("path"); val sha = e.optString("sha256")
                        if (path.isNotEmpty() && sha.isNotEmpty()) map[path] = sha
                    }
                }
                if (map.isEmpty()) "" to emptyMap<String, String>() else bestName to map
            } finally { tmpIn.delete(); tmpZip.delete() }
        }.getOrDefault("" to emptyMap<String, String>())
    }

    /** 在 cacheDir/backup/<ts> 打包，再写入备份位置（SAF 目录或 Download/HuxiaoBackup） */
    suspend fun runBackup(ctx: Context, engine: BackupEngine, sel: BackupSelection,
                  onProgress: (text: String, percent: Int) -> Unit): BackupOutcome {
        val encrypt = sel.encryptPassword != null && sel.encryptPassword.isNotEmpty()
        // 加密包也可增量：恢复时用本次输入的密码解密基础包拼齐（基础包须同密码）
        val wantIncremental = sel.incremental
        var indexBase: String
        var index: Map<String, String>
        if (wantIncremental) { val loaded = loadIndex(ctx); indexBase = loaded.first; index = loaded.second }
        else { indexBase = ""; index = emptyMap() }
        if (wantIncremental && index.isEmpty()) {
            // 旧版加密备份没存索引：从最新本地备份包 manifest 重建，最新包直接作基础包
            onProgress("正在从上次备份包重建增量索引…", 0)
            val rebuilt = rebuildIndex(ctx, sel)
            indexBase = rebuilt.first; index = rebuilt.second
        }
        val incremental = wantIncremental && index.isNotEmpty() && indexBase.isNotEmpty()

        val categoryCount = listOf(sel.includeApk, sel.includeContacts,
            sel.includeCallLog, sel.includeMedia, sel.includeCalendar,
            sel.includeSettings, sel.includeLauncher,
            sel.includeAppData && sel.includeApk).count { it }
        val totalSteps = categoryCount + 2 +
            (if (encrypt) 1 else 0) + (if (sel.webDav != null) 1 else 0) +
            (if (sel.smb != null) 1 else 0) + (if (sel.s3 != null) 1 else 0)
        var completedSteps = 0
        var lastPercent = 0
        val job = currentCoroutineContext()[Job]
        fun report(text: String, stepFraction: Float = 0f) {
            if (job?.isActive == false) throw CancellationException("备份已取消") // 取消检查点
            val percent = (((completedSteps + stepFraction) * 100f) / totalSteps)
                .toInt().coerceIn(0, 100)
            lastPercent = maxOf(lastPercent, percent) // 只增不减
            // 面包屑+前台通知：进程被杀时下次启动能看到中断在哪个阶段/文件
            CrashLog.breadcrumb(ctx, "$lastPercent% $text")
            BackupService.update(ctx, text, lastPercent)
            onProgress(text, lastPercent)
        }
        fun fmtSize(bytes: Long): String =
            android.text.format.Formatter.formatShortFileSize(ctx, bytes)
        /** 阶段空间预检：不足提前明确报错，不要写到一半 ENOSPC 崩/失败 */
        fun requireFreeSpace(needed: Long, phase: String) {
            val free = StatFs(ctx.cacheDir.path).availableBytes
            if (free < needed) throw IllegalStateException(
                "$phase 空间不足：需要约 ${fmtSize(needed)}，可用 ${fmtSize(free)}。" +
                "请清理手机存储或减少备份范围后重试。")
        }
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val onlyMedia = sel.includeMedia && !sel.includeApk && !sel.includeContacts && !sel.includeCallLog && !sel.includeCalendar && !sel.includeSettings && !sel.includeLauncher
        val prefix = if (onlyMedia) "huxiao-photos" else "huxiao-backup"
        // 清理历史残留（旧 ts 目录与旧打包 zip），避免缓存越积越大
        File(ctx.cacheDir, "backup").deleteRecursively()
        val stage = File(ctx.cacheDir, "backup/$ts").apply { mkdirs() }
        val zip = File(ctx.cacheDir, "backup/$prefix-$ts.zip")
        val encFile = File(ctx.cacheDir, "backup/$prefix-$ts.zip.enc")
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
        if (sel.includeCalendar) { report("导出日历…"); items += engine.backupCalendar(stage); completedSteps++ }
        if (sel.includeSettings) { report("导出系统设置…"); items += engine.backupSettings(stage); completedSteps++ }
        if (sel.includeLauncher) { report("导出桌面清单…"); items += engine.backupLauncher(stage); completedSteps++ }
        if (sel.includeMedia) { report("备份照片/视频/下载文件…"); items += engine.backupMedia(stage, sel); completedSteps++ }
        if (sel.includeAppData && sel.includeApk) {
            report("尝试备份应用数据（allowBackup）…")
            val selected = ApkBackup.listAllApps(ctx).filter { it.pkg in sel.apkPkgs }
            items += runCatching {
                AppDataBackup.export(ctx, selected, stage) { done, total ->
                    report("应用数据（$done/$total）…",
                        if (total > 0) done.toFloat() / total else 1f)
                }
            }.getOrElse {
                if (it is CancellationException) throw it
                ItemManifest("appdata", false, "应用数据备份失败: ${it.message}", 0)
            }
            completedSteps++
        }

        var skippedCount = 0
        if (incremental) {
            report("增量比对（SHA-256）…")
            skippedCount = pruneUnchanged(stage, items, index)
        }

        val manifest = JSONObject()
            .put("app", "一键备份")
            .put("app_version", "1.7.4")
            .put("backup_mode", engine.mode.name)
            .put("created_at", ts)
            .put("incremental", incremental)
            .put("device", JSONObject()
                .put("model", Build.MODEL)
                .put("manufacturer", Build.MANUFACTURER)
                .put("android_version", Build.VERSION.RELEASE)
                .put("sdk_int", Build.VERSION.SDK_INT))
            .put("items", JSONArray(items.map { it.toJson() }))
        if (incremental) {
            manifest.put("base_backup", indexBase)
            manifest.put("skipped_count", skippedCount)
        }
        File(stage, "manifest.json").writeText(manifest.toString(2))

        // v1.4.4 打包路线（加密 10GB 在 70% 卡死闪退后改）：
        // 先打包明文 zip 到缓存（边打包边删暂存，进度细化到文件名），
        // 加密时再流式分块加密 zip→enc，加密完删明文 zip。
        // 不再 Zip 直写加密流：嵌套流（ZipOutputStream→缓冲→分块 GCM）
        // 在大包下是主要嫌疑，且明文 zip 可独立校验、加密进度可量化。
        // 缓存峰值：打包约一份，加密时 zip+enc 两份，写入备份位置时 enc+副本两份；
        // 每阶段前做空间预检，不足明确报错。
        val stageBytes = stage.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        requireFreeSpace(stageBytes / 10 + 512L * 1024 * 1024, "打包")
        report("打包 Zip（共 ${fmtSize(stageBytes)}）…")
        zip.outputStream().use { out ->
            ZipUtil.zipDirTo(stage, out, deleteSource = true) { rel, done, total ->
                report("打包 $rel",
                    if (total > 0) done.toFloat() / total else 1f)
            }
        }
        completedSteps++

        var finalFile = zip
        var name = "$prefix-$ts.zip"
        if (encrypt) {
            requireFreeSpace(zip.length() + 512L * 1024 * 1024, "加密")
            report("加密备份包（AES-256-GCM 分块流式）…")
            CryptoUtil.encryptFile(zip, encFile, sel.encryptPassword!!) { done, total ->
                report("加密中 ${fmtSize(done)} / ${fmtSize(total)}",
                    if (total > 0) done.toFloat() / total else 1f)
            }
            zip.delete() // 明文 zip 用完即删，缓存只剩 enc
            finalFile = encFile
            name = "$prefix-$ts.zip.enc"
            completedSteps++
        }

        // 写入 Download 时与缓存同卷、峰值两份；SAF 自选目录可能是 U 盘，不按缓存卷预检
        if (sel.destTreeUri == null)
            requireFreeSpace(finalFile.length() + 512L * 1024 * 1024, "写入备份位置")
        report("写入备份位置…")
        writeToDestination(ctx, sel, finalFile, name)
        val completedAt = System.currentTimeMillis() // 写入完成时刻，状态卡/恢复页共用
        val size = finalFile.length()
        val sha = HashUtil.sha256(finalFile)
        completedSteps++

        var extraNote = ""
        if (sel.incremental && !incremental)
            extraNote += "无上次备份索引，本次为全量，下次起可增量；"
        if (incremental) extraNote += "增量备份：跳过 $skippedCount 个未变文件，基础包 $indexBase 请勿删除；"

        if (sel.webDav != null) {
            report("上传 WebDAV…")
            try {
                val client = WebDavClient(sel.webDav.url, sel.webDav.user, sel.webDav.password)
                client.upload(finalFile, name,
                    resumeFile = TransferState.fileFor(
                        File(ctx.filesDir, "transfer"), "webdav-up-$name")) { p ->
                    report("上传 WebDAV（$p%）…", p / 100f)
                }
                extraNote += "已上传 WebDAV；"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 本地备份已成功，上传失败不推翻备份结果，如实报告
                extraNote += "WebDAV 上传失败：${e.message}（本地备份已完成）；"
            }
            completedSteps++
        }

        if (sel.smb != null) {
            report("上传 SMB…")
            try {
                SmbClient(sel.smb).upload(finalFile, name,
                    resumeFile = TransferState.fileFor(
                        File(ctx.filesDir, "transfer"), "smb-up-$name")) { p ->
                    report("上传 SMB（$p%）…", p / 100f)
                }
                extraNote += "已上传 SMB；"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                extraNote += "SMB 上传失败：${e.message}（本地备份已完成）；"
            }
            completedSteps++
        }

        if (sel.s3 != null) {
            report("上传 S3…")
            try {
                S3Client(sel.s3).upload(finalFile, name,
                    resumeFile = TransferState.fileFor(
                        File(ctx.filesDir, "transfer"), "s3-up-$name")) { p ->
                    report("上传 S3（$p%）…", p / 100f)
                }
                extraNote += "已上传 S3；"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                extraNote += "S3 上传失败：${e.message}（本地备份已完成）；"
            }
            completedSteps++
        }

        // 成功后更新增量索引（加密包也可作基础包，恢复时同密码解密拼齐）
        saveIndex(ctx, name, items)
        report("备份完成")
        return BackupOutcome(name, size, sha, items, completedAt, extraNote.trimEnd('；'))
        } finally {
            // 成功/失败/中断都清理 stage 与打包文件，缓存不残留
            stage.deleteRecursively()
            zip.delete()
            encFile.delete()
            sel.encryptPassword?.fill('\u0000')
        }
    }

    private fun writeToDestination(ctx: Context, sel: BackupSelection, file: File, name: String) {
        val treeUri = sel.destTreeUri
        if (treeUri != null) {
            val dir = DocumentFile.fromTreeUri(ctx, treeUri)
                ?: throw IllegalStateException("备份位置目录不可用，请在设置页重新选择")
            dir.findFile(name)?.delete()
            val mime = if (name.endsWith(".enc")) "application/octet-stream" else "application/zip"
            val doc = dir.createFile(mime, name)
                ?: throw IllegalStateException("无法在所选目录创建备份文件（权限可能已失效）")
            ctx.contentResolver.openOutputStream(doc.uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            } ?: throw IllegalStateException("无法写入所选目录")
            return
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE,
                if (name.endsWith(".enc")) "application/octet-stream" else "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/HuxiaoBackup")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("无法写入 Download 目录")
        ctx.contentResolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { inp -> inp.copyTo(out) }
        }
    }
}
