package cc.huxiao.backup.restore

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.MimeTypeMap
import cc.huxiao.backup.backup.AppDataBackup
import cc.huxiao.backup.backup.CalendarBackup
import cc.huxiao.backup.backup.SettingsBackup
import cc.huxiao.backup.core.CryptoUtil
import cc.huxiao.backup.core.HashUtil
import cc.huxiao.backup.core.ItemManifest
import cc.huxiao.backup.core.ZipUtil
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class BackupPackage(val dir: File, val manifest: JSONObject, val items: List<ItemManifest>)

data class RestoreResult(val type: String, val ok: Boolean, val detail: String)

object RestoreManager {

    /** 所选文件是否为加密备份包（读文件头 magic） */
    fun isEncryptedPackage(ctx: Context, uri: Uri): Boolean = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            CryptoUtil.isEncryptedStream(ins).first
        } ?: false
    }.getOrDefault(false)

    /**
     * 从用户选择的 zip Uri 解包并解析 manifest。
     * 加密包（.zip.enc）须传 password，密码错误抛 IllegalStateException。
     * 增量包的 skipped 条目从基础包（Download/HuxiaoBackup 或 SAF 备份位置）拼回。
     */
    fun openPackage(ctx: Context, zipUri: Uri, password: CharArray? = null,
                    onProgress: ((text: String, percent: Int) -> Unit)? = null,
                    isCancelled: (() -> Boolean)? = null): BackupPackage {
        fun checkCancelled() {
            if (isCancelled?.invoke() == true)
                throw kotlinx.coroutines.CancellationException("恢复已取消")
        }
        // 打开新包前清理上次恢复残留；restore 目录在恢复后保留（APK 逐个安装要用），下次开包时清
        val dir = File(ctx.cacheDir, "restore").apply { deleteRecursively(); mkdirs() }
        val basePassword = password?.copyOf() // 增量基础包加密时用同一密码解密拼齐
        val tmpZip = File(ctx.cacheDir, "restore_in.zip")
        val tmpEnc = File(ctx.cacheDir, "restore_in.zip.enc")
        try {
            // 阶段占比：读取 0-25%，解密 25-55%（未加密跳过），解压至 100%
            onProgress?.invoke("正在读取备份包…", 0)
            val totalSize = runCatching {
                ctx.contentResolver.query(zipUri,
                    arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                    ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L } ?: 0L
            }.getOrDefault(0L)
            ctx.contentResolver.openInputStream(zipUri)?.use { ins ->
                tmpEnc.outputStream().buffered(262144).use { os ->
                    val buf = ByteArray(262144); var done = 0L
                    while (true) {
                        checkCancelled()
                        val n = ins.read(buf); if (n < 0) break
                        os.write(buf, 0, n); done += n
                        if (totalSize > 0)
                            onProgress?.invoke("正在读取备份包…",
                                (done * 25 / totalSize).toInt().coerceIn(0, 25))
                    }
                }
            } ?: throw IllegalStateException("无法读取所选文件")
            val encrypted = CryptoUtil.isEncrypted(tmpEnc)
            if (encrypted) {
                if (password == null || password.isEmpty())
                    throw IllegalStateException("这是加密备份包，需要输入密码")
                onProgress?.invoke("正在解密备份包…", 25)
                try {
                    CryptoUtil.decryptFile(tmpEnc, tmpZip, password,
                        onProgress = { done, total ->
                            if (total > 0) onProgress?.invoke("正在解密备份包…",
                                25 + (done * 30 / total).toInt().coerceIn(0, 30))
                        }, isCancelled = isCancelled)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw IllegalStateException("解密失败：密码错误或文件损坏")
                }
            } else {
                tmpEnc.copyTo(tmpZip, overwrite = true)
            }
            val unzipBase = if (encrypted) 55 else 25
            onProgress?.invoke("正在解压备份包…", unzipBase)
            ZipUtil.unzip(tmpZip, dir,
                onFile = { name, done, total ->
                    val pct = if (total > 0)
                        unzipBase + (done * (100 - unzipBase) / total).toInt()
                    else unzipBase
                    onProgress?.invoke("正在解压 ${name.substringAfterLast('/')}…",
                        pct.coerceIn(unzipBase, 100))
                }, isCancelled = isCancelled)
            checkCancelled()
        } catch (e: kotlinx.coroutines.CancellationException) {
            dir.deleteRecursively() // 取消不留半截解压目录
            throw e
        } finally {
            tmpZip.delete() // 成功/异常都删临时 zip
            tmpEnc.delete()
            password?.fill('\u0000')
        }
        val mf = File(dir, "manifest.json")
        if (!mf.exists()) {
            dir.deleteRecursively()
            throw IllegalStateException("所选压缩包不是「一键备份」的备份包（缺少 manifest.json）")
        }
        val obj = JSONObject(mf.readText())
        val arr = obj.getJSONArray("items")
        val items = (0 until arr.length()).map { ItemManifest.fromJson(arr.getJSONObject(it)) }
        try {
            if (obj.optBoolean("incremental"))
                resolveIncremental(ctx, dir, obj, items, password = basePassword,
                    onProgress = onProgress, isCancelled = isCancelled)
        } finally { basePassword?.fill('\u0000') }
        return BackupPackage(dir, obj, items)
    }

    /**
     * 增量包拼齐：skipped 条目从基础包 zip 按 path 抽回。
     * 基础包在 Download/HuxiaoBackup（MediaStore 按名查）或 SAF 备份位置找；
     * 基础包本身是增量包则递归（深度上限 10，防环）。找不到的条目保持缺失，
     * 恢复/安装时会如实报失败，不假装完整。
     */
    private fun resolveIncremental(ctx: Context, dir: File, manifest: JSONObject,
                                   items: List<ItemManifest>, depth: Int = 0,
                                   visited: MutableSet<String> = mutableSetOf(),
                                   password: CharArray? = null,
                                   onProgress: ((text: String, percent: Int) -> Unit)? = null,
                                   isCancelled: (() -> Boolean)? = null) {
        if (depth > 10) return
        val baseName = manifest.optString("base_backup")
        if (baseName.isEmpty() || !visited.add(baseName)) return
        val missing = mutableListOf<String>()
        for (item in items) {
            for (i in 0 until item.entries.length()) {
                val e = item.entries.getJSONObject(i)
                if (e.optBoolean("skipped")) {
                    val path = e.optString("path")
                    if (path.isNotEmpty() && !File(dir, path).exists()) missing += path
                }
            }
        }
        if (missing.isEmpty()) return
        val foundBase = findBasePackage(ctx, baseName) ?: return
        var baseZip = foundBase
        try {
            if (CryptoUtil.isEncrypted(foundBase)) {
                if (password == null || password.isEmpty()) return
                onProgress?.invoke("正在解密增量基础包…", 100)
                val plain = File(ctx.cacheDir, "restore_base_plain.zip")
                CryptoUtil.decryptFile(foundBase, plain, password.copyOf(),
                    isCancelled = isCancelled)
                baseZip = plain
            }
            java.util.zip.ZipFile(baseZip).use { zf ->
                for (path in missing) {
                    val entry = zf.getEntry(path) ?: continue
                    val out = File(dir, path)
                    out.parentFile?.mkdirs()
                    zf.getInputStream(entry).use { ins ->
                        out.outputStream().use { ins.copyTo(it) }
                    }
                }
                // 基础包也是增量包：用它的 manifest 继续往上拼仍缺失的
                val baseManifestEntry = zf.getEntry("manifest.json")
                if (baseManifestEntry != null) {
                    val baseManifest = JSONObject(
                        zf.getInputStream(baseManifestEntry).bufferedReader().readText())
                    if (baseManifest.optBoolean("incremental")) {
                        resolveIncremental(ctx, dir, baseManifest, items, depth + 1, visited,
                            password, onProgress, isCancelled)
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { /* 基础包损坏/密码不同：条目保持缺失，恢复时报失败 */ }
        finally { foundBase.delete(); if (baseZip !== foundBase) baseZip.delete() }
    }

    /** 按文件名找基础包并拷到缓存临时文件；找不到返回 null */
    private fun findBasePackage(ctx: Context, baseName: String): File? {
        val tmp = File(ctx.cacheDir, "restore_base.zip")
        // 1) SAF 备份位置
        val prefs = ctx.getSharedPreferences("huxiao_backup", Context.MODE_PRIVATE)
        val treeUriStr = prefs.getString("dest_tree_uri", null)
        if (!treeUriStr.isNullOrEmpty()) {
            val found = runCatching {
                val dir = androidx.documentfile.provider.DocumentFile
                    .fromTreeUri(ctx, Uri.parse(treeUriStr))
                val doc = dir?.findFile(baseName)
                if (doc != null && doc.exists()) {
                    ctx.contentResolver.openInputStream(doc.uri)?.use {
                        HashUtil.copyAndHash(it, tmp)
                    }
                    tmp.exists() && tmp.length() > 0
                } else false
            }.getOrDefault(false)
            if (found) return tmp
        }
        // 2) Download/HuxiaoBackup（MediaStore 按显示名查）
        return runCatching {
            var result: File? = null
            ctx.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(baseName), null)?.use { c ->
                if (c.moveToFirst()) {
                    val uri = android.content.ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0))
                    ctx.contentResolver.openInputStream(uri)?.use {
                        HashUtil.copyAndHash(it, tmp)
                    }
                    if (tmp.exists() && tmp.length() > 0) result = tmp
                }
            }
            result
        }.getOrNull()
    }

    /** 本应用临时缓存目录（恢复解压/备份暂存/安装暂存/更新包），不含下载目录的备份包 */
    private fun cacheTargets(ctx: Context): List<File> = listOfNotNull(
        File(ctx.cacheDir, "restore"),
        File(ctx.cacheDir, "restore_in.zip"),
        File(ctx.cacheDir, "restore_in.zip.enc"),
        File(ctx.cacheDir, "restore_base.zip"),
        File(ctx.cacheDir, "restore_base_plain.zip"),
        File(ctx.cacheDir, "webdav_download"),
        File(ctx.cacheDir, "smb_download"),
        File(ctx.cacheDir, "s3_download"),
        File(ctx.cacheDir, "backup"),
        File(ctx.cacheDir, "update"),
        ctx.getExternalFilesDir(null)?.let { File(it, "install-tmp") },
    )

    /** 临时缓存占用字节数 */
    fun cacheSize(ctx: Context): Long = cacheTargets(ctx).sumOf { f ->
        if (!f.exists()) 0L else if (f.isFile) f.length()
        else f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /**
     * 清理全部临时缓存（不动 Download/HuxiaoBackup 里的备份包）。
     * v1.5.0：下载目录里的 .part 断点文件保留，断线/重启后可续传；
     * 手动清理同样保留 .part（体积即已下部分，续传完成自动改名消失）。
     */
    fun clearCache(ctx: Context) {
        cacheTargets(ctx).forEach { target ->
            runCatching {
                if (target.isDirectory && target.name.endsWith("_download")) {
                    target.walkTopDown().filter { it.isFile && !it.name.endsWith(".part") }
                        .forEach { it.delete() }
                } else target.deleteRecursively()
            }
        }
    }

    /**
     * Shizuku 安装结束后删掉已装成功应用的解压 APK（占缓存大头），
     * 保留失败包供重试、保留通讯录/媒体等未恢复数据。
     */
    fun clearInstalledApks(pkg: BackupPackage, keepPkgs: Set<String>) {
        val apkItem = pkg.items.firstOrNull { it.type == "apk" } ?: return
        for (i in 0 until apkItem.entries.length()) {
            val e = apkItem.entries.getJSONObject(i)
            val name = e.optString("package").ifEmpty { e.optString("label") }
            if (name !in keepPkgs) runCatching { File(pkg.dir, e.getString("path")).delete() }
        }
    }

    /** 通讯录/通话/媒体恢复全部成功后，删解压出的媒体与数据文件（保留 APK 与 manifest） */
    fun clearRestoredData(pkg: BackupPackage) {
        listOf("photos", "videos", "download").forEach {
            runCatching { File(pkg.dir, it).deleteRecursively() }
        }
        runCatching {
            pkg.dir.listFiles()?.filter {
                it.isFile && (it.name.endsWith(".vcf") || it.name == "calllog.json" ||
                    it.name == "calendar.json" || it.name == "settings.json")
            }?.forEach { it.delete() }
        }
    }

    /** 恢复 allowBackup 应用数据（Shizuku bu restore/外部数据），无此项返回跳过 */
    fun restoreAppData(ctx: Context, pkg: BackupPackage): RestoreResult {
        val item = pkg.items.firstOrNull { it.type == "appdata" }
            ?: return RestoreResult("appdata", true, "备份包无应用数据，跳过")
        val (ok, detail) = kotlinx.coroutines.runBlocking {
            AppDataBackup.restore(ctx, pkg.dir, item)
        }
        return RestoreResult("appdata", ok, detail)
    }

    /**
     * 恢复向导简版（v1.5.0）：打开包后按包内分项列出缺失权限/前置条件，
     * 恢复前一次性提示，避免恢复到一半才发现某项没权限。
     */
    fun permissionChecklist(ctx: Context, pkg: BackupPackage): List<String> {
        val out = mutableListOf<String>()
        fun granted(perm: String) =
            ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        val types = pkg.items.filter { it.ok }.map { it.type }.toSet()
        if ("contacts" in types && !granted(Manifest.permission.WRITE_CONTACTS))
            out += "通讯录：未授予写入通讯录权限"
        if ("calllog" in types && !granted(Manifest.permission.WRITE_CALL_LOG))
            out += "通话记录：未授予写入通话记录权限（部分系统还需设为默认电话应用）"
        if ("calendar" in types && !granted(Manifest.permission.WRITE_CALENDAR))
            out += "日历：未授予写入日历权限"
        if ("settings" in types && !SettingsBackup.canWrite(ctx))
            out += "系统设置：未授权「修改系统设置」（设置页可去授权）"
        if ("apk" in types && !canInstallApps(ctx))
            out += "应用安装：未允许安装未知应用"
        if ("appdata" in types &&
            cc.huxiao.backup.shizuku.ShizukuInstaller.state(ctx) !=
            cc.huxiao.backup.shizuku.ShizukuInstaller.State.READY)
            out += "应用数据：Shizuku 未就绪（启动并授权后才能恢复）"
        return out
    }

    /** 逐个 APK 弹出系统安装器 */
    fun installApk(ctx: Context, apkFile: File) {
        val uri = androidx.core.content.FileProvider.getUriForFile(
            ctx, "cc.huxiao.backup.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
    }

    fun canInstallApps(ctx: Context): Boolean = ctx.packageManager.canRequestPackageInstalls()

    fun unknownSourceSettings(ctx: Context) = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** 号码归一化：只留数字，去 0086/+86 前缀 */
    private fun normNumber(raw: String): String {
        var d = raw.filter { it.isDigit() }
        if (d.startsWith("0086")) d = d.drop(4)
        else if (d.length > 11 && d.startsWith("86")) d = d.drop(2)
        return d
    }

    /** 现有联系人判重集合：姓名|归一化主号码（批量一次查出）。无读权限时返回空集不去重。 */
    private fun existingContactKeys(ctx: Context): MutableSet<String> {
        val keys = mutableSetOf<String>()
        runCatching {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER),
                null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = (c.getString(0) ?: "").trim()
                    val num = normNumber(c.getString(1) ?: "")
                    if (num.isNotEmpty()) keys += "$name|$num"
                }
            }
        }
        return keys
    }

    /** 导入 vCard 文件（所有 .vcf），按姓名+主号码去重 */
    fun restoreContacts(ctx: Context, pkg: BackupPackage): RestoreResult {
        if (ctx.checkSelfPermission(Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED)
            return RestoreResult("contacts", false, "未授予通讯录写入权限")
        var added = 0; var skipped = 0
        return try {
            val existing = existingContactKeys(ctx)
            pkg.dir.walkTopDown().filter { it.isFile && it.name.endsWith(".vcf") }.forEach { f ->
                val (a, sk) = importVCard(ctx, f.readText(), existing)
                added += a; skipped += sk
            }
            RestoreResult("contacts", true, "导入 $added 位联系人，跳过重复 $skipped 位")
        } catch (e: Exception) {
            RestoreResult("contacts", false, "通讯录导入失败: ${e.message}")
        }
    }

    private fun importVCard(ctx: Context, text: String, existing: MutableSet<String>): Pair<Int, Int> {
        val cr = ctx.contentResolver
        var added = 0; var skipped = 0
        val blocks = text.split("BEGIN:VCARD")
        for (b in blocks) {
            if (!b.contains("END:VCARD")) continue
            val lines = b.lines()
            var fn = ""
            val tels = mutableListOf<String>()
            val emails = mutableListOf<String>()
            var org = ""
            for (l in lines) {
                val up = l.trim().uppercase()
                when {
                    up.startsWith("FN:") -> fn = l.substringAfter(':').trim()
                    up.startsWith("TEL") -> l.substringAfter(':').trim().takeIf { it.isNotEmpty() }?.let(tels::add)
                    up.startsWith("EMAIL") -> l.substringAfter(':').trim().takeIf { it.isNotEmpty() }?.let(emails::add)
                    up.startsWith("ORG:") -> org = l.substringAfter(':').trim()
                }
            }
            if (fn.isEmpty() && tels.isEmpty()) continue
            val key = fn.trim() + "|" + normNumber(tels.firstOrNull() ?: "")
            if (key in existing) { skipped++; continue }
            val ops = ArrayList<android.content.ContentProviderOperation>()
            ops.add(android.content.ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null).build())
            fun data(mime: String, key: String, value: String?) {
                if (value.isNullOrBlank()) return
                ops.add(android.content.ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(ContactsContract.Data.MIMETYPE, mime)
                    .withValue(key, value).build())
            }
            data(ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, fn)
            tels.forEach { data(ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Phone.NUMBER, it) }
            emails.forEach { data(ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Email.ADDRESS, it) }
            data(ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Organization.COMPANY, org)
            try {
                cr.applyBatch(ContactsContract.AUTHORITY, ops)
                added++; existing += key
            } catch (e: Exception) { /* 单个联系人失败继续 */ }
        }
        return added to skipped
    }

    /** 导入通话记录 */
    fun restoreCallLog(ctx: Context, pkg: BackupPackage): RestoreResult {
        if (ctx.checkSelfPermission(Manifest.permission.WRITE_CALL_LOG) != PackageManager.PERMISSION_GRANTED)
            return RestoreResult("calllog", false, "未授予通话记录写入权限")
        return try {
            val f = File(pkg.dir, "calllog.json")
            if (!f.exists()) return RestoreResult("calllog", false, "备份包中没有 calllog.json")
            val arr = JSONArray(f.readText())
            // 批量查已有通话记录判重：归一化号码|时间戳|类型。无读权限时空集不去重。
            val existing = mutableSetOf<String>()
            runCatching {
                ctx.contentResolver.query(CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.TYPE),
                    null, null, null)?.use { c ->
                    while (c.moveToNext()) existing +=
                        "${normNumber(c.getString(0) ?: "")}|${c.getLong(1)}|${c.getInt(2)}"
                }
            }
            var skipped = 0
            val values = ArrayList<ContentValues>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val key = "${normNumber(o.optString("number"))}|${o.optLong("date")}|${o.optInt("type", 1)}"
                if (key in existing) { skipped++; continue }
                existing += key
                values.add(ContentValues().apply {
                    put(CallLog.Calls.NUMBER, o.optString("number"))
                    put(CallLog.Calls.DATE, o.optLong("date"))
                    put(CallLog.Calls.DURATION, o.optLong("duration"))
                    put(CallLog.Calls.TYPE, o.optInt("type", 1))
                })
            }
            val added = if (values.isEmpty()) 0
                else ctx.contentResolver.bulkInsert(CallLog.Calls.CONTENT_URI, values.toTypedArray())
            RestoreResult("calllog", added > 0 || skipped > 0,
                "导入 $added 条通话记录，跳过重复 $skipped 条")
        } catch (e: Exception) {
            RestoreResult("calllog", false, "通话记录导入失败: ${e.message}")
        }
    }

    fun restoreCalendar(ctx: Context, pkg: BackupPackage): RestoreResult = try {
        val (added, skipped, failed) = CalendarBackup.restore(ctx, pkg.dir)
        RestoreResult("calendar", failed == 0,
            "导入 $added 个事件，跳过重复 $skipped 个，失败 $failed 个")
    } catch (e: Exception) {
        RestoreResult("calendar", false, "日历恢复失败: ${e.message}")
    }

    fun restoreSettings(ctx: Context, pkg: BackupPackage): RestoreResult = try {
        val (ok, skipped, note) = SettingsBackup.restore(ctx, pkg.dir)
        RestoreResult("settings", ok > 0 || skipped == 0,
            "写回 $ok 项，跳过 $skipped 项" + if (note.isNotEmpty()) "（$note）" else "")
    } catch (e: Exception) {
        RestoreResult("settings", false, "系统设置恢复失败: ${e.message}")
    }

    /** 桌面清单只展示不自动恢复（ZUI 布局/小部件读不到） */
    fun launcherSummary(pkg: BackupPackage): RestoreResult {
        val item = pkg.items.firstOrNull { it.type == "launcher" }
            ?: return RestoreResult("launcher", false, "备份包中没有桌面清单")
        return RestoreResult("launcher", true,
            item.detail + "；请对照清单手动摆放桌面图标与小部件")
    }

    /** 媒体写回原位置。onProgress(文件名, 已处理数, 总数)；取消抛 CancellationException */
    fun restoreMedia(ctx: Context, pkg: BackupPackage,
                     onProgress: ((name: String, done: Int, total: Int) -> Unit)? = null,
                     isCancelled: (() -> Boolean)? = null): RestoreResult {
        val mediaItem = pkg.items.firstOrNull { it.type == "media" } ?: return RestoreResult("media", false, "备份包中没有媒体数据")
        return try {
            var added = 0; var failed = 0; var skipped = 0
            // 批量查已有媒体判重：文件名|大小（另存相对路径|文件名|大小）。查不到的集合不去重。
            val existing = mutableSetOf<String>()
            for (uri in listOf(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
                runCatching {
                    ctx.contentResolver.query(uri,
                        arrayOf(MediaStore.MediaColumns.DISPLAY_NAME,
                            MediaStore.MediaColumns.SIZE,
                            MediaStore.MediaColumns.RELATIVE_PATH),
                        null, null, null)?.use { c ->
                        while (c.moveToNext()) {
                            val name = c.getString(0) ?: continue
                            val size = c.getLong(1)
                            existing += "$name|$size"
                            val rel = (c.getString(2) ?: "").trimEnd('/')
                            if (rel.isNotEmpty()) existing += "$rel/$name|$size"
                        }
                    }
                }
            }
            val entries = mediaItem.entries
            for (i in 0 until entries.length()) {
                if (isCancelled?.invoke() == true)
                    throw kotlinx.coroutines.CancellationException("恢复已取消")
                val e = entries.getJSONObject(i)
                val entryPath = e.getString("path")
                val src = File(pkg.dir, entryPath)
                if (!src.exists() || !src.isFile) { failed++; continue }
                // origin 如 MediaStore:DCIM/Camera/IMG_1.jpg 或 Download:Download/xxx/file
                // 取目录部分为原相对路径，文件名为原名，恢复回原位置
                val originRel = e.optString("origin").substringAfter(':').trimStart('/')
                val originDir = originRel.substringBeforeLast('/', "")
                val originName = originRel.substringAfterLast('/').ifEmpty { src.name }
                val relPath = when {
                    originDir.isNotEmpty() -> originDir.trimEnd('/') + "/"
                    entryPath.startsWith("photos/") -> "Pictures/"
                    entryPath.startsWith("videos/") -> "Movies/"
                    else -> "Download/"
                }
                onProgress?.invoke(originName, i, entries.length())
                val dupKey = "$originName|${src.length()}"
                val pathKey = "${relPath.trimEnd('/')}/$originName|${src.length()}"
                if (pathKey in existing) {
                    skipped++; continue
                }
                val ext = originName.substringAfterLast('.', "").lowercase()
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                val collection = when {
                    entryPath.startsWith("photos/") || mime?.startsWith("image/") == true ->
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    entryPath.startsWith("videos/") || mime?.startsWith("video/") == true ->
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, originName)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                    if (mime != null) put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    val taken = e.optLong("dateTaken", 0)
                    if (taken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, taken)
                    val modified = e.optLong("dateModified", 0)
                    if (modified > 0) put(MediaStore.MediaColumns.DATE_MODIFIED, modified)
                }
                try {
                    val uri = ctx.contentResolver.insert(collection, values)
                    if (uri != null) {
                        ctx.contentResolver.openOutputStream(uri)?.use { out ->
                            src.inputStream().buffered(262144).use { inp ->
                                val buf = ByteArray(262144)
                                while (true) {
                                    if (isCancelled?.invoke() == true)
                                        throw kotlinx.coroutines.CancellationException("恢复已取消")
                                    val n = inp.read(buf); if (n < 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                        added++; existing += dupKey; existing += pathKey
                    } else failed++
                } catch (ex: kotlinx.coroutines.CancellationException) { throw ex
                } catch (ex: Exception) { failed++ }
            }
            RestoreResult("media", added > 0 || failed == 0,
                "写回原位置 $added 个，跳过重复 $skipped 个，失败 $failed 个")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            RestoreResult("media", false, "媒体恢复失败: ${e.message}")
        }
    }
}
