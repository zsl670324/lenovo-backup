package cc.huxiao.backup.core

import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object ZipUtil {
    fun zipDir(srcDir: File, dest: File) {
        ZipOutputStream(dest.outputStream().buffered()).use { zos ->
            srcDir.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(srcDir).path.replace(File.separatorChar, '/')
                zos.putNextEntry(ZipEntry(rel))
                FileInputStream(f).use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
    }

    fun unzip(zip: File, destDir: File) {
        destDir.mkdirs()
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                val out = File(destDir, e.name.canonicalize())
                if (!out.path.startsWith(destDir.path)) continue  // 防 Zip 路径穿越
                if (e.isDirectory) out.mkdirs()
                else { out.parentFile?.mkdirs(); out.outputStream().use { zis.copyTo(it) } }
                zis.closeEntry()
            }
        }
    }

    private fun String.canonicalize(): String =
        split('/').filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/")
}
