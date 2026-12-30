package cc.huxiao.backup.core

import android.util.Base64
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 标准 WebDAV 客户端（Basic Auth + PROPFIND/PUT/GET/MKCOL），无第三方依赖。
 * 兼容坚果云 / Alist / 群晖。虎啸网盘不是 WebDAV，不要往那填。
 * 密码只用于请求头，不写日志。
 */
class WebDavClient(baseUrl: String, private val user: String, private val password: String) {

    private val base = baseUrl.trim().trimEnd('/') + "/"

    data class RemoteFile(val name: String, val href: String, val size: Long)

    private fun authHeader(): String =
        "Basic " + Base64.encodeToString("$user:$password".toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP)

    private fun open(url: String, method: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("Authorization", authHeader())
        conn.setRequestProperty("User-Agent", "HuxiaoBackup/1.4.5")
        return conn
    }

    private fun encodePath(name: String): String =
        name.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    /** 测试连接：PROPFIND Depth 0，207/200 视为通 */
    fun test(): String {
        val conn = open(base, "PROPFIND")
        conn.setRequestProperty("Depth", "0")
        val code = conn.responseCode
        conn.disconnect()
        return when (code) {
            200, 207 -> "连接成功"
            401, 403 -> throw IllegalStateException("认证失败（$code）：检查账号/密码（坚果云需用应用密码）")
            404 -> throw IllegalStateException("地址不存在（404）：检查 WebDAV 地址路径")
            else -> throw IllegalStateException("服务器返回 $code")
        }
    }

    /** 列出目录下的备份包（.zip / .zip.enc），按名称倒序（新在前） */
    fun listBackups(): List<RemoteFile> {
        val conn = open(base, "PROPFIND")
        conn.setRequestProperty("Depth", "1")
        conn.setRequestProperty("Content-Type", "application/xml; charset=utf-8")
        conn.doOutput = true
        val body = """<?xml version="1.0" encoding="utf-8"?>
            <propfind xmlns="DAV:"><prop><displayname/><getcontentlength/><resourcetype/></prop></propfind>"""
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        if (code != 207 && code != 200) {
            conn.disconnect()
            throw IllegalStateException("列目录失败：服务器返回 $code")
        }
        val xml = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
        conn.disconnect()
        val out = mutableListOf<RemoteFile>()
        // 轻量解析 multistatus：按 response 块取 href/displayname/getcontentlength
        val blocks = xml.split(Regex("(?i)<(?:\\w+:)?response[\\s>]")).drop(1)
        for (b in blocks) {
            val href = Regex("(?is)<(?:\\w+:)?href>(.*?)</(?:\\w+:)?href>")
                .find(b)?.groupValues?.get(1)?.trim() ?: continue
            val isCollection = Regex("(?is)<(?:\\w+:)?collection\\s*/>").containsMatchIn(b)
            if (isCollection) continue
            val display = Regex("(?is)<(?:\\w+:)?displayname>(.*?)</(?:\\w+:)?displayname>")
                .find(b)?.groupValues?.get(1)?.trim()?.ifEmpty { null }
            val name = display ?: href.trimEnd('/').substringAfterLast('/')
                .let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            if (!name.startsWith("huxiao-backup-")) continue
            if (!name.endsWith(".zip") && !name.endsWith(".zip.enc")) continue
            val size = Regex("(?is)<(?:\\w+:)?getcontentlength>(\\d+)</(?:\\w+:)?getcontentlength>")
                .find(b)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            out += RemoteFile(name, href, size)
        }
        return out.sortedByDescending { it.name }
    }

    /** 上传文件（PUT，流式，带进度回调 percent）；父目录不存在时先 MKCOL 一次重试 */
    fun upload(file: File, remoteName: String,
               isCancelled: (() -> Boolean)? = null,
               onProgress: (Int) -> Unit = {}) {
        val url = base + encodePath(remoteName)
        var code = putOnce(url, file, isCancelled, onProgress)
        if (code == 409 || code == 404) {
            // 父集合不存在：尝试建 base 目录后重试
            runCatching { val c = open(base, "MKCOL"); c.responseCode; c.disconnect() }
            code = putOnce(url, file, isCancelled, onProgress)
        }
        if (code !in 200..299) throw IllegalStateException("上传失败：服务器返回 $code")
    }

    private fun putOnce(url: String, file: File,
                        isCancelled: (() -> Boolean)?,
                        onProgress: (Int) -> Unit): Int {
        val conn = open(url, "PUT")
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/octet-stream")
        conn.setFixedLengthStreamingMode(file.length())
        val total = file.length().coerceAtLeast(1)
        var sent = 0L
        var lastPercent = -1
        file.inputStream().buffered().use { ins ->
            conn.outputStream.use { out: OutputStream ->
                val buf = ByteArray(65536)
                while (true) {
                    if (isCancelled?.invoke() == true)
                        throw kotlinx.coroutines.CancellationException("已取消")
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    sent += n
                    val p = (sent * 100 / total).toInt()
                    if (p != lastPercent) { lastPercent = p; onProgress(p) }
                }
            }
        }
        val code = conn.responseCode
        conn.disconnect()
        return code
    }

    /** 下载远程文件到本地（GET，带进度） */
    fun download(remote: RemoteFile, dest: File,
                 isCancelled: (() -> Boolean)? = null,
                 onProgress: (Int) -> Unit = {}) {
        val url = if (remote.href.startsWith("http")) remote.href
            else base + encodePath(remote.name)
        val conn = open(url, "GET")
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            throw IllegalStateException("下载失败：服务器返回 $code")
        }
        val total = conn.contentLengthLong.coerceAtLeast(1)
        var got = 0L
        var lastPercent = -1
        conn.inputStream.buffered().use { ins ->
            dest.outputStream().buffered().use { out ->
                val buf = ByteArray(65536)
                while (true) {
                    if (isCancelled?.invoke() == true)
                        throw kotlinx.coroutines.CancellationException("已取消")
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    got += n
                    val p = (got * 100 / total).toInt().coerceIn(0, 100)
                    if (p != lastPercent) { lastPercent = p; onProgress(p) }
                }
            }
        }
        conn.disconnect()
    }
}
