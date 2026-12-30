package cc.huxiao.backup.core

import java.io.File
import java.io.InputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份包加密：AES-256-GCM + PBKDF2WithHmacSHA256（120000 次）。
 * 文件格式：magic "HXBKENC1"(8) + salt(16) + iv(12) + GCM 密文（含 tag）。
 * 密码只在内存中使用，不保存明文。未加密旧包不受影响。
 */
object CryptoUtil {
    private val MAGIC = "HXBKENC1".toByteArray(Charsets.US_ASCII)
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val ITERATIONS = 120_000

    private fun deriveKey(password: CharArray, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, ITERATIONS, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(bytes, "AES")
    }

    fun isEncrypted(file: File): Boolean = runCatching {
        file.inputStream().use { ins ->
            val head = ByteArray(MAGIC.size)
            var read = 0
            while (read < head.size) {
                val n = ins.read(head, read, head.size - read)
                if (n < 0) break
                read += n
            }
            read == MAGIC.size && head.contentEquals(MAGIC)
        }
    }.getOrDefault(false)

    fun isEncryptedStream(input: InputStream): Pair<Boolean, InputStream> {
        // 读头判断后把已读字节拼回，调用方继续用返回的流
        val head = ByteArray(MAGIC.size)
        var read = 0
        while (read < head.size) {
            val n = input.read(head, read, head.size - read)
            if (n < 0) break
            read += n
        }
        val encrypted = read == MAGIC.size && head.contentEquals(MAGIC)
        val joined = java.io.SequenceInputStream(
            java.io.ByteArrayInputStream(head, 0, read), input)
        return encrypted to joined
    }

    fun encryptFile(src: File, dest: File, password: CharArray) {
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(128, iv))
        dest.outputStream().buffered().use { out ->
            out.write(MAGIC); out.write(salt); out.write(iv)
            CipherOutputStream(out, cipher).use { cos ->
                src.inputStream().buffered().use { it.copyTo(cos) }
            }
        }
    }

    /** 密码错误抛 AEADBadTagException（CipherInputStream 读取时） */
    fun decryptFile(src: File, dest: File, password: CharArray) {
        src.inputStream().buffered().use { ins ->
            val magic = ByteArray(MAGIC.size)
            require(ins.readNBytesCompat(magic) == MAGIC.size && magic.contentEquals(MAGIC)) {
                "不是加密备份包"
            }
            val salt = ByteArray(SALT_LEN)
            val iv = ByteArray(IV_LEN)
            require(ins.readNBytesCompat(salt) == SALT_LEN &&
                ins.readNBytesCompat(iv) == IV_LEN) { "加密备份包文件损坏" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(128, iv))
            // 手动 update/doFinal：CipherInputStream 会吞掉 GCM tag 校验失败，
            // 密码错误必须明确抛 AEADBadTagException
            dest.outputStream().buffered().use { out ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    cipher.update(buf, 0, n)?.let { out.write(it) }
                }
                cipher.doFinal()?.let { out.write(it) }
            }
        }
    }

    private fun InputStream.readNBytesCompat(buf: ByteArray): Int {
        var read = 0
        while (read < buf.size) {
            val n = read(buf, read, buf.size - read)
            if (n < 0) break
            read += n
        }
        return read
    }
}
