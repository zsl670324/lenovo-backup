package cc.huxiao.backup.core

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ZipUtil {
    /** 小文本类扩展名：DEFLATE 压缩；其余（APK/媒体/大文件）STORED 不压 */
    private val compressibleExt = setOf(
        "json", "vcf", "xml", "txt", "log", "csv", "html", "htm", "md",
        "properties", "ini")

    /**
     * 流式打包到任意输出流；deleteSource 边打包边删暂存，缓存峰值减半。
     *
     * v1.5.0 混合压缩（用户确认：APK 不要压，只压小文本类）：
     * APK/照片/视频等已压缩内容走 STORED（不压、零 CPU 满载，避免 v1.4.4
     * 前的发热/被回收问题）；json/vcf/xml/txt/log 等小文本走 DEFLATE
     * （BEST_SPEED），把 v1.4.4 全不压多出的体积压回去大半。
     * STORED 需预置 size+CRC32，故大文件打包前多读一遍算 CRC（纯顺序 IO、
     * 无压缩 CPU）；>4GB 条目 java.util.zip 自动写 ZIP64。
     * 恢复端 ZipFile 对 STORED/DEFLATED 均照常读，旧包兼容。
     *
     * onFile：每个文件开始打包时回调（相对路径、已打包字节、总字节）。
     * 单文件读取失败抛带文件名的 IOException 整包中止，不静默吞错。
     */
    fun zipDirTo(srcDir: File, out: java.io.OutputStream, deleteSource: Boolean = false,
                 onFile: ((relPath: String, doneBytes: Long, totalBytes: Long) -> Unit)? = null) {
        val files = srcDir.walkTopDown().filter { it.isFile }.toList()
        val totalBytes = files.sumOf { it.length() }
        var doneBytes = 0L
        ZipOutputStream(out.buffered(262144)).use { zos ->
            zos.setLevel(Deflater.BEST_SPEED)
            for (f in files) {
                val rel = f.relativeTo(srcDir).path.replace(File.separatorChar, '/')
                onFile?.invoke(rel, doneBytes, totalBytes)
                try {
                    val ext = f.extension.lowercase()
                    val entry = ZipEntry(rel)
                    if (ext in compressibleExt && f.length() <= 64L * 1024 * 1024) {
                        entry.method = ZipEntry.DEFLATED
                    } else {
                        entry.method = ZipEntry.STORED
                        entry.size = f.length()
                        entry.compressedSize = f.length()
                        entry.crc = crc32(f)
                    }
                    zos.putNextEntry(entry)
                    FileInputStream(f).use { it.copyTo(zos, 262144) }
                    zos.closeEntry()
                } catch (e: IOException) {
                    throw IOException("打包文件失败：$rel（${e.message}）", e)
                }
                doneBytes += f.length()
                if (deleteSource) f.delete()
            }
        }
    }

    private fun crc32(f: File): Long {
        val crc = CRC32()
        FileInputStream(f).buffered(262144).use { ins ->
            val buf = ByteArray(262144)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                crc.update(buf, 0, n)
            }
        }
        return crc.value
    }

    fun zipDir(srcDir: File, dest: File) {
        dest.outputStream().use { zipDirTo(srcDir, it) }
    }

    /**
     * 解压本地 zip（ZipFile 随机访问，可预知总大小算真实进度）。
     * onFile(条目名, 已解压字节, 总字节) 每条目开始及大文件分块时回调；
     * isCancelled 返回 true 抛 CancellationException（真取消检查点）。
     */
    fun unzip(zip: File, destDir: File,
              onFile: ((name: String, doneBytes: Long, totalBytes: Long) -> Unit)? = null,
              isCancelled: (() -> Boolean)? = null) {
        destDir.mkdirs()
        java.util.zip.ZipFile(zip).use { zf ->
            val entries = zf.entries().toList()
            val totalBytes = entries.sumOf { if (it.isDirectory) 0L else maxOf(it.size, 0L) }
            var doneBytes = 0L
            val buf = ByteArray(262144)
            for (e in entries) {
                if (isCancelled?.invoke() == true)
                    throw kotlinx.coroutines.CancellationException("恢复已取消")
                val out = File(destDir, e.name.canonicalize())
                if (!out.path.startsWith(destDir.path)) continue  // 防 Zip 路径穿越
                if (e.isDirectory) { out.mkdirs(); continue }
                onFile?.invoke(e.name, doneBytes, totalBytes)
                out.parentFile?.mkdirs()
                zf.getInputStream(e).use { ins ->
                    out.outputStream().buffered(262144).use { os ->
                        while (true) {
                            if (isCancelled?.invoke() == true)
                                throw kotlinx.coroutines.CancellationException("恢复已取消")
                            val n = ins.read(buf)
                            if (n < 0) break
                            os.write(buf, 0, n)
                            doneBytes += n
                        }
                    }
                }
                onFile?.invoke(e.name, doneBytes, totalBytes)
            }
        }
    }

    private fun String.canonicalize(): String =
        split('/').filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/")
}
