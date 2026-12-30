package cc.huxiao.backup.core

import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object ZipUtil {
    /** 流式打包到任意输出流（可接加密流，免落明文 zip）；deleteSource 边打包边删暂存，缓存峰值减半 */
    fun zipDirTo(srcDir: File, out: java.io.OutputStream, deleteSource: Boolean = false) {
        ZipOutputStream(out.buffered()).use { zos ->
            zos.setLevel(java.util.zip.Deflater.BEST_SPEED) // APK/媒体已压缩，低级别省 CPU/内存
            srcDir.walkTopDown().filter { it.isFile }.toList().forEach { f ->
                val rel = f.relativeTo(srcDir).path.replace(File.separatorChar, '/')
                zos.putNextEntry(ZipEntry(rel))
                FileInputStream(f).use { it.copyTo(zos, 65536) }
                zos.closeEntry()
                if (deleteSource) f.delete()
            }
        }
    }

    fun zipDir(srcDir: File, dest: File) {
        dest.outputStream().use { zipDirTo(srcDir, it) }
    }

    fun unzip(zip: File, destDir: File) {
        destDir.mkdirs()
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                val out = File(destDir, e.name.canonicalize())
                if (!out.path.startsWith(destDir.path)) continue  // 防 Zip 路径穿越
                if (e.isDirectory) out.mkdirs()
                else { out.parentFile?.mkdirs(); out.outputStream().buffered().use { zis.copyTo(it, 65536) } }
                zis.closeEntry()
            }
        }
    }

    private fun String.canonicalize(): String =
        split('/').filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/")
}
