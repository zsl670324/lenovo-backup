package cc.huxiao.backup.backup

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import cc.huxiao.backup.core.HashUtil
import cc.huxiao.backup.core.ItemManifest
import org.json.JSONObject
import java.io.File

data class InstalledApp(
    val pkg: String, val label: String, val versionName: String,
    val versionCode: Long, val icon: Drawable?, val sourceDirs: List<String>,
    val isSystem: Boolean = false,
)

object ApkBackup {
    /** 列出全部应用（含系统应用，isSystem 标记）；界面默认只显示用户应用。 */
    fun listAllApps(ctx: Context): List<InstalledApp> {
        val pm = ctx.packageManager
        val flags = PackageManager.GET_META_DATA
        val self = ctx.packageName
        val out = mutableListOf<InstalledApp>()
        for (info in pm.getInstalledPackages(flags)) {
            val ai = info.applicationInfo ?: continue
            if (ai.packageName == self) continue
            out += InstalledApp(
                pkg = ai.packageName,
                label = ai.loadLabel(pm).toString(),
                versionName = info.versionName ?: "?",
                versionCode = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong(),
                icon = ai.loadIcon(pm),
                sourceDirs = listOfNotNull(ai.sourceDir) + (ai.splitSourceDirs?.toList() ?: emptyList()),
                isSystem = ai.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            )
        }
        return out.sortedWith(compareBy({ it.isSystem }, { it.label }))
    }

    fun export(ctx: Context, app: InstalledApp, outDir: File): ItemManifest {
        val item = ItemManifest("apk", true, "", 0)
        return try {
            var idx = 0
            for (src in app.sourceDirs) {
                val name = "${app.pkg}_${idx}.apk"
                val dest = File(outDir, name)
                val sha = java.util.zip.ZipFile(src).let {
                    it.close(); HashUtil.sha256(File(src))
                }
                File(src).copyTo(dest, overwrite = true)
                item.add(JSONObject()
                    .put("path", "apk/$name")
                    .put("package", app.pkg)
                    .put("label", app.label)
                    .put("versionName", app.versionName)
                    .put("versionCode", app.versionCode)
                    .put("isSplit", idx > 0)
                    .put("isSystem", app.isSystem)
                    .put("size", dest.length())
                    .put("sha256", HashUtil.sha256(dest)))
                idx++
            }
            item
        } catch (e: Exception) {
            item.fail("导出失败: ${e.message}")
        }
    }
}
