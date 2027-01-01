package cc.huxiao.backup.core

import android.util.Base64
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import org.json.JSONObject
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
        conn.setRequestProperty("User-Agent", "HuxiaoBackup/1.7.4")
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
            if (!(name.startsWith("huxiao-backup-") || name.startsWith("huxiao-photos-"))) continue
            if (!name.endsWith(".zip") && !name.endsWith(".zip.enc") && !name.endsWith("-config.enc") && !Regex(".*-config-\\d{4}\\.enc").matches(name)) continue
            val size = Regex("(?is)<(?:\\w+:)?getcontentlength>(\\d+)</(?:\\w+:)?getcontentlength>")
                .find(b)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            out += RemoteFile(name, href, size)
        }
        return out.sortedByDescending { it.name }
    }

    /**
     * 手动上传查重：远程同名文件大小。null = 不存在（404）；
     * 其他错误抛异常，如实报告，不误判为不存在。
     */
    fun remoteFileSize(remoteName: String): Long? {
        val conn = open(base + encodePath(remoteName), "PROPFIND")
        conn.setRequestProperty("Depth", "0")
        val code = conn.responseCode
        if (code == 404) { conn.disconnect(); return null }
        if (code !in 200..299) {
            conn.disconnect()
            throw IllegalStateException("WebDAV 查重失败：服务器返回 $code")
        }
        val xml = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
        conn.disconnect()
        return Regex("(?is)<(?:\\w+:)?getcontentlength>(\\d+)</(?:\\w+:)?getcontentlength>")
            .find(xml)?.groupValues?.get(1)?.toLongOrNull()
            ?: throw IllegalStateException("WebDAV 查重失败：响应无文件大小")
    }

    /** 远程文件实际大小（PROPFIND），不存在/失败返回 -1 */
    private fun remoteSize(url: String): Long = runCatching {
        val conn = open(url, "PROPFIND")
        conn.setRequestProperty("Depth", "0")
        if (conn.responseCode !in 200..299) { conn.disconnect(); return -1L }
        val xml = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
        conn.disconnect()
        Regex("(?is)<(?:\\w+:)?getcontentlength>(\\d+)</(?:\\w+:)?getcontentlength>")
            .find(xml)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
    }.getOrDefault(-1L)

    /**
     * 上传文件（PUT 流式）。v1.5.0 断点续传：本地记录 + 远程实际大小双确认，
     * 已有部分时用 Content-Range 续传剩余字节；服务端不支持/忽略 Range 时
     * 续传后大小校验不过则整文件重传，绝不把截断文件当成功。
     * 兼容性降级：坚果云/Alist/群晖对 Content-Range PUT 支持不一，
     * 不支持时自动降级全量重传（断点记录保留到成功为止）。
     */
    fun upload(file: File, remoteName: String,
               isCancelled: (() -> Boolean)? = null,
               resumeFile: File? = null,
               onProgress: (Int) -> Unit = {}) {
        val url = base + encodePath(remoteName)
        val total = file.length()
        val state = TransferState.load(resumeFile)?.takeIf {
            it.optString("name") == remoteName && it.optLong("size") == total
        }
        var offset = 0L
        if (state != null) {
            val remote = remoteSize(url)
            if (remote in 1 until total) offset = remote
            else if (remote == total) { // 上次其实已传完
                TransferState.clear(resumeFile); onProgress(100); return
            }
        }
        TransferState.save(resumeFile, JSONObject()
            .put("name", remoteName).put("size", total).put("offset", offset))
        var code = putOnce(url, file, offset, isCancelled, onProgress)
        if ((code == 409 || code == 404) && offset == 0L) {
            runCatching { val c = open(base, "MKCOL"); c.responseCode; c.disconnect() }
            code = putOnce(url, file, 0, isCancelled, onProgress)
        }
        if (offset > 0 && (code !in 200..299 || remoteSize(url) != total)) {
            // 服务端不支持 Range 续传（或忽略 Range 把文件截断）：全量重传兜底
            code = putOnce(url, file, 0, isCancelled, onProgress)
        }
        if (code !in 200..299) throw IllegalStateException(
            "上传失败：服务器返回 $code（断点已保留，下次自动续传）")
        if (remoteSize(url).let { it >= 0 && it != total }) throw IllegalStateException(
            "上传后大小校验不一致（断点已保留，下次自动续传）")
        TransferState.clear(resumeFile)
        onProgress(100)
    }

    private fun putOnce(url: String, file: File, offset: Long,
                        isCancelled: (() -> Boolean)?,
                        onProgress: (Int) -> Unit): Int {
        val total = file.length().coerceAtLeast(1)
        val len = file.length() - offset
        val conn = open(url, "PUT")
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/octet-stream")
        if (offset > 0) conn.setRequestProperty("Content-Range",
            "bytes $offset-${file.length() - 1}/${file.length()}")
        conn.setFixedLengthStreamingMode(len)
        var sent = offset
        var lastPercent = -1
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            conn.outputStream.use { out: OutputStream ->
                val buf = ByteArray(65536)
                var remaining = len
                while (remaining > 0) {
                    if (isCancelled?.invoke() == true)
                        throw kotlinx.coroutines.CancellationException("已取消")
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n)
                    sent += n; remaining -= n
                    val p = (sent * 100 / total).toInt()
                    if (p != lastPercent) { lastPercent = p; onProgress(p) }
                }
            }
        }
        val code = conn.responseCode
        conn.disconnect()
        return code
    }

    /**
     * 下载远程文件到本地（GET）。v1.5.0 断点续传：dest 已有部分且记录匹配时
     * Range 续写；服务端忽略 Range（返回 200）则从头写。失败保留部分文件
     * 与记录，下次自动续。dest 建议用 .part 后缀，完成后由调用方改名。
     */
    fun download(remote: RemoteFile, dest: File,
                 isCancelled: (() -> Boolean)? = null,
                 resumeFile: File? = null,
                 onProgress: (Int) -> Unit = {}) {
        val url = if (remote.href.startsWith("http")) remote.href
            else base + encodePath(remote.name)
        val state = TransferState.load(resumeFile)?.takeIf {
            it.optString("name") == remote.name && it.optLong("size") == remote.size
        }
        var offset = if (state != null && dest.exists() && remote.size > 0)
            minOf(dest.length(), remote.size) else 0L
        if (offset == remote.size && remote.size > 0) {
            TransferState.clear(resumeFile); onProgress(100); return
        }
        val conn = open(url, "GET")
        if (offset > 0) conn.setRequestProperty("Range", "bytes=$offset-")
        val code = conn.responseCode
        if (code == 200 && offset > 0) offset = 0 // 服务端忽略 Range
        else if (code != 200 && code != 206) {
            conn.disconnect()
            throw IllegalStateException("下载失败：服务器返回 $code（断点已保留）")
        }
        TransferState.save(resumeFile, JSONObject()
            .put("name", remote.name).put("size", remote.size))
        val total = remote.size.coerceAtLeast(1)
        var got = offset
        var lastPercent = -1
        conn.inputStream.buffered().use { ins ->
            java.io.FileOutputStream(dest, offset > 0).buffered().use { out ->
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
        if (remote.size > 0 && dest.length() != remote.size)
            throw IllegalStateException(
                "下载不完整：${dest.length()}/${remote.size}（断点已保留，下次自动续传）")
        TransferState.clear(resumeFile)
        onProgress(100)
    }
}
