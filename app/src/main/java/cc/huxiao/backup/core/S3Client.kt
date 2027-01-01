package cc.huxiao.backup.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class S3ConfigData(val endpoint: String, val region: String, val bucket: String,
                        val accessKey: String, val secretKey: String,
                        val prefix: String = "")

/**
 * S3 兼容对象存储客户端（v1.5.0）：SigV4 签名、path-style 地址
 * （endpoint/bucket/key），兼容阿里 OSS / 腾讯 COS / 七牛 / MinIO 等
 * 提供 S3 兼容接口的服务。不接百度/阿里云盘等需注册开发者审核的官方 API。
 * 大包分片上传（16MB/片）+ 断点记录（uploadId/已完成分片 ETag 存本地），
 * 断线后下次同名同大小自动续传未完成分片；下载 Range 断点续传。
 * 密钥只用于签名，不写日志。降级：个别服务只支持 virtual-hosted 风格时
 * path-style 可能失败，错误信息会如实返回服务端响应。
 */
class S3Client(private val cfg: S3ConfigData) {

    data class RemoteFile(val name: String, val size: Long)

    private val endpoint = cfg.endpoint.trim().trimEnd('/')
    private val prefix = cfg.prefix.trim().trim('/').let { if (it.isEmpty()) "" else "$it/" }
    private val partSize = 8L * 1024 * 1024

    private fun enc(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20").replace("*", "%2A")
            .replace("%7E", "~")

    private fun keyPath(key: String): String =
        key.split('/').joinToString("/") { enc(it) }

    private fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }

    private fun hmac(key: ByteArray, data: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(key, "HmacSHA256"))
        }.doFinal(data.toByteArray(Charsets.UTF_8))

    /**
     * 发起签名请求。query 为已排序的原始键值对（值可为空串，如 uploads=）。
     * bodyLength >= 0 时调用方随后往 conn.outputStream 写该长度字节。
     */
    private fun open(method: String, key: String,
                     query: List<Pair<String, String>> = emptyList(),
                     bodyLength: Long = -1,
                     extraHeaders: Map<String, String> = emptyMap()): HttpURLConnection {
        val path = "/" + enc(cfg.bucket.trim()) +
            if (key.isEmpty()) "" else "/" + keyPath(key)
        val queryString = query.joinToString("&") { "${enc(it.first)}=${enc(it.second)}" }
        val url = endpoint + path + if (queryString.isEmpty()) "" else "?$queryString"
        val host = URL(endpoint).host + (URL(endpoint).port.let {
            if (it > 0) ":$it" else ""
        })
        val now = Date()
        val amzDate = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(now)
        val dateStamp = amzDate.substring(0, 8)
        val payloadHash = "UNSIGNED-PAYLOAD"
        val headers = sortedMapOf(
            "host" to host,
            "x-amz-content-sha256" to payloadHash,
            "x-amz-date" to amzDate)
        headers.putAll(extraHeaders.mapKeys { it.key.lowercase() })
        val canonicalHeaders = headers.entries.joinToString("") { "${it.key}:${it.value.trim()}\n" }
        val signedHeaders = headers.keys.joinToString(";")
        val canonicalRequest = listOf(method, path, queryString, canonicalHeaders,
            signedHeaders, payloadHash).joinToString("\n")
        val scope = "$dateStamp/${cfg.region.trim()}/s3/aws4_request"
        val stringToSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n" +
            sha256Hex(canonicalRequest.toByteArray(Charsets.UTF_8))
        var k = hmac(("AWS4" + cfg.secretKey).toByteArray(Charsets.UTF_8), dateStamp)
        k = hmac(k, cfg.region.trim()); k = hmac(k, "s3"); k = hmac(k, "aws4_request")
        val signature = hmac(k, stringToSign).joinToString("") { "%02x".format(it) }
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 20_000
        conn.readTimeout = 300_000
        conn.setRequestProperty("Authorization",
            "AWS4-HMAC-SHA256 Credential=${cfg.accessKey.trim()}/$scope, " +
                "SignedHeaders=$signedHeaders, Signature=$signature")
        conn.setRequestProperty("x-amz-content-sha256", payloadHash)
        conn.setRequestProperty("x-amz-date", amzDate)
        conn.setRequestProperty("User-Agent", "HuxiaoBackup/1.7.4")
        extraHeaders.forEach { (k2, v) -> conn.setRequestProperty(k2, v) }
        if (bodyLength >= 0) {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(bodyLength)
        }
        return conn
    }

    private fun readBody(conn: HttpURLConnection): String = runCatching {
        val stream = if (conn.responseCode in 200..299) conn.inputStream
            else conn.errorStream
        stream?.bufferedReader(Charsets.UTF_8)?.readText() ?: ""
    }.getOrDefault("")

    private fun check(conn: HttpURLConnection, what: String): String {
        val code = conn.responseCode
        val body = readBody(conn)
        conn.disconnect()
        if (code !in 200..299) throw IllegalStateException(
            "$what 失败：服务器返回 $code ${body.take(200)}")
        return body
    }

    /** 测试连接：列 bucket 前缀（最多 1 个） */
    fun test(): String {
        val conn = open("GET", "", listOf(
            "list-type" to "2", "max-keys" to "1", "prefix" to prefix))
        check(conn, "S3 连接")
        return "连接成功"
    }

    /** 清理未完成分片上传残留（失败上传占空间）：列出并逐个 Abort，返回清理个数 */
    fun abortIncompleteUploads(): Int {
        val conn = open("GET", "", listOf("uploads" to ""))
        val xml = check(conn, "S3 列未完成上传")
        var count = 0
        for (block in xml.split("<Upload>").drop(1)) {
            val key = Regex("<Key>(.*?)</Key>").find(block)?.groupValues?.get(1) ?: continue
            val id = Regex("<UploadId>(.*?)</UploadId>").find(block)?.groupValues?.get(1) ?: continue
            val c = open("DELETE", key, listOf("uploadId" to id), bodyLength = 0)
            check(c, "S3 中止分片上传")
            count++
        }
        return count
    }

    fun listBackups(): List<RemoteFile> {
        val conn = open("GET", "", listOf(
            "list-type" to "2", "max-keys" to "1000", "prefix" to prefix))
        val xml = check(conn, "S3 列目录")
        val out = mutableListOf<RemoteFile>()
        for (block in xml.split("<Contents>").drop(1)) {
            val key = Regex("<Key>(.*?)</Key>").find(block)?.groupValues?.get(1) ?: continue
            val name = key.substringAfterLast('/')
            if (!(name.startsWith("huxiao-backup-") || name.startsWith("huxiao-photos-"))) continue
            if (!name.endsWith(".zip") && !name.endsWith(".zip.enc") && !name.endsWith("-config.enc") && !Regex(".*-config-\\d{4}\\.enc").matches(name)) continue
            val size = Regex("<Size>(\\d+)</Size>").find(block)
                ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            out += RemoteFile(name, size)
        }
        return out.sortedByDescending { it.name }
    }

    /** 手动上传查重：HEAD 远程同名对象大小，null = 不存在（404）；其他错误抛异常 */
    fun remoteFileSize(remoteName: String): Long? {
        val conn = open("HEAD", prefix + remoteName)
        val code = conn.responseCode
        val len = conn.getHeaderField("Content-Length")?.toLongOrNull()
        conn.disconnect()
        return when {
            code == 404 -> null
            code in 200..299 -> len
                ?: throw IllegalStateException("S3 查重失败：响应无文件大小")
            else -> throw IllegalStateException("S3 查重失败：服务器返回 $code")
        }
    }

    /**
     * 上传：>16MB 走 multipart 分片（断点续传），小文件单 PUT。
     * resumeFile 记录 uploadId 与已完成分片，断线保留、下次续传，完成删除。
     */
    fun upload(file: File, remoteName: String, resumeFile: File? = null,
               isCancelled: (() -> Boolean)? = null,
               onProgress: (Int) -> Unit = {}) {
        try {
            uploadInternal(file, remoteName, resumeFile, isCancelled, onProgress)
        } catch (e: IllegalStateException) {
            // 本地断点指向的 upload 已被清理/过期：清断点从头传一次
            if (e.message?.contains("NoSuchUpload") == true) {
                TransferState.clear(resumeFile)
                uploadInternal(file, remoteName, resumeFile, isCancelled, onProgress)
            } else throw e
        }
    }

    private fun uploadInternal(file: File, remoteName: String, resumeFile: File? = null,
               isCancelled: (() -> Boolean)? = null,
               onProgress: (Int) -> Unit = {}) {
        val key = prefix + remoteName
        val total = file.length()
        if (total <= partSize) {
            val conn = open("PUT", key, bodyLength = total)
            streamFile(file, 0, total, conn, isCancelled) { sent ->
                onProgress((sent * 100 / total.coerceAtLeast(1)).toInt())
            }
            check(conn, "S3 上传")
            TransferState.clear(resumeFile)
            onProgress(100)
            return
        }
        // 恢复或新建 multipart
        var state = TransferState.load(resumeFile)?.takeIf {
            it.optString("name") == remoteName && it.optLong("size") == total &&
                it.optString("uploadId").isNotEmpty()
        }
        // 旧断点分片大小与当前不一致（旧版16MB→现8MB）时已传分片长度不齐，
        // Complete 会报 InvalidPart。作废旧 upload 从头传，避免到结束才失败。
        if (state != null && state.optLong("partSize", 16L * 1024 * 1024) != partSize) {
            runCatching {
                val c = open("DELETE", key,
                    listOf("uploadId" to state!!.getString("uploadId")), bodyLength = 0)
                readBody(c); c.disconnect()
            }
            TransferState.clear(resumeFile)
            state = null
        }
        val uploadId: String
        val doneParts = mutableMapOf<Int, String>() // partNumber -> etag
        if (state != null) {
            uploadId = state.getString("uploadId")
            val arr = state.optJSONArray("parts") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                doneParts[p.getInt("n")] = p.getString("etag")
            }
        } else {
            val conn = open("POST", key, listOf("uploads" to ""), bodyLength = 0)
            conn.outputStream.use { }
            val body = check(conn, "S3 创建分片上传")
            uploadId = Regex("<UploadId>(.*?)</UploadId>").find(body)
                ?.groupValues?.get(1)
                ?: throw IllegalStateException("S3 创建分片上传失败：响应无 UploadId")
        }
        fun saveState() {
            val arr = JSONArray()
            doneParts.toSortedMap().forEach { (n, etag) ->
                arr.put(JSONObject().put("n", n).put("etag", etag))
            }
            TransferState.save(resumeFile, JSONObject()
                .put("name", remoteName).put("size", total)
                .put("uploadId", uploadId).put("partSize", partSize).put("parts", arr))
        }
        saveState()
        val partCount = ((total + partSize - 1) / partSize).toInt()
        var sentBytes = doneParts.keys.sumOf { n ->
            minOf(partSize, total - (n - 1) * partSize)
        }
        onProgress((sentBytes * 100 / total).toInt())
        RandomAccessFile(file, "r").use { raf ->
            for (n in 1..partCount) {
                if (n in doneParts) continue
                if (isCancelled?.invoke() == true)
                    throw kotlinx.coroutines.CancellationException("已取消")
                val offset = (n - 1) * partSize
                val len = minOf(partSize, total - offset)
                var etag: String? = null
                var lastErr: Exception? = null
                for (attempt in 1..4) {
                    try {
                        val conn = open("PUT", key, listOf(
                            "partNumber" to n.toString(), "uploadId" to uploadId),
                            bodyLength = len)
                        val base = sentBytes
                        streamRaf(raf, offset, len, conn, isCancelled) { sent ->
                            onProgress(((base + sent) * 100 / total).toInt())
                        }
                        val code = conn.responseCode
                        val et = conn.getHeaderField("ETag")?.trim('"')
                        val body = readBody(conn); conn.disconnect()
                        if (code !in 200..299 || et.isNullOrEmpty())
                            throw IllegalStateException(
                                "S3 上传分片 $n 失败：服务器返回 $code ${body.take(200)}")
                        etag = et; lastErr = null; break
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) {
                        lastErr = e
                        if (attempt < 4) Thread.sleep(attempt * 3000L)
                    }
                }
                if (etag == null) throw IllegalStateException(
                    "S3 上传分片 $n 重试4次仍失败：${lastErr?.message}" +
                        "（断点已保留，下次自动续传）")
                doneParts[n] = etag
                sentBytes += len
                saveState() // 每片确认后落盘，进程被杀也能续
                onProgress((sentBytes * 100 / total).toInt())
            }
        }
        val completeXml = buildString {
            append("<CompleteMultipartUpload>")
            doneParts.toSortedMap().forEach { (n, etag) ->
                append("<Part><PartNumber>$n</PartNumber><ETag>\"$etag\"</ETag></Part>")
            }
            append("</CompleteMultipartUpload>")
        }.toByteArray(Charsets.UTF_8)
        val conn = open("POST", key, listOf("uploadId" to uploadId),
            bodyLength = completeXml.size.toLong())
        conn.outputStream.use { it.write(completeXml) }
        val body = check(conn, "S3 完成分片上传")
        if (body.contains("<Error>")) throw IllegalStateException(
            "S3 完成分片上传失败：${body.take(200)}（断点已保留）")
        TransferState.clear(resumeFile)
        onProgress(100)
    }

    /** 下载：Range 断点续传，dest 已有部分且记录匹配时从断点续写 */
    fun download(remote: RemoteFile, dest: File, resumeFile: File? = null,
                 isCancelled: (() -> Boolean)? = null,
                 onProgress: (Int) -> Unit = {}) {
        val key = prefix + remote.name
        val state = TransferState.load(resumeFile)?.takeIf {
            it.optString("name") == remote.name && it.optLong("size") == remote.size
        }
        var offset = if (state != null && dest.exists())
            minOf(dest.length(), remote.size) else 0L
        if (offset == remote.size && remote.size > 0) {
            TransferState.clear(resumeFile); onProgress(100); return
        }
        val headers = if (offset > 0)
            mapOf("Range" to "bytes=$offset-") else emptyMap()
        val conn = open("GET", key, extraHeaders = headers)
        val code = conn.responseCode
        if (code == 200 && offset > 0) offset = 0 // 服务端忽略 Range，从头写
        else if (code != 200 && code != 206) {
            val body = readBody(conn); conn.disconnect()
            throw IllegalStateException("S3 下载失败：服务器返回 $code ${body.take(200)}")
        }
        TransferState.save(resumeFile, JSONObject()
            .put("name", remote.name).put("size", remote.size))
        val total = remote.size.coerceAtLeast(1)
        var got = offset
        conn.inputStream.buffered().use { ins ->
            java.io.FileOutputStream(dest, offset > 0).buffered().use { out ->
                val buf = ByteArray(65536)
                var lastPercent = -1
                while (true) {
                    if (isCancelled?.invoke() == true)
                        throw kotlinx.coroutines.CancellationException("已取消")
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n); got += n
                    val p = (got * 100 / total).toInt().coerceIn(0, 100)
                    if (p != lastPercent) { lastPercent = p; onProgress(p) }
                }
            }
        }
        conn.disconnect()
        if (dest.length() != remote.size) throw IllegalStateException(
            "S3 下载不完整：${dest.length()}/${remote.size}（断点已保留，下次自动续传）")
        TransferState.clear(resumeFile)
        onProgress(100)
    }

    private fun streamFile(file: File, offset: Long, len: Long,
                           conn: HttpURLConnection,
                           isCancelled: (() -> Boolean)?,
                           onSent: (Long) -> Unit) {
        RandomAccessFile(file, "r").use { raf ->
            streamRaf(raf, offset, len, conn, isCancelled, onSent)
        }
    }

    private fun streamRaf(raf: RandomAccessFile, offset: Long, len: Long,
                          conn: HttpURLConnection,
                          isCancelled: (() -> Boolean)?,
                          onSent: (Long) -> Unit) {
        raf.seek(offset)
        var sent = 0L
        conn.outputStream.use { out ->
            val buf = ByteArray(65536)
            while (sent < len) {
                if (isCancelled?.invoke() == true)
                    throw kotlinx.coroutines.CancellationException("已取消")
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), len - sent).toInt())
                if (n < 0) break
                out.write(buf, 0, n); sent += n; onSent(sent)
            }
        }
    }
}
