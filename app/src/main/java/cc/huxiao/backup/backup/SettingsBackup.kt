package cc.huxiao.backup.backup

import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.provider.Settings
import cc.huxiao.backup.core.HashUtil
import cc.huxiao.backup.core.ItemManifest
import org.json.JSONObject
import java.io.File

/**
 * 系统设置备份/恢复：只做公开可写白名单。
 * - 铃声/通知音/闹钟音 URI（RingtoneManager，写需 WRITE_SETTINGS 授权）
 * - Settings.System：亮度、亮度模式、自动旋转、息屏时间、字体缩放、触感/音效开关
 * - Settings.Global 动画缩放：普通应用无写权限，恢复时尝试写、失败跳过并报告
 */
object SettingsBackup {

    private val SYSTEM_INT_KEYS = listOf(
        Settings.System.SCREEN_BRIGHTNESS,
        Settings.System.SCREEN_BRIGHTNESS_MODE,
        Settings.System.ACCELEROMETER_ROTATION,
        Settings.System.SCREEN_OFF_TIMEOUT,
        Settings.System.HAPTIC_FEEDBACK_ENABLED,
        Settings.System.SOUND_EFFECTS_ENABLED,
    )
    private val GLOBAL_FLOAT_KEYS = listOf(
        Settings.Global.WINDOW_ANIMATION_SCALE,
        Settings.Global.TRANSITION_ANIMATION_SCALE,
        Settings.Global.ANIMATOR_DURATION_SCALE,
    )

    fun canWrite(ctx: Context): Boolean = Settings.System.canWrite(ctx)

    fun writeSettingsIntent(ctx: Context): Intent =
        Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + ctx.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun export(ctx: Context, outDir: File): ItemManifest {
        val item = ItemManifest("settings", true, "", 0)
        return try {
            val root = JSONObject()
            val ringtones = JSONObject()
            for ((name, type) in listOf(
                "ringtone" to RingtoneManager.TYPE_RINGTONE,
                "notification" to RingtoneManager.TYPE_NOTIFICATION,
                "alarm" to RingtoneManager.TYPE_ALARM)) {
                val uri = runCatching {
                    RingtoneManager.getActualDefaultRingtoneUri(ctx, type)?.toString()
                }.getOrNull()
                if (!uri.isNullOrEmpty()) ringtones.put(name, uri)
            }
            root.put("ringtones", ringtones)
            val system = JSONObject()
            for (key in SYSTEM_INT_KEYS) {
                runCatching { Settings.System.getInt(ctx.contentResolver, key) }
                    .getOrNull()?.let { system.put(key, it) }
            }
            runCatching { Settings.System.getFloat(ctx.contentResolver, Settings.System.FONT_SCALE) }
                .getOrNull()?.let { system.put(Settings.System.FONT_SCALE, it.toDouble()) }
            root.put("system", system)
            val global = JSONObject()
            for (key in GLOBAL_FLOAT_KEYS) {
                runCatching { Settings.Global.getFloat(ctx.contentResolver, key) }
                    .getOrNull()?.let { global.put(key, it.toDouble()) }
            }
            root.put("global", global)
            val dest = File(outDir, "settings.json")
            dest.writeText(root.toString(2))
            val n = ringtones.length() + system.length() + global.length()
            item.add(JSONObject().put("path", "settings.json").put("format", "json")
                .put("size", dest.length()).put("sha256", HashUtil.sha256(dest)))
            item.detail = "共 $n 项公开设置（铃声/亮度/旋转/动画缩放等）"
            item.count = n
            item
        } catch (e: Exception) {
            item.fail("系统设置导出失败: ${e.message}")
        }
    }

    /** 返回 (写回成功, 跳过/失败, 说明)；逐项写，写不了跳过不中断 */
    fun restore(ctx: Context, pkgDir: File): Triple<Int, Int, String> {
        val f = File(pkgDir, "settings.json")
        if (!f.exists()) throw IllegalStateException("备份包中没有 settings.json")
        val root = JSONObject(f.readText())
        var ok = 0; var skipped = 0
        val notes = mutableListOf<String>()
        val writable = canWrite(ctx)
        if (!writable) notes += "未授予「修改系统设置」权限，铃声与 System 项无法写回（设置页可授权）"

        val ringtones = root.optJSONObject("ringtones") ?: JSONObject()
        for ((name, type) in listOf(
            "ringtone" to RingtoneManager.TYPE_RINGTONE,
            "notification" to RingtoneManager.TYPE_NOTIFICATION,
            "alarm" to RingtoneManager.TYPE_ALARM)) {
            val uriStr = ringtones.optString(name)
            if (uriStr.isEmpty()) continue
            val done = writable && runCatching {
                RingtoneManager.setActualDefaultRingtoneUri(ctx, type, Uri.parse(uriStr)); true
            }.getOrDefault(false)
            if (done) ok++ else skipped++
        }
        val system = root.optJSONObject("system") ?: JSONObject()
        val keys = system.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val done = writable && runCatching {
                if (key == Settings.System.FONT_SCALE)
                    Settings.System.putFloat(ctx.contentResolver, key, system.getDouble(key).toFloat())
                else
                    Settings.System.putInt(ctx.contentResolver, key, system.getInt(key))
            }.getOrDefault(false)
            if (done) ok++ else skipped++
        }
        val global = root.optJSONObject("global") ?: JSONObject()
        val gKeys = global.keys()
        while (gKeys.hasNext()) {
            val key = gKeys.next()
            // Global 写需 WRITE_SECURE_SETTINGS（签名权限），普通应用基本写不了，如实跳过
            val done = runCatching {
                Settings.Global.putFloat(ctx.contentResolver, key, global.getDouble(key).toFloat())
            }.getOrDefault(false)
            if (done) ok++ else { skipped++; notes += "动画缩放等 Global 项无写权限，已跳过" }
        }
        return Triple(ok, skipped, notes.distinct().joinToString("；"))
    }
}
