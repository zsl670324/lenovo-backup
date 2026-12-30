package cc.huxiao.backup.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份包加密：AES-256-GCM + PBKDF2WithHmacSHA256（120000 次）。
 *
 * v2 格式（v1.4.2 起，大文件流式）：magic "HXBKENC2"(8) + salt(16) + baseIv(12)
 * + chunkSize(4, 大端) + 逐块 [密文长度(4, 大端) + 密文含 16 字节 tag]。
 * 每块明文 ≤ chunkSize（1MiB），块 IV = baseIv 与块序号（后 8 字节大端）异或，
 * 每块独立 tag 校验。内存占用恒定，10GB+ 不 OOM。
 * 旧版单次 GCM 对整包加密，Android GCM provider 对大输入缓冲/内存压力大，
 * 10GB 级备份会闪退，故改分块。
 *
 * v1 格式（v1.4.0/1.4.1）：magic "HXBKENC1"(8) + salt(16) + iv(12) + GCM 密文。
 * 解密仍兼容 v1（小包），新加密一律写 v2。
 * 密码只在内存中使用，不保存明文。
 */
object CryptoUtil {
    private val MAGIC_V1 = "HXBKENC1".toByteArray(Charsets.US_ASCII)
    private val MAGIC_V2 = "HXBKENC2".toByteArray(Charsets.US_ASCII)
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val ITERATIONS = 120_000
    private const val CHUNK_SIZE = 1024 * 1024
    private const val TAG_LEN = 16

    private fun deriveKey(password: CharArray, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, ITERATIONS, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(bytes, "AES")
    }

    private fun isMagic(head: ByteArray): Boolean =
        head.contentEquals(MAGIC_V1) || head.contentEquals(MAGIC_V2)

    fun isEncrypted(file: File): Boolean = runCatching {
        file.inputStream().use { ins ->
            val head = ByteArray(MAGIC_V1.size)
            ins.readNBytesCompat(head) == head.size && isMagic(head)
        }
    }.getOrDefault(false)

    fun isEncryptedStream(input: InputStream): Pair<Boolean, InputStream> {
        val head = ByteArray(MAGIC_V1.size)
        val read = input.readNBytesCompat(head)
        val encrypted = read == head.size && isMagic(head)
        val joined = java.io.SequenceInputStream(
            java.io.ByteArrayInputStream(head, 0, read), input)
        return encrypted to joined
    }

    private fun chunkIv(baseIv: ByteArray, index: Long): ByteArray {
        val iv = baseIv.copyOf()
        for (i in 0 until 8) {
            iv[IV_LEN - 1 - i] = (iv[IV_LEN - 1 - i].toInt() xor
                (index ushr (8 * i)).toInt()).toByte()
        }
        return iv
    }

    /**
     * 流式分块加密输出流：写入明文，close 时刷最后一块。
     * 调用方负责 close（会关闭底层流）。内存 ≤ 约 2 块。
     */
    class EncryptingOutputStream(
        private val out: OutputStream, password: CharArray,
    ) : OutputStream() {
        private val key: SecretKeySpec
        private val baseIv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        private val buf = ByteArrayOutputStream(CHUNK_SIZE)
        private var index = 0L
        private var closed = false

        init {
            val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
            key = deriveKey(password, salt)
            out.write(MAGIC_V2); out.write(salt); out.write(baseIv)
            out.writeIntBE(CHUNK_SIZE)
        }

        override fun write(b: Int) { buf.write(b); if (buf.size() >= CHUNK_SIZE) flushChunk() }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var o = off; var remaining = len
            while (remaining > 0) {
                val take = minOf(CHUNK_SIZE - buf.size(), remaining)
                buf.write(b, o, take); o += take; remaining -= take
                if (buf.size() >= CHUNK_SIZE) flushChunk()
            }
        }

        private fun flushChunk() {
            if (buf.size() == 0) return
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key,
                GCMParameterSpec(128, chunkIv(baseIv, index++)))
            val ct = cipher.doFinal(buf.toByteArray())
            buf.reset()
            out.writeIntBE(ct.size); out.write(ct)
        }

        override fun flush() { out.flush() }

        override fun close() {
            if (closed) return
            closed = true
            try { flushChunk() } finally { out.close() }
        }
    }

    /** 流式分块加密文件；onProgress 回调已加密字节（节流由调用方做） */
    fun encryptFile(src: File, dest: File, password: CharArray,
                    onProgress: ((doneBytes: Long, totalBytes: Long) -> Unit)? = null) {
        val total = src.length()
        var done = 0L
        dest.outputStream().buffered(262144).use { out ->
            EncryptingOutputStream(out, password).use { enc ->
                src.inputStream().buffered(262144).use { ins ->
                    val buf = ByteArray(262144)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        enc.write(buf, 0, n)
                        done += n
                        onProgress?.invoke(done, total)
                    }
                }
            }
        }
    }

    /** 密码错误抛 AEADBadTagException。兼容 v1/v2。
     *  onProgress(doneBytes,totalBytes) 按已读密文字节回调；
     *  isCancelled 返回 true 时抛 CancellationException（真取消检查点）。 */
    fun decryptFile(src: File, dest: File, password: CharArray,
                    onProgress: ((doneBytes: Long, totalBytes: Long) -> Unit)? = null,
                    isCancelled: (() -> Boolean)? = null) {
        src.inputStream().buffered().use { ins ->
            val magic = ByteArray(MAGIC_V1.size)
            require(ins.readNBytesCompat(magic) == magic.size && isMagic(magic)) {
                "不是加密备份包"
            }
            val total = src.length()
            if (magic.contentEquals(MAGIC_V2)) decryptV2(ins, dest, password, total, onProgress, isCancelled)
            else decryptV1(ins, dest, password, total, onProgress, isCancelled)
        }
    }

    private fun decryptV2(ins: InputStream, dest: File, password: CharArray, total: Long = 0,
                          onProgress: ((Long, Long) -> Unit)? = null,
                          isCancelled: (() -> Boolean)? = null) {
        val salt = ByteArray(SALT_LEN); val baseIv = ByteArray(IV_LEN)
        require(ins.readNBytesCompat(salt) == SALT_LEN &&
            ins.readNBytesCompat(baseIv) == IV_LEN) { "加密备份包文件损坏" }
        val chunkSize = ins.readIntBE()
        require(chunkSize in 1024..(16 * 1024 * 1024)) { "加密备份包文件损坏" }
        val key = deriveKey(password, salt)
        dest.outputStream().buffered().use { out ->
            var index = 0L
            var done = 0L
            while (true) {
                if (isCancelled?.invoke() == true)
                    throw kotlinx.coroutines.CancellationException("恢复已取消")
                val lenBytes = ByteArray(4)
                val got = ins.readNBytesCompat(lenBytes)
                if (got == 0) break
                require(got == 4) { "加密备份包文件损坏" }
                val len = lenBytes.toIntBE()
                require(len in (TAG_LEN + 1)..(chunkSize + TAG_LEN)) { "加密备份包文件损坏" }
                val ct = ByteArray(len)
                require(ins.readNBytesCompat(ct) == len) { "加密备份包文件损坏" }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key,
                    GCMParameterSpec(128, chunkIv(baseIv, index++)))
                out.write(cipher.doFinal(ct)) // tag 失败抛 AEADBadTagException
                done += len + 4
                onProgress?.invoke(done, total)
            }
        }
    }

    private fun decryptV1(ins: InputStream, dest: File, password: CharArray, total: Long = 0,
                          onProgress: ((Long, Long) -> Unit)? = null,
                          isCancelled: (() -> Boolean)? = null) {
        val salt = ByteArray(SALT_LEN); val iv = ByteArray(IV_LEN)
        require(ins.readNBytesCompat(salt) == SALT_LEN &&
            ins.readNBytesCompat(iv) == IV_LEN) { "加密备份包文件损坏" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(128, iv))
        dest.outputStream().buffered().use { out ->
            val buf = ByteArray(65536)
            var done = 0L
            while (true) {
                if (isCancelled?.invoke() == true)
                    throw kotlinx.coroutines.CancellationException("恢复已取消")
                val n = ins.read(buf)
                if (n < 0) break
                cipher.update(buf, 0, n)?.let { out.write(it) }
                done += n
                onProgress?.invoke(done, total)
            }
            cipher.doFinal()?.let { out.write(it) }
        }
    }

    private fun OutputStream.writeIntBE(v: Int) {
        write(v ushr 24); write(v ushr 16); write(v ushr 8); write(v)
    }

    private fun ByteArray.toIntBE(): Int =
        ((this[0].toInt() and 0xFF) shl 24) or ((this[1].toInt() and 0xFF) shl 16) or
            ((this[2].toInt() and 0xFF) shl 8) or (this[3].toInt() and 0xFF)

    private fun InputStream.readIntBE(): Int {
        val b = ByteArray(4)
        require(readNBytesCompat(b) == 4) { "加密备份包文件损坏" }
        return b.toIntBE()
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
