package cc.huxiao.backup.backup

import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.os.Process
import cc.huxiao.backup.core.HashUtil
import cc.huxiao.backup.core.ItemManifest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 桌面清单（降级实现）：ZUI 桌面布局/小部件第三方应用读不到、更恢复不了。
 * 能做的是导出已安装应用清单 + 默认桌面包名 + 可读到的快捷方式，
 * 恢复页展示供手动对照摆回。读不到的明确标注，不假装可恢复。
 */
object LauncherBackup {

    fun export(ctx: Context, outDir: File): ItemManifest {
        val item = ItemManifest("launcher", true, "", 0)
        return try {
            val root = JSONObject()
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val homePkg = runCatching {
                ctx.packageManager.resolveActivity(homeIntent, 0)?.activityInfo?.packageName
            }.getOrNull() ?: ""
            root.put("default_launcher", homePkg)
            root.put("layout_note",
                "ZUI 桌面布局与小部件无法由第三方应用读取/恢复，此清单仅供换机后手动对照摆放")

            val apps = JSONArray()
            for (app in ApkBackup.listAllApps(ctx).filter { !it.isSystem }) {
                apps.put(JSONObject()
                    .put("label", app.label).put("package", app.pkg)
                    .put("versionName", app.versionName))
            }
            root.put("apps", apps)

            // 快捷方式：LauncherApps.getShortcuts 只有默认桌面能读，非默认桌面抛 SecurityException
            var shortcutNote = ""
            val shortcuts = JSONArray()
            try {
                val la = ctx.getSystemService(LauncherApps::class.java)
                val query = LauncherApps.ShortcutQuery()
                    .setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                        LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                        LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
                val list: List<ShortcutInfo> = la?.getShortcuts(query, Process.myUserHandle())
                    ?: emptyList()
                for (s in list) {
                    shortcuts.put(JSONObject()
                        .put("package", s.`package`)
                        .put("id", s.id)
                        .put("label", s.shortLabel?.toString() ?: "")
                        .put("pinned", s.isPinned))
                }
                if (list.isEmpty()) shortcutNote = "未读到快捷方式（多半因为本应用不是默认桌面）"
            } catch (e: Exception) {
                shortcutNote = "快捷方式读不到（${e.javaClass.simpleName}）：只有默认桌面能读，本应用不是默认桌面"
            }
            root.put("shortcuts", shortcuts)
            root.put("shortcut_note", shortcutNote)

            val dest = File(outDir, "launcher.json")
            dest.writeText(root.toString(2))
            item.add(JSONObject().put("path", "launcher.json").put("format", "json")
                .put("size", dest.length()).put("sha256", HashUtil.sha256(dest)))
            item.detail = "应用清单 ${apps.length()} 个、快捷方式 ${shortcuts.length()} 个" +
                "（布局/小部件无法自动恢复，清单供手动对照）"
            item.count = apps.length()
            item
        } catch (e: Exception) {
            item.fail("桌面清单导出失败: ${e.message}")
        }
    }
}
