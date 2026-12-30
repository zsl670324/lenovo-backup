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
 * allowBackup=false 直接跳过。对 allowBackup=true 的已选应用：
 *  1. 一次 bu backup 带全部包名导出合并 .ab——AOSP bu 解析器接受多个
 *     PACKAGE 参数、单次 adbBackup 调用，系统「完全备份」确认弹窗只弹
 *     一次、只输一次密码（bu 无 -p/--password 密码参数，未知 flag 会被
 *     忽略，密码只能在系统弹窗里输，无法预填/自动填）；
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
        var failCount = 0
        val okLabels = mutableListOf<String>()
        var buOk = false
        var buTried = false
        val buPkgs = mutableSetOf<String>()
        try {
            // 1) 一次多包 bu backup：系统确认弹窗只弹一次、密码只输一次
            val valid = targets.mapNotNull { app ->
                safePkg(app.pkg)?.let { app to it }
                    ?: run { failCount++; null }
            }
            // 一次合并 bu 尝试；成功返回 true 并记入清单
            suspend fun tryBu(list: List<Pair<InstalledApp, String>>): Boolean {
                if (list.isEmpty()) return false
                buTried = true
                val abExt = File(stageExt, "all.ab")
                // bu 数据流走 stdout，用重定向落文件
                val cmd = "bu backup -noapk -noobb -noshared -nowidgets " +
                    list.joinToString(" ") { it.second } +
                    " > ${abExt.absolutePath}"
                val timeout = (10 * 60_000L + list.size * 120_000L).coerceAtMost(60 * 60_000L)
                val bu = ShizukuInstaller.shell(binder, listOf("sh", "-c", cmd), timeout)
                val head = runCatching {
                    val buf = ByteArray(14)
                    abExt.inputStream().use { ins ->
                        var n = 0
                        while (n < buf.size) {
                            val r = ins.read(buf, n, buf.size - n)
                            if (r < 0) break; n += r
                        }
                    }
                    String(buf)
                }.getOrDefault("")
                val ok = bu.ok && abExt.exists() && abExt.length() > 0 &&
                    head.startsWith("ANDROID BACKUP")
                if (ok) {
                    val dest = File(destDir, "all.ab")
                    abExt.copyTo(dest, overwrite = true)
                    item.add(JSONObject().put("path", "appdata/all.ab")
                        .put("package", "")
                        .put("packages", org.json.JSONArray(list.map { it.second }))
                        .put("label", "合并应用数据（${list.size} 个应用）")
                        .put("kind", "bu").put("size", dest.length()))
                }
                abExt.delete()
                if (ok) buPkgs += list.map { it.second }
                return ok
            }
            if (valid.isNotEmpty()) {
                onProgress?.invoke(0, targets.size)
                buOk = tryBu(valid)
                if (!buOk) {
                    // 合并列表含系统应用（Gboard/Gmail 等）时系统备份服务可能
                    // 整单拒绝（Unable to invoke backup manager）；排除系统应用重试一次
                    val nonSystem = valid.filter { !it.first.isSystem }
                    if (nonSystem.isNotEmpty() && nonSystem.size < valid.size)
                        buOk = tryBu(nonSystem)
                }
            }
            // 2) 外部数据/obb 逐个拷贝（无系统弹窗）
            valid.forEachIndexed { idx, (app, pkg) ->
                onProgress?.invoke(idx, targets.size)
                var got = pkg in buPkgs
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
                if (got) okLabels += app.label else failCount++
            }
            onProgress?.invoke(targets.size, targets.size)
        } finally {
            stageExt.deleteRecursively()
            ShizukuInstaller.unbind(ctx, conn)
        }
        item.detail = buildString {
            // 只列成功名单，失败只报数量（用户要求，结果别太长）
            append("应用数据成功 ${okLabels.size}/${targets.size}")
            if (okLabels.isNotEmpty()) append("：${okLabels.joinToString("、")}")
            if (failCount > 0) append("；失败 $failCount 个")
            if (skippedNoFlag > 0) append("；$skippedNoFlag 个未开启 allowBackup 已跳过")
            if (buTried && !buOk)
                append("。系统备份服务不可用（bu 失败），成功的是外部数据")
            else if (buOk) append("。含系统备份（bu）数据")
        }
        if (okLabels.isEmpty() && targets.isNotEmpty()) item.ok = false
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
                // 合并包 package 为空、packages 为数组；旧版逐包条目 package 有值
                val pkg = safePkg(e.optString("package")) ?: "all"
                val src = File(pkgDir, e.optString("path"))
                if (!src.exists()) { failures += "$pkg：文件缺失"; continue }
                total++
                val staged = File(stageExt, src.name)
                src.copyTo(staged, overwrite = true)
                val result = when (e.optString("kind")) {
                    // bu restore 数据流走 stdin；合并包只弹一次确认、输一次密码
                    "bu" -> ShizukuInstaller.shell(binder, listOf("sh", "-c",
                        "bu restore < ${staged.absolutePath}"), 30 * 60_000L)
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
