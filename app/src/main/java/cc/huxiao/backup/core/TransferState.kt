package cc.huxiao.backup.core

import org.json.JSONObject
import java.io.File

/**
 * 断点续传本地记录（v1.5.0）：每个传输目标一个 JSON 文件，存 filesDir/transfer/。
 * 记录远程名、总大小、已确认偏移（及 S3 multipart 的 uploadId/分片 ETag），
 * 断线/取消/进程被杀后下次同名同大小传输从断点续；完成即删除记录。
 * 偏移只在服务端确认后推进（WebDAV 以 PROPFIND 实际大小为准、SMB 以远程
 * 文件实际大小为准、S3 以分片完成回执为准），不凭本地已发字节假装成功。
 */
object TransferState {
    fun fileFor(dir: File, key: String): File {
        dir.mkdirs()
        val safe = key.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120)
        return File(dir, "$safe.json")
    }

    fun load(file: File?): JSONObject? {
        if (file == null || !file.exists()) return null
        return runCatching { JSONObject(file.readText()) }.getOrNull()
    }

    fun save(file: File?, obj: JSONObject) {
        if (file == null) return
        runCatching {
            file.parentFile?.mkdirs()
            // 先写临时再改名，进程被杀不留半截 JSON
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(obj.toString())
            if (!tmp.renameTo(file)) { file.writeText(obj.toString()); tmp.delete() }
        }
    }

    fun clear(file: File?) {
        if (file == null) return
        runCatching { file.delete() }
    }
}
