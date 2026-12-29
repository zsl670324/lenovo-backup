package cc.huxiao.backup.core

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

object HashUtil {
    fun sha256(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf); if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256(f: File): String = f.inputStream().buffered().use { sha256(it) }

    fun copyAndHash(input: InputStream, dest: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        input.use { ins -> dest.outputStream().buffered().use { out ->
            val buf = ByteArray(65536)
            while (true) {
                val n = ins.read(buf); if (n < 0) break
                md.update(buf, 0, n); out.write(buf, 0, n)
            }
        } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
