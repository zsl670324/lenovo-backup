package cc.huxiao.backup.core

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import java.io.File
import java.io.RandomAccessFile
import org.json.JSONObject
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/**
 * SMB2/3 客户端（smbj 0.15.0，Apache-2.0），兼容 Windows 11 共享文件夹。
 * 大文件流式上传/下载，10GB+ 不整文件入内存。密码只用于认证，不写日志。
 *
 * v1.5.5 提速：旧版 64KB 同步写逐块等服务端确认，内网实测只有约
 * 40Mbps。根因是 smbj 默认 signingEnabled=true，每包做 SMB 签名，
 * Android/Java 软件算 AES-CMAC 极慢（上游 issue #862 实测约 6MB/s，
 * 关签名后 25-26MB/s）。用户明确要求内网场景关签名：方言限制
 * SMB 2.1（smbj build() 校验 SMB3.x 不允许关签名）+ 关签名/加密。
 * 代价：无 SMB3 签名/加密保护，只适合可信局域网；服务端若强制
 * 签名（RequireSecuritySignature=True）将连不上。
 * 另改为 2MB 分块 + writeAsync 最多 8 个请求在途流水线（缓冲池
 * 约 16MB，smbj 内部再按协商 maxWriteSize 与配置 bufferSize 取小
 * 切分），下载缓冲同步加大到 2MB。未用 AsyncDirectTcpTransportFactory：
 * 上游 issue #921 报告其在 Android 写失败时会在通道线程抛未捕获
 * IllegalStateException 直接崩 App，收益不抵风险，保留默认传输。
 * 断点语义不变且更严：只按顺序确认的连续水位（watermark）记进度，
 * 水位持久化到 TransferState 的 confirmed 字段；失败/取消先排空在途
 * 请求再 setLength 截断到水位，进程被杀后恢复也以 min(confirmed,
 * 远程大小) 为准并截断，流水线乱序落盘的空洞不会被误认已传。
 */
class SmbClient(private val cfg: SmbConfigData) {

    private companion object {
        const val CHUNK = 2 * 1024 * 1024   // 单块 2MB（8 在途缓冲池约 16MB，防 OOM 不用 4MB）
        const val MAX_IN_FLIGHT = 8         // 最多 8 个写请求在途
    }

    data class RemoteFile(val name: String, val size: Long)

    private val subDir = cfg.subDir.trim().trim('/', '\\').replace('/', '\\')

    private fun remotePath(name: String): String =
        if (subDir.isEmpty()) name else "$subDir\\$name"

    /** 连接+认证+打开共享，执行 block 后逐层关闭；异常转中文明确报错 */
    private fun <T> withShare(block: (DiskShare) -> T): T {
        val config = SmbConfig.builder()
            // 关 SMB 签名提速（见类注释）：SMB3.x 不允许关签名，必须限 2.1
            .withDialects(SMB2Dialect.SMB_2_1)
            .withSigningEnabled(false)
            .withSigningRequired(false)
            .withEncryptData(false)
            // 读写缓冲 8MB（实际单请求取 min(此值, 协商 maxRead/maxWriteSize)；
            // 不用 withNegotiatedBufferSize() 的 Integer.MAX_VALUE，防服务端
            // 协商出过大值导致 smbj 分配失控）
            .withBufferSize(8 * 1024 * 1024)
            .withTimeout(60, TimeUnit.SECONDS)
            .withSoTimeout(60_000)
            .build()
        val client = SMBClient(config)
        try {
            client.connect(cfg.host.trim()).use { conn ->
                val domain = cfg.domain.trim().ifEmpty { null }
                val auth = AuthenticationContext(cfg.user.trim(),
                    cfg.password.toCharArray(), domain)
                conn.authenticate(auth).use { session ->
                    (session.connectShare(cfg.share.trim()) as DiskShare).use { share ->
                        return block(share)
                    }
                }
            }
        } catch (e: SMBApiException) {
            throw IllegalStateException(friendly(e), e)
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            // 含 CancellationException 原样上抛（取消不伪装成失败）
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw IllegalStateException("SMB 连接失败：${e.message ?: e.javaClass.simpleName}" +
                "（检查电脑 IP、共享是否开启、手机与电脑同一局域网）", e)
        } finally {
            runCatching { client.close() }
        }
    }

    private fun friendly(e: SMBApiException): String {
        val status = e.status?.name ?: ""
        return when {
            status.contains("LOGON_FAILURE") || status.contains("ACCESS_DENIED") ->
                "SMB 认证失败：检查账号/密码（Windows 需用本地账户密码，微软账号需填本地密码）"
            status.contains("BAD_NETWORK_NAME") || status.contains("OBJECT_NAME_NOT_FOUND") ->
                "SMB 共享名不存在：检查共享名（不是文件夹路径）"
            status.contains("OBJECT_PATH_NOT_FOUND") ->
                "SMB 子目录不存在：检查子目录填写"
            else -> "SMB 错误 $status：${e.message}"
        }
    }

    /** 测试连接：能打开共享并列子目录即通 */
    fun test(): String = withShare { share ->
        if (subDir.isNotEmpty() && !share.folderExists(subDir))
            throw IllegalStateException("SMB 子目录不存在：$subDir（先在电脑上建好，或留空）")
        "连接成功"
    }

    /** 列出共享（子）目录下的备份包，按名称倒序 */
    fun listBackups(): List<RemoteFile> = withShare { share ->
        if (subDir.isNotEmpty() && !share.folderExists(subDir))
            throw IllegalStateException("SMB 子目录不存在：$subDir")
        share.list(subDir).mapNotNull { info ->
            val name = info.fileName
            val isDir = info.fileAttributes and
                FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L
            if (isDir || !(name.startsWith("huxiao-backup-") || name.startsWith("huxiao-photos-"))) null
            else if (!name.endsWith(".zip") && !name.endsWith(".zip.enc") && !name.endsWith("-config.enc") && !Regex(".*-config-\\d{4}\\.enc").matches(name)) null
            else RemoteFile(name, info.endOfFile)
        }.sortedByDescending { it.name }
    }

    /** 手动上传查重：远程同名文件大小，null = 不存在；错误抛异常如实报告 */
    fun remoteFileSize(remoteName: String): Long? = withShare { share ->
        val path = remotePath(remoteName)
        if (!share.fileExists(path)) null
        else share.getFileInformation(path).standardInformation.endOfFile
    }

    /**
     * 上传文件（流式流水线）。断点续传：远程同名文件已有部分且本地记录
     * 匹配（同名同总大小）时，从已确认连续水位续传——水位取
     * min(TransferState.confirmed, 远程实际大小)，旧版无 confirmed 的
     * 记录按旧语义以远程大小为准；续传前 setLength 截断到水位，清除
     * 流水线乱序落盘可能留下的空洞。否则 FILE_OVERWRITE_IF 全量写。
     * 失败/取消保留远程已确认部分与本地记录，下次自动续。
     */
    fun upload(file: File, remoteName: String,
               isCancelled: (() -> Boolean)? = null,
               resumeFile: File? = null,
               onProgress: (Int) -> Unit = {}) {
        val total = file.length()
        val state = TransferState.load(resumeFile)?.takeIf {
            it.optString("name") == remoteName && it.optLong("size") == total
        }
        val confirmed = state?.optLong("confirmed", -1L) ?: -1L
        fun saveState(watermark: Long) = TransferState.save(resumeFile, JSONObject()
            .put("name", remoteName).put("size", total).put("confirmed", watermark))
        withShare { share ->
            ensureSubDir(share)
            val path = remotePath(remoteName)
            var offset = 0L
            if (state != null && share.fileExists(path)) {
                val remoteSize = runCatching {
                    share.getFileInformation(path).standardInformation.endOfFile
                }.getOrDefault(0L)
                offset = when {
                    remoteSize == total && (confirmed < 0 || confirmed >= total) -> {
                        TransferState.clear(resumeFile); onProgress(100); return@withShare
                    }
                    confirmed in 0..total -> minOf(confirmed, remoteSize)
                    remoteSize in 1 until total -> remoteSize
                    else -> 0L
                }
            }
            saveState(offset)
            val disposition = if (offset > 0)
                SMB2CreateDisposition.FILE_OPEN_IF
            else SMB2CreateDisposition.FILE_OVERWRITE_IF
            share.openFile(path,
                EnumSet.of(AccessMask.GENERIC_WRITE), null, SMB2ShareAccess.ALL,
                disposition, null).use { remote ->
                if (offset > 0) runCatching { remote.setLength(offset) }
                var watermark = offset
                var lastPercent = -1
                var lastSaved = offset
                fun reportProgress() {
                    val p = (watermark * 100 / total.coerceAtLeast(1)).toInt()
                    if (p != lastPercent) { lastPercent = p; onProgress(p) }
                    if (watermark - lastSaved >= 4L * 1024 * 1024) {
                        lastSaved = watermark; saveState(watermark)
                    }
                }
                // 在途队列：(文件偏移, 长度, 缓冲, Future)，按派发顺序确认
                data class Pending(val off: Long, val len: Int, val buf: ByteArray,
                                   val fut: java.util.concurrent.Future<Long>)
                val queue = ArrayDeque<Pending>()
                val pool = ArrayDeque<ByteArray>()
                fun confirmHead() {
                    val head = queue.first()
                    var written = -1L
                    val deadline = System.currentTimeMillis() + 120_000
                    while (true) {
                        if (isCancelled?.invoke() == true)
                            throw kotlinx.coroutines.CancellationException("已取消")
                        try {
                            written = head.fut.get(1, TimeUnit.SECONDS); break
                        } catch (e: java.util.concurrent.TimeoutException) {
                            if (System.currentTimeMillis() > deadline) throw e
                        } catch (e: java.util.concurrent.ExecutionException) {
                            throw (e.cause as? Exception) ?: e
                        }
                    }
                    queue.removeFirst()
                    if (pool.size < MAX_IN_FLIGHT) pool.addLast(head.buf)
                    if (written != head.len.toLong()) throw IllegalStateException(
                        "SMB 写入字节数不一致：$written/${head.len}（断点已保留，下次自动续传）")
                    watermark = head.off + head.len
                    reportProgress()
                }
                try {
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(offset)
                        var next = offset
                        while (next < total) {
                            if (isCancelled?.invoke() == true)
                                throw kotlinx.coroutines.CancellationException("已取消")
                            val len = minOf(CHUNK.toLong(), total - next).toInt()
                            val buf = pool.removeFirstOrNull() ?: ByteArray(CHUNK)
                            var read = 0
                            while (read < len) {
                                val n = raf.read(buf, read, len - read)
                                if (n < 0) throw IllegalStateException(
                                    "本地文件读取中断：$next/$total")
                                read += n
                            }
                            queue.addLast(Pending(next, len, buf,
                                remote.writeAsync(buf, next, 0, len)))
                            next += len
                            if (queue.size >= MAX_IN_FLIGHT) confirmHead()
                        }
                        while (queue.isNotEmpty()) confirmHead()
                    }
                } catch (e: Throwable) {
                    // 先排空在途请求（结果不计入水位），再截断到水位，
                    // 保证远程大小 == 已确认连续字节，恢复不会跳过空洞
                    // 排空总时限 15 秒；排不空也不怕：confirmed 水位已落盘，
                    // 下次恢复会截断到水位，迟到写入的空洞不会被误认
                    var drained = true
                    val drainDeadline = System.currentTimeMillis() + 15_000
                    for (p in queue) {
                        val remain = drainDeadline - System.currentTimeMillis()
                        if (remain <= 0 ||
                            runCatching { p.fut.get(remain, TimeUnit.MILLISECONDS) }.isFailure)
                            drained = false
                    }
                    queue.clear()
                    saveState(watermark)
                    if (drained) runCatching { remote.setLength(watermark) }
                    throw e
                }
            }
            val finalSize = runCatching {
                share.getFileInformation(path).standardInformation.endOfFile
            }.getOrDefault(-1L)
            if (finalSize >= 0 && finalSize != total) throw IllegalStateException(
                "SMB 上传后大小校验不一致：$finalSize/$total（断点已保留，下次自动续传）")
        }
        TransferState.clear(resumeFile)
        onProgress(100)
    }

    /**
     * 下载远程备份包到本地（流式）。v1.5.0 断点续传：dest 已有部分且记录
     * 匹配时跳过已下字节续写（smbj 输入流 skip 为顺序读丢弃，局域网可接受；
     * 降级说明：续传仍需服务端顺序发送已下部分，不省流量省时间有限，
     * 但本地文件不重写、断线可续）。失败保留部分与记录。
     */
    fun download(remote: RemoteFile, dest: File,
                 isCancelled: (() -> Boolean)? = null,
                 resumeFile: File? = null,
                 onProgress: (Int) -> Unit = {}) {
        val state = TransferState.load(resumeFile)?.takeIf {
            it.optString("name") == remote.name && it.optLong("size") == remote.size
        }
        var offset = if (state != null && dest.exists() && remote.size > 0)
            minOf(dest.length(), remote.size) else 0L
        if (offset == remote.size && remote.size > 0) {
            TransferState.clear(resumeFile); onProgress(100); return
        }
        TransferState.save(resumeFile, JSONObject()
            .put("name", remote.name).put("size", remote.size))
        withShare { share ->
            if (!share.fileExists(remotePath(remote.name)))
                throw IllegalStateException("SMB 上文件不存在：${remote.name}")
            share.openFile(remotePath(remote.name),
                EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN, null).use { remoteFile ->
                val total = remote.size.coerceAtLeast(1)
                var got = offset
                var lastPercent = -1
                remoteFile.inputStream.use { ins ->
                    var toSkip = offset
                    val skipBuf = ByteArray(CHUNK)
                    while (toSkip > 0) {
                        if (isCancelled?.invoke() == true)
                            throw kotlinx.coroutines.CancellationException("已取消")
                        val n = ins.read(skipBuf, 0,
                            minOf(skipBuf.size.toLong(), toSkip).toInt())
                        if (n < 0) break
                        toSkip -= n
                    }
                    if (toSkip > 0) { // 远程比记录短，从头写
                        offset = 0; got = 0
                        throw IllegalStateException("SMB 远程文件大小异常，请重试下载")
                    }
                    java.io.FileOutputStream(dest, offset > 0).buffered(CHUNK).use { out ->
                        val buf = ByteArray(CHUNK)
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
            }
        }
        if (remote.size > 0 && dest.length() != remote.size)
            throw IllegalStateException(
                "SMB 下载不完整：${dest.length()}/${remote.size}（断点已保留，下次自动续传）")
        TransferState.clear(resumeFile)
        onProgress(100)
    }

    private fun ensureSubDir(share: DiskShare) {
        if (subDir.isEmpty()) return
        var cur = ""
        for (part in subDir.split('\\')) {
            cur = if (cur.isEmpty()) part else "$cur\\$part"
            if (!share.folderExists(cur)) share.mkdir(cur)
        }
    }
}

data class SmbConfigData(val host: String, val share: String, val subDir: String,
                         val user: String, val password: String, val domain: String)
