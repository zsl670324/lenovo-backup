package cc.huxiao.backup

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** 在线更新：查 GitHub Releases（releases.atom 免 API 限流），下载 APK 后调系统安装。 */
object UpdateManager {
    private const val ATOM_URL = "https://github.com/zsl670324/lenovo-backup/releases.atom"

    data class UpdateInfo(val version: String, val apkUrl: String)

    private fun fetch(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.setRequestProperty("User-Agent", "HuxiaoBackup")
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    /** 返回最新版本信息；无更新或失败返回 null（失败原因经 onError 回调）。 */
    fun check(currentVersion: String, onError: (String) -> Unit): UpdateInfo? {
        val xml = try { fetch(ATOM_URL) } catch (e: Exception) {
            onError("检查失败：${e.message}"); return null
        }
        val tag = Regex("/releases/tag/v([0-9]+\\.[0-9]+\\.[0-9]+)").find(xml)?.groupValues?.get(1)
            ?: run { onError("未找到版本信息"); return null }
        if (!isNewer(tag, currentVersion)) return null
        val apk = Regex("href=\"([^\"]*?/releases/download/[^\"]*?\\.apk)\"").find(xml)?.groupValues?.get(1)
            ?: "https://github.com/zsl670324/lenovo-backup/releases/download/v$tag/huxiao-backup.apk"
        return UpdateInfo(tag, apk)
    }

    private fun isNewer(remote: String, current: String): Boolean {
        val r = remote.split(".").map { it.toIntOrNull() ?: 0 }
        val c = current.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(r.size, c.size)) {
            val rv = r.getOrElse(i) { 0 }; val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    /** 下载 APK 到缓存并拉起系统安装器。进度 0-100 经 onProgress 回调。 */
    fun downloadAndInstall(context: Context, info: UpdateInfo,
                           onProgress: (Int) -> Unit, onError: (String) -> Unit) {
        try {
            val dir = File(context.cacheDir, "update").apply { mkdirs() }
            val file = File(dir, "huxiao-backup-${info.version}.apk")
            val conn = URL(info.apkUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000; conn.readTimeout = 60000
            conn.setRequestProperty("User-Agent", "HuxiaoBackup")
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024); var done = 0L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        output.write(buf, 0, n); done += n
                        if (total > 0) onProgress((done * 100 / total).toInt())
                    }
                }
            }
            val uri = FileProvider.getUriForFile(context, "cc.huxiao.backup.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            onError("下载失败：${e.message}")
        }
    }
}
