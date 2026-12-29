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
import cc.huxiao.backup.core.HashUtil
import cc.huxiao.backup.core.ItemManifest
import cc.huxiao.backup.core.ZipUtil
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class BackupPackage(val dir: File, val manifest: JSONObject, val items: List<ItemManifest>)

data class RestoreResult(val type: String, val ok: Boolean, val detail: String)

object RestoreManager {

    /** 从用户选择的 zip Uri 解包并解析 manifest */
    fun openPackage(ctx: Context, zipUri: Uri): BackupPackage {
        val dir = File(ctx.cacheDir, "restore").apply { deleteRecursively(); mkdirs() }
        val tmpZip = File(ctx.cacheDir, "restore_in.zip")
        ctx.contentResolver.openInputStream(zipUri)?.use { HashUtil.copyAndHash(it, tmpZip) }
            ?: throw IllegalStateException("无法读取所选文件")
        ZipUtil.unzip(tmpZip, dir)
        tmpZip.delete()
        val mf = File(dir, "manifest.json")
        if (!mf.exists()) throw IllegalStateException("所选压缩包不是「虎啸备份」的备份包（缺少 manifest.json）")
        val obj = JSONObject(mf.readText())
        val arr = obj.getJSONArray("items")
        val items = (0 until arr.length()).map { ItemManifest.fromJson(arr.getJSONObject(it)) }
        return BackupPackage(dir, obj, items)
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

    /** 导入 vCard 文件（所有 .vcf），返回成功条数 */
    fun restoreContacts(ctx: Context, pkg: BackupPackage): RestoreResult {
        if (ctx.checkSelfPermission(Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED)
            return RestoreResult("contacts", false, "未授予通讯录写入权限")
        var added = 0
        return try {
            pkg.dir.walkTopDown().filter { it.isFile && it.name.endsWith(".vcf") }.forEach { f ->
                added += importVCard(ctx, f.readText())
            }
            RestoreResult("contacts", true, "导入 $added 位联系人")
        } catch (e: Exception) {
            RestoreResult("contacts", false, "通讯录导入失败: ${e.message}")
        }
    }

    private fun importVCard(ctx: Context, text: String): Int {
        val cr = ctx.contentResolver
        var added = 0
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
                added++
            } catch (e: Exception) { /* 单个联系人失败继续 */ }
        }
        return added
    }

    /** 导入通话记录 */
    fun restoreCallLog(ctx: Context, pkg: BackupPackage): RestoreResult {
        if (ctx.checkSelfPermission(Manifest.permission.WRITE_CALL_LOG) != PackageManager.PERMISSION_GRANTED)
            return RestoreResult("calllog", false, "未授予通话记录写入权限")
        return try {
            val f = File(pkg.dir, "calllog.json")
            if (!f.exists()) return RestoreResult("calllog", false, "备份包中没有 calllog.json")
            val arr = JSONArray(f.readText())
            var added = 0
            val values = ArrayList<ContentValues>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                values.add(ContentValues().apply {
                    put(CallLog.Calls.NUMBER, o.optString("number"))
                    put(CallLog.Calls.DATE, o.optLong("date"))
                    put(CallLog.Calls.DURATION, o.optLong("duration"))
                    put(CallLog.Calls.TYPE, o.optInt("type", 1))
                })
            }
            added = ctx.contentResolver.bulkInsert(CallLog.Calls.CONTENT_URI, values.toTypedArray())
            RestoreResult("calllog", added > 0, "导入 $added 条通话记录")
        } catch (e: Exception) {
            RestoreResult("calllog", false, "通话记录导入失败: ${e.message}")
        }
    }

    /** 短信恢复：无默认短信角色则明确失败 */
    fun restoreSms(ctx: Context, pkg: BackupPackage): RestoreResult {
        val f = File(pkg.dir, "sms.json")
        if (!f.exists()) return RestoreResult("sms", false, "备份包中没有短信数据")
        return RestoreResult("sms", false,
            "恢复短信需要本 App 成为默认短信应用（且恢复后需切回原短信应用），当前 MVP 暂不支持自动写入，短信内容已在备份包 sms.json 中保留。")
    }

    /** 媒体写回 Download/HuxiaoBackup-restore/ */
    fun restoreMedia(ctx: Context, pkg: BackupPackage): RestoreResult {
        val mediaItem = pkg.items.firstOrNull { it.type == "media" } ?: return RestoreResult("media", false, "备份包中没有媒体数据")
        return try {
            var added = 0; var failed = 0
            val entries = mediaItem.entries
            for (i in 0 until entries.length()) {
                val e = entries.getJSONObject(i)
                val src = File(pkg.dir, e.getString("path"))
                if (!src.exists() || !src.isFile) { failed++; continue }
                val originRel = e.optString("origin").substringAfter(':')
                val relPath = "Download/HuxiaoBackup-restore/" + originRel.trimStart('/')
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, src.name)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                }
                try {
                    val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        ctx.contentResolver.openOutputStream(uri)?.use { out -> src.inputStream().use { inp -> inp.copyTo(out) } }
                        added++
                    } else failed++
                } catch (ex: Exception) { failed++ }
            }
            RestoreResult("media", added > 0 || failed == 0,
                "写回 $added 个文件到 Download/HuxiaoBackup-restore/，失败 $failed 个（可在 App 内恢复页查看）")
        } catch (e: Exception) {
            RestoreResult("media", false, "媒体恢复失败: ${e.message}")
        }
    }
}
