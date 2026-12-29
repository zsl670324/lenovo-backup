package cc.huxiao.backup.backup

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import cc.huxiao.backup.core.HashUtil
import cc.huxiao.backup.core.ItemManifest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object SmsBackup {

    fun isDefaultSms(ctx: Context): Boolean {
        if (ctx.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return false
        val rm = ctx.getSystemService(RoleManager::class.java) ?: return false
        return rm.isRoleHeld(RoleManager.ROLE_SMS)
    }

    fun canRequestRole(ctx: Context): Boolean =
        ctx.getSystemService(RoleManager::class.java)?.isRoleAvailable(RoleManager.ROLE_SMS) == true

    fun roleIntent(ctx: Context): android.content.Intent? {
        val rm = ctx.getSystemService(RoleManager::class.java) ?: return null
        if (!rm.isRoleAvailable(RoleManager.ROLE_SMS)) return null
        return rm.createRequestRoleIntent(RoleManager.ROLE_SMS)
    }

    fun export(ctx: Context, outDir: File): ItemManifest {
        if (ctx.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED)
            return ItemManifest("sms", false,
                "未获得默认短信应用角色，Android 9+ 只允许默认短信应用读取短信。请在备份页先「设为默认短信应用」再试。", 0)
        val item = ItemManifest("sms", true, "", 0)
        return try {
            val arr = JSONArray()
            ctx.contentResolver.query(Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.DATE_SENT,
                    Telephony.Sms.BODY, Telephony.Sms.TYPE, Telephony.Sms.READ),
                null, null, Telephony.Sms.DATE + " ASC")?.use { c ->
                while (c.moveToNext()) {
                    arr.put(JSONObject()
                        .put("address", c.getString(0) ?: "")
                        .put("date", c.getLong(1))
                        .put("date_sent", c.getLong(2))
                        .put("body", c.getString(3) ?: "")
                        .put("type", c.getInt(4))
                        .put("read", c.getInt(5)))
                }
            }
            val dest = File(outDir, "sms.json")
            dest.writeText(arr.toString(2))
            item.add(JSONObject().put("path", "sms.json").put("format", "json")
                .put("size", dest.length()).put("sha256", HashUtil.sha256(dest)))
            item.detail = "共 ${arr.length()} 条短信"
            item.count = arr.length()
            item
        } catch (e: SecurityException) {
            item.fail("读取短信被系统拒绝：请确认本 App 已是默认短信应用。")
        } catch (e: Exception) {
            item.fail("短信导出失败: ${e.message}")
        }
    }
}
