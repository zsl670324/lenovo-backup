package cc.huxiao.backup.core

import org.json.JSONArray
import org.json.JSONObject

/** 每个备份分项的结果与清单 */
class ItemManifest(val type: String, var ok: Boolean, var detail: String, var count: Int) {
    val entries = JSONArray()

    fun add(e: JSONObject) { entries.put(e); count = entries.length() }

    fun fail(d: String): ItemManifest { ok = false; detail = d; return this }

    fun toJson(): JSONObject = JSONObject()
        .put("type", type)
        .put("ok", ok)
        .put("detail", detail)
        .put("count", count)
        .put("entries", entries)

    companion object {
        fun fromJson(o: JSONObject) = ItemManifest(
            o.getString("type"), o.getBoolean("ok"), o.getString("detail"), o.getInt("count")
        ).also { m ->
            val arr = o.optJSONArray("entries") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val v = arr.opt(i)
                if (v is JSONArray) { for (j in 0 until v.length()) m.entries.put(v.opt(j)) }
                else m.entries.put(v)
            }
            m.count = m.entries.length()
        }
    }
}

data class BackupSelection(
    val includeApk: Boolean = false,
    val apkPkgs: Set<String> = emptySet(),
    val includeContacts: Boolean = false,
    val includeCallLog: Boolean = false,
    val includeMedia: Boolean = false,
    val mediaTreeUris: List<android.net.Uri> = emptyList(),
    val includeCalendar: Boolean = false,
    val includeSettings: Boolean = false,
    val includeLauncher: Boolean = false,
    /** 增量：与上次备份 manifest SHA-256 相同的文件跳过打包，恢复时从基础包拼齐 */
    val incremental: Boolean = false,
    /** 加密密码（非空则 AES-256-GCM 加密整个 zip，.zip.enc）；只在内存，不落盘 */
    val encryptPassword: CharArray? = null,
    /** WebDAV 自动上传（null=不上传） */
    val webDav: WebDavConfig? = null,
    /** SMB 自动上传（null=不上传；与 WebDAV 可同开，依次上传） */
    val smb: SmbConfigData? = null,
    /** S3 兼容存储自动上传（null=不上传；可与 WebDAV/SMB 同开，依次上传） */
    val s3: S3ConfigData? = null,
    /** allowBackup 应用数据尝试备份（Shizuku 档，默认关；大厂应用基本不支持） */
    val includeAppData: Boolean = false,
    /** SAF 备份位置目录 Uri（null=Download/HuxiaoBackup） */
    val destTreeUri: android.net.Uri? = null,
)

data class WebDavConfig(val url: String, val user: String, val password: String)

enum class EngineMode(val label: String) { ROOTLESS("无 root"), SHIZUKU("Shizuku（未实现）"), ROOT("Root（未实现）") }

/** 备份引擎接口：第②③档未来按此接入，本次只实现 ROOTLESS */
interface BackupEngine {
    val mode: EngineMode
    suspend fun backupApk(sel: BackupSelection, outDir: java.io.File,
                          onAppProgress: ((done: Int, total: Int) -> Unit)? = null): ItemManifest = ItemManifest("apk", false, "当前引擎不支持", 0)
    suspend fun backupContacts(outDir: java.io.File): ItemManifest = ItemManifest("contacts", false, "当前引擎不支持", 0)
    suspend fun backupCallLog(outDir: java.io.File): ItemManifest = ItemManifest("calllog", false, "当前引擎不支持", 0)
    suspend fun backupMedia(outDir: java.io.File, sel: BackupSelection): ItemManifest = ItemManifest("media", false, "当前引擎不支持", 0)
    suspend fun backupCalendar(outDir: java.io.File): ItemManifest = ItemManifest("calendar", false, "当前引擎不支持", 0)
    suspend fun backupSettings(outDir: java.io.File): ItemManifest = ItemManifest("settings", false, "当前引擎不支持", 0)
    suspend fun backupLauncher(outDir: java.io.File): ItemManifest = ItemManifest("launcher", false, "当前引擎不支持", 0)
}
