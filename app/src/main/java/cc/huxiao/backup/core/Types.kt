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
    val includeSms: Boolean = false,
    val includeMedia: Boolean = false,
    val mediaTreeUris: List<android.net.Uri> = emptyList(),
)

enum class EngineMode(val label: String) { ROOTLESS("无 root"), SHIZUKU("Shizuku（未实现）"), ROOT("Root（未实现）") }

/** 备份引擎接口：第②③档未来按此接入，本次只实现 ROOTLESS */
interface BackupEngine {
    val mode: EngineMode
    suspend fun backupApk(sel: BackupSelection, outDir: java.io.File): ItemManifest = ItemManifest("apk", false, "当前引擎不支持", 0)
    suspend fun backupContacts(outDir: java.io.File): ItemManifest = ItemManifest("contacts", false, "当前引擎不支持", 0)
    suspend fun backupCallLog(outDir: java.io.File): ItemManifest = ItemManifest("calllog", false, "当前引擎不支持", 0)
    suspend fun backupSms(outDir: java.io.File): ItemManifest = ItemManifest("sms", false, "当前引擎不支持", 0)
    suspend fun backupMedia(outDir: java.io.File, sel: BackupSelection): ItemManifest = ItemManifest("media", false, "当前引擎不支持", 0)
}
