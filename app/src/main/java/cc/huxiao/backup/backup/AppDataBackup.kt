package cc.huxiao.backup.backup

import android.content.Context
import cc.huxiao.backup.core.ItemManifest
import cc.huxiao.backup.shizuku.ShizukuInstaller
import org.json.JSONObject
import java.io.File

/**
 * allowBackup 应用数据尝试备份（v1.5.0，Shizuku 档，Gemini 规划 Phase 2）。
 *
 * 现实降级（如实说明，不假装成功）：Android 12+/17 上 adb backup 路径
 * （bu backup）多数机型已不可用或需系统确认弹窗，大厂应用普遍
 * allowBackup=false 直接跳过。对 allowBackup=true 的已选应用逐个尝试：
 *  1. bu backup 导出 .ab（60 秒超时，挂起等确认则强杀并记录原因）；
 *  2. 外部数据目录 /sdcard/Android/data/<pkg> 与 obb（shell 可读部分）拷贝。
 * 任一成功即记入清单；全失败的应用在 detail 里列明跳过原因。
 * shell 身份写不了本应用私有 cacheDir，先落 getExternalFilesDir 再搬进暂存。
 */
object AppDataBackup {

    private fun safePkg(pkg: String): String? =
        pkg.takeIf { it.matches(Regex("[A-Za-z0-9._-]+")) }

    suspend fun export(ctx: Context, apps: List<InstalledApp>, outDir: File,
                       onProgress: ((done: Int, total: Int) -> Unit)? = null): ItemManifest {
        val item = ItemManifest("appdata", true, "", 0)
        val targets = apps.filter { it.allowBackup }
        val skippedNoFlag = apps.size - targets.size
        if (targets.isEmpty()) {
            item.detail = "已选应用均未开启 allowBackup（大厂应用基本不支持），无应用数据可备份"
            return item
        }
        if (ShizukuInstaller.state(ctx) != ShizukuInstaller.State.READY) {
            return item.fail("Shizuku 未就绪，应用数据备份跳过（${targets.size} 个 allowBackup 应用未备份）")
        }
        val bound = ShizukuInstaller.bind(ctx)
            ?: return item.fail("连接 Shizuku 服务失败，应用数据备份跳过")
        val (binder, conn) = bound
        val stageExt = File(ctx.getExternalFilesDir(null), "appdata-tmp").apply {
            deleteRecursively(); mkdirs()
        }
        val destDir = File(outDir, "appdata").apply { mkdirs() }
        val failures = mutableListOf<String>()
        var okCount = 0
        try {
            targets.forEachIndexed { idx, app ->
                onProgress?.invoke(idx, targets.size)
                val pkg = safePkg(app.pkg)
                if (pkg == null) { failures += "${app.label}：包名异常跳过"; return@forEachIndexed }
                var got = false
                // 1) bu backup（adb backup 路径，新系统多半失败/等确认）
                val abExt = File(stageExt, "$pkg.ab")
                val bu = ShizukuInstaller.shell(binder,
                    listOf("bu", "backup", "-f", abExt.absolutePath, pkg), 60_000)
                if (bu.ok && abExt.exists() && abExt.length() > 0) {
                    val dest = File(destDir, "$pkg.ab")
                    abExt.copyTo(dest, overwrite = true); abExt.delete()
                    item.add(JSONObject().put("path", "appdata/$pkg.ab")
                        .put("package", pkg).put("label", app.label)
                        .put("kind", "bu").put("size", dest.length()))
                    got = true
                }
                // 2) 外部数据/obb 目录（shell 可读部分）
                for ((src, kind) in listOf(
                    "/sdcard/Android/data/$pkg" to "extdata",
                    "/sdcard/Android/obb/$pkg" to "obb")) {
                    val tarExt = File(stageExt, "$pkg-$kind.tar")
                    val tar = ShizukuInstaller.shell(binder, listOf(
                        "sh", "-c",
                        "test -d $src && tar -cf ${tarExt.absolutePath} -C ${src.substringBeforeLast('/')} $pkg"),
                        120_000)
                    if (tar.ok && tarExt.exists() && tarExt.length() > 0) {
                        val dest = File(destDir, "$pkg-$kind.tar")
                        tarExt.copyTo(dest, overwrite = true); tarExt.delete()
                        item.add(JSONObject().put("path", "appdata/$pkg-$kind.tar")
                            .put("package", pkg).put("label", app.label)
                            .put("kind", kind).put("size", dest.length()))
                        got = true
                    } else tarExt.delete()
                }
                if (got) okCount++ else failures +=
                    "${app.label}：bu backup 与外部数据均不可用（${bu.output.lineSequence().firstOrNull() ?: "无输出"}）"
            }
            onProgress?.invoke(targets.size, targets.size)
        } finally {
            stageExt.deleteRecursively()
            ShizukuInstaller.unbind(ctx, conn)
        }
        item.detail = buildString {
            append("应用数据成功 $okCount/${targets.size} 个 allowBackup 应用")
            if (skippedNoFlag > 0) append("；$skippedNoFlag 个未开启 allowBackup 已跳过")
            if (failures.isNotEmpty()) append("；失败：${failures.joinToString("；")}")
        }
        if (okCount == 0 && targets.isNotEmpty()) item.ok = false
        return item
    }

    /** 恢复应用数据：bu restore + 外部数据 tar 解回；逐个报告，不假装成功 */
    suspend fun restore(ctx: Context, pkgDir: File, item: ItemManifest): Pair<Boolean, String> {
        if (item.entries.length() == 0) return true to "备份包无应用数据"
        if (ShizukuInstaller.state(ctx) != ShizukuInstaller.State.READY)
            return false to "Shizuku 未就绪，应用数据未恢复（先启动并授权 Shizuku）"
        val bound = ShizukuInstaller.bind(ctx)
            ?: return false to "连接 Shizuku 服务失败，应用数据未恢复"
        val (binder, conn) = bound
        val stageExt = File(ctx.getExternalFilesDir(null), "appdata-tmp").apply {
            deleteRecursively(); mkdirs()
        }
        var ok = 0; var total = 0
        val failures = mutableListOf<String>()
        try {
            for (i in 0 until item.entries.length()) {
                val e = item.entries.getJSONObject(i)
                val pkg = safePkg(e.optString("package")) ?: continue
                val src = File(pkgDir, e.optString("path"))
                if (!src.exists()) { failures += "$pkg：文件缺失"; continue }
                total++
                val staged = File(stageExt, src.name)
                src.copyTo(staged, overwrite = true)
                val result = when (e.optString("kind")) {
                    "bu" -> ShizukuInstaller.shell(binder,
                        listOf("bu", "restore", staged.absolutePath), 60_000)
                    "extdata" -> ShizukuInstaller.shell(binder, listOf("sh", "-c",
                        "mkdir -p /sdcard/Android/data && tar -xf ${staged.absolutePath} -C /sdcard/Android/data"),
                        120_000)
                    "obb" -> ShizukuInstaller.shell(binder, listOf("sh", "-c",
                        "mkdir -p /sdcard/Android/obb && tar -xf ${staged.absolutePath} -C /sdcard/Android/obb"),
                        120_000)
                    else -> ShizukuInstaller.InstallResult(false, "未知类型")
                }
                staged.delete()
                if (result.ok) ok++ else failures +=
                    "$pkg：${result.output.lineSequence().firstOrNull() ?: "失败"}"
            }
        } finally {
            stageExt.deleteRecursively()
            ShizukuInstaller.unbind(ctx, conn)
        }
        val detail = buildString {
            append("应用数据恢复 $ok/$total 项")
            if (failures.isNotEmpty()) append("；失败：${failures.joinToString("；")}")
            append("（bu restore 新系统可能需确认/不可用，失败项请用应用自带迁移）")
        }
        return (ok == total && total > 0) to detail
    }
}
