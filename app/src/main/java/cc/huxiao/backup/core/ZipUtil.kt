package cc.huxiao.backup.core

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ZipUtil {
    /**
     * 流式打包到任意输出流；deleteSource 边打包边删暂存，缓存峰值减半。
     *
     * v1.4.4：压缩级别改 NO_COMPRESSION。备份内容以 APK/照片/视频为主，
     * 本身已压缩，DEFLATE 几乎不减小体积，却让 10GB 打包长时间满载 CPU
     * （发热/被系统回收进程的嫌疑之一）；0 级走 deflate stored 块，
     * 仍是标准 zip、恢复端 ZipInputStream/ZipFile 照常读，体积基本不变。
     * 单文件 >4GB 时 java.util.zip 自动写 ZIP64 扩展（data descriptor 8 字节），
     * 无需预计算 CRC/size（那是 STORED 才需要的）。
     *
     * onFile：每个文件开始打包时回调（相对路径、已打包字节、总字节），
     * 供进度细化到文件名 + 面包屑定位卡在哪个文件。
     * 单文件读取失败抛带文件名的 IOException 整包中止——条目已写一半时
     * 无法跳过（zip 流会损坏），但绝不静默吞错或假装成功。
     */
    fun zipDirTo(srcDir: File, out: java.io.OutputStream, deleteSource: Boolean = false,
                 onFile: ((relPath: String, doneBytes: Long, totalBytes: Long) -> Unit)? = null) {
        val files = srcDir.walkTopDown().filter { it.isFile }.toList()
        val totalBytes = files.sumOf { it.length() }
        var doneBytes = 0L
        ZipOutputStream(out.buffered(262144)).use { zos ->
            zos.setLevel(Deflater.NO_COMPRESSION)
            for (f in files) {
                val rel = f.relativeTo(srcDir).path.replace(File.separatorChar, '/')
                onFile?.invoke(rel, doneBytes, totalBytes)
                try {
                    zos.putNextEntry(ZipEntry(rel))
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
