package dev.eav.core.format

import dev.eav.core.EavConstants
import java.nio.ByteBuffer
import java.nio.ByteOrder.BIG_ENDIAN
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 预览图包内的单帧索引（timeUs 单调递增）。 */
data class PreviewFrameEntry(
    val timeUs: Long,
    val offset: Int,
    val size: Int,
)

/** 打包输入：时间点（微秒）+ JPEG 图像字节。 */
class PreviewFrameInput(
    val timeUs: Long,
    val jpegBytes: ByteArray,
)

/**
 * 视频进度预览图包（EAVP，独立加密文件 `<id>.preview.eavp`，不嵌入 `.eav` 容器）。
 *
 * 明文二进制格式（大端）：
 * ```
 * 0   4  magic "EAVP"
 * 4   1  version = 0
 * 5   3  reserved = 0
 * 8   2  frameWidth (u16)
 * 10  2  frameHeight (u16)
 * 12  4  frameCount (u32)
 * 16  16 * frameCount  索引表：[timeUs(8) | offset(4) | size(4)]
 * ... 各帧原始 JPEG 字节拼接
 * ```
 *
 * 加密格式：
 * `nonce(12) || AES-256-GCM(K_preview, nonce, aad = "EAV1-PREVIEW" || fileUuid, plaintext)`，
 * 其中 `K_preview = HKDF-Expand(contentKey, "eav-preview-key" || fileUuid, 32)`。
 */
class EavPreviewPack(
    val width: Int,
    val height: Int,
    val frames: List<PreviewFrameEntry>,
    private val plainBytes: ByteArray,
) {
    /** 读取第 [index] 帧的 JPEG 字节。 */
    fun frameBytes(index: Int): ByteArray {
        val entry = frames[index]
        return plainBytes.copyOfRange(entry.offset, entry.offset + entry.size)
    }

    /** 二分查找最接近 [timeUs] 的预览帧下标；无帧返回 -1。 */
    fun findNearestIndex(timeUs: Long): Int {
        if (frames.isEmpty()) return -1
        if (timeUs <= frames.first().timeUs) return 0
        if (timeUs >= frames.last().timeUs) return frames.lastIndex

        var lo = 0
        var hi = frames.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val midTime = frames[mid].timeUs
            when {
                midTime < timeUs -> lo = mid + 1
                midTime > timeUs -> hi = mid - 1
                else -> return mid
            }
        }
        // 此时 hi < lo 且 frames[hi].timeUs < timeUs < frames[lo].timeUs
        val dHi = timeUs - frames[hi].timeUs
        val dLo = frames[lo].timeUs - timeUs
        return if (dHi <= dLo) hi else lo
    }

    /** 查找最接近 [timeUs] 的预览帧 JPEG 字节。 */
    fun findNearestFrameBytes(timeUs: Long): ByteArray? {
        val idx = findNearestIndex(timeUs)
        return if (idx >= 0) frameBytes(idx) else null
    }

    companion object {
        private val MAGIC = "EAVP".encodeToByteArray()
        private const val VERSION = 0
        private const val HEADER_SIZE = 16
        private const val ENTRY_SIZE = 16
        const val NONCE_SIZE = 12
        const val ENCRYPT_OVERHEAD = NONCE_SIZE + 16

        fun encode(width: Int, height: Int, frames: List<PreviewFrameInput>): ByteArray {
            require(width in 0..0xffff && height in 0..0xffff) { "invalid frame size ${width}x$height" }
            val sorted = frames.sortedBy { it.timeUs }
            val tableEnd = HEADER_SIZE + sorted.size * ENTRY_SIZE
            val payloadSize = sorted.sumOf { it.jpegBytes.size }
            val buf = ByteBuffer.allocate(tableEnd + payloadSize).order(BIG_ENDIAN)

            buf.put(MAGIC)
            buf.put(VERSION.toByte())
            buf.put(0)
            buf.putShort(0)
            buf.putShort(width.toShort())
            buf.putShort(height.toShort())
            buf.putInt(sorted.size)

            var offset = tableEnd
            for (f in sorted) {
                buf.putLong(f.timeUs)
                buf.putInt(offset)
                buf.putInt(f.jpegBytes.size)
                offset += f.jpegBytes.size
            }
            for (f in sorted) {
                buf.put(f.jpegBytes)
            }
            return buf.array()
        }

        fun decode(plainBytes: ByteArray): EavPreviewPack {
            if (plainBytes.size < HEADER_SIZE) {
                throw EavFormatException("preview pack too short: ${plainBytes.size}")
            }
            val b = ByteBuffer.wrap(plainBytes).order(BIG_ENDIAN)
            val magic = ByteArray(4)
            b.get(magic)
            if (!magic.contentEquals(MAGIC)) throw EavFormatException("bad preview pack magic")
            val version = b.get().toInt() and 0xff
            if (version != VERSION) throw EavFormatException("unsupported preview pack version $version")
            b.get()
            b.getShort()
            val width = b.short.toInt() and 0xffff
            val height = b.short.toInt() and 0xffff
            val count = b.int
            if (count < 0) throw EavFormatException("negative preview frame count $count")
            val tableEnd = HEADER_SIZE.toLong() + count.toLong() * ENTRY_SIZE
            if (tableEnd > plainBytes.size.toLong()) {
                throw EavFormatException("preview pack table truncated: need $tableEnd, got ${plainBytes.size}")
            }
            val entries = ArrayList<PreviewFrameEntry>(count)
            repeat(count) {
                val timeUs = b.long
                val offset = b.int
                val size = b.int
                if (offset < tableEnd || size < 0 || offset.toLong() + size.toLong() > plainBytes.size.toLong()) {
                    throw EavFormatException("preview frame out of bounds: offset=$offset size=$size")
                }
                entries += PreviewFrameEntry(timeUs, offset, size)
            }
            return EavPreviewPack(width, height, entries, plainBytes)
        }

        fun encrypt(
            contentKey: ByteArray,
            fileUuid: ByteArray,
            plainBytes: ByteArray,
            nonce: ByteArray = ByteArray(NONCE_SIZE).also { SecureRandom().nextBytes(it) },
        ): ByteArray {
            require(fileUuid.size == 16) { "fileUuid must be 16 bytes" }
            require(nonce.size == NONCE_SIZE) { "nonce must be $NONCE_SIZE bytes" }
            val key = EavConstants.previewKey(contentKey, fileUuid)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, nonce),
            )
            cipher.updateAAD(EavConstants.previewAad(fileUuid))
            return nonce + cipher.doFinal(plainBytes)
        }

        fun decrypt(
            contentKey: ByteArray,
            fileUuid: ByteArray,
            encryptedBytes: ByteArray,
        ): EavPreviewPack {
            require(fileUuid.size == 16) { "fileUuid must be 16 bytes" }
            if (encryptedBytes.size < ENCRYPT_OVERHEAD) {
                throw EavFormatException("encrypted preview pack too short: ${encryptedBytes.size}")
            }
            val nonce = encryptedBytes.copyOfRange(0, NONCE_SIZE)
            val ct = encryptedBytes.copyOfRange(NONCE_SIZE, encryptedBytes.size)
            val key = EavConstants.previewKey(contentKey, fileUuid)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, nonce),
            )
            cipher.updateAAD(EavConstants.previewAad(fileUuid))
            return decode(cipher.doFinal(ct))
        }
    }
}
