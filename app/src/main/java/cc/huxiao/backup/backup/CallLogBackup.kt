package cc.huxiao.backup.backup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import cc.huxiao.backup.core.HashUtil
import cc.huxiao.backup.core.ItemManifest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object CallLogBackup {
    fun export(ctx: Context, outDir: File): ItemManifest {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED)
            return ItemManifest("calllog", false, "未授予通话记录权限", 0)
        val item = ItemManifest("calllog", true, "", 0)
        return try {
            val arr = JSONArray()
            ctx.contentResolver.query(CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.DURATION,
                    CallLog.Calls.TYPE, CallLog.Calls.CACHED_NAME),
                null, null, CallLog.Calls.DATE + " ASC")?.use { c ->
                while (c.moveToNext()) {
                    arr.put(JSONObject()
                        .put("number", c.getString(0) ?: "")
                        .put("date", c.getLong(1))
                        .put("duration", c.getLong(2))
                        .put("type", c.getInt(3))
                        .put("name", c.getString(4) ?: ""))
                }
            }
            val dest = File(outDir, "calllog.json")
            dest.writeText(arr.toString(2))
            item.add(JSONObject().put("path", "calllog.json").put("format", "json")
                .put("size", dest.length()).put("sha256", HashUtil.sha256(dest)))
            item.detail = "共 ${arr.length()} 条通话记录"
            item.count = arr.length()
            item
        } catch (e: Exception) {
            item.fail("通话记录导出失败: ${e.message}")
        }
    }
}
