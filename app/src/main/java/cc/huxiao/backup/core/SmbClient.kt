package cc.huxiao.backup.core

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import java.io.File
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/**
 * SMB2/3 客户端（smbj 0.15.0，Apache-2.0），兼容 Windows 11 共享文件夹。
 * 大文件流式上传/下载（64KB 缓冲恒定），10GB+ 不整文件入内存。
 * 密码只用于认证，不写日志。
 */
class SmbClient(private val cfg: SmbConfigData) {

    data class RemoteFile(val name: String, val size: Long)

    private val subDir = cfg.subDir.trim().trim('/', '\\').replace('/', '\\')

    private fun remotePath(name: String): String =
        if (subDir.isEmpty()) name else "$subDir\\$name"

    /** 连接+认证+打开共享，执行 block 后逐层关闭；异常转中文明确报错 */
    private fun <T> withShare(block: (DiskShare) -> T): T {
        val config = SmbConfig.builder()
            .withTimeout(30, TimeUnit.SECONDS)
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
            if (isDir || !name.startsWith("huxiao-backup-")) null
            else if (!name.endsWith(".zip") && !name.endsWith(".zip.enc")) null
            else RemoteFile(name, info.endOfFile)
        }.sortedByDescending { it.name }
    }

    /** 上传文件（流式，进度回调 percent；回调抛 CancellationException 可取消） */
    fun upload(file: File, remoteName: String,
               isCancelled: (() -> Boolean)? = null,
               onProgress: (Int) -> Unit = {}) {
        withShare { share ->
            ensureSubDir(share)
            share.openFile(remotePath(remoteName),
                EnumSet.of(AccessMask.GENERIC_WRITE), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OVERWRITE_IF, null).use { remote ->
                val total = file.length().coerceAtLeast(1)
                var sent = 0L
                var lastPercent = -1
                file.inputStream().buffered().use { ins ->
                    remote.outputStream.use { out ->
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
            }
        }
    }

    /** 下载远程备份包到本地（流式，进度回调） */
    fun download(remote: RemoteFile, dest: File,
                 isCancelled: (() -> Boolean)? = null,
                 onProgress: (Int) -> Unit = {}) {
        withShare { share ->
            if (!share.fileExists(remotePath(remote.name)))
                throw IllegalStateException("SMB 上文件不存在：${remote.name}")
            share.openFile(remotePath(remote.name),
                EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN, null).use { remoteFile ->
                val total = remote.size.coerceAtLeast(1)
                var got = 0L
                var lastPercent = -1
                remoteFile.inputStream.use { ins ->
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
            }
        }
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
