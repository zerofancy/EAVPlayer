package dev.eav.player.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import dev.eav.core.EavConstants
import dev.eav.core.crypto.ChunkCipher
import dev.eav.core.format.EavFormatException
import dev.eav.core.format.EavHeader
import dev.eav.core.format.EavReader
import java.io.File
import java.io.IOException

/**
 * 把任意 [ChunkSource]（本地文件或 HTTP Range 流式源）呈现为"逻辑明文文件"：
 *
 * ```
 * 逻辑视图: [明文头 headerSize][chunk0 明文][chunk1 明文]…
 * 底层实际: [明文头 + MAC][chunk0 密文‖tag][chunk1 密文‖tag]…
 * ```
 *
 * 每个 chunk 明文长度 = 密文 size − 16（GCM tag），映射确定；[EavExtractor] 面对普通明文流，
 * 解密、chunk 定位、头部 MAC 完整性校验与缓存损坏自愈重试全部藏在这一层。
 *
 * 单块明文内存缓存：顺序读命中当前块，跨块时解密下一块。
 */
class EavDataSource(
    private val source: ChunkSource,
    private val contentKey: ByteArray,
) : DataSource {

    /** 便捷构造：直接读取本地 `.eav` 文件（兼容 M2 与既有测试）。 */
    constructor(file: File, contentKey: ByteArray) : this(FileChunkSource(file), contentKey)

    private var header: EavHeader? = null
    private var headerBytes: ByteArray = ByteArray(0)
    private var chunkStart: LongArray = LongArray(0) // 每块的逻辑起始偏移
    private var totalLength = 0L
    private var position = 0L

    private var cachedIndex = -1
    private var cachedPlaintext: ByteArray? = null

    override fun addTransferListener(transferListener: TransferListener) = Unit

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        close()
        source.open()
        try {
            val (all, parsedHeader) = loadAndVerifyHeader()
            this.header = parsedHeader
            this.headerBytes = all

            // 逻辑偏移表：header ‖ (chunk_i 密文 size − 16)
            val starts = LongArray(parsedHeader.chunks.size)
            var pos = parsedHeader.headerSize.toLong()
            for (i in parsedHeader.chunks.indices) {
                starts[i] = pos
                pos += parsedHeader.chunks[i].size - 16L
            }
            chunkStart = starts
            totalLength = pos

            val start = dataSpec.position
            if (start < 0 || start > totalLength) throw IOException("bad position $start")
            position = start
            cachedIndex = -1
            cachedPlaintext = null
            return totalLength - position
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    @Throws(IOException::class)
    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= totalLength) {
            return C.RESULT_END_OF_INPUT
        }
        val header = this.header ?: throw IOException("not opened")
        val toRead = minOf(length.toLong(), totalLength - position).toInt()
        var written = 0
        while (written < toRead) {
            if (position < header.headerSize) {
                // 头部区（明文直出）
                val from = position.toInt()
                val n = minOf(header.headerSize - from, toRead - written)
                headerBytes.copyInto(target, offset + written, from, from + n)
                position += n
                written += n
            } else {
                // chunk 区
                val index = findChunk(position)
                val plain = plaintextOf(index, header)
                val local = (position - chunkStart[index]).toInt()
                val n = minOf(plain.size - local, toRead - written)
                plain.copyInto(target, offset + written, local, local + n)
                position += n
                written += n
            }
        }
        return written
    }

    override fun getUri(): Uri = source.uri

    @Throws(IOException::class)
    override fun close() {
        source.close()
        header = null
        headerBytes = ByteArray(0)
        chunkStart = LongArray(0)
        totalLength = 0L
        position = 0L
        cachedIndex = -1
        cachedPlaintext = null
    }

    // ------------------------------------------------------------------

    @Throws(IOException::class)
    private fun loadAndVerifyHeader(): Pair<ByteArray, EavHeader> {
        var retried = false
        while (true) {
            val all = source.readHeaderBytes()
            if (all.size < EavConstants.PREFIX_SIZE || all.size > MAX_HEADER) {
                if (!retried && source.onHeaderCorrupted()) {
                    retried = true
                    continue
                }
                throw IOException("implausible header size ${all.size}")
            }
            try {
                return all to EavReader.parseAndVerify(all, contentKey)
            } catch (e: EavFormatException) {
                if (!retried && source.onHeaderCorrupted()) {
                    retried = true
                    continue
                }
                throw IOException("EAV header verification failed: ${e.message}", e)
            }
        }
    }

    /** 二分：最后一个 chunkStart <= pos 的块。 */
    private fun findChunk(pos: Long): Int {
        var lo = 0
        var hi = chunkStart.size - 1
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (chunkStart[mid] <= pos) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    @Throws(IOException::class)
    private fun plaintextOf(index: Int, header: EavHeader): ByteArray {
        cachedPlaintext?.let { if (cachedIndex == index) return it }
        val cipher = ChunkCipher(contentKey, header.fileUuid, header.chunkSalt)
        var retried = false
        while (true) {
            val cipherBytes = source.readChunkCiphertext(header, index)
            try {
                val plain = cipher.open(index, cipherBytes)
                cachedIndex = index
                cachedPlaintext = plain
                return plain
            } catch (e: Exception) {
                if (!retried && source.onChunkCorrupted(index)) {
                    retried = true
                    continue
                }
                throw IOException("chunk $index decrypt failed (corrupted?)", e)
            }
        }
    }

    companion object {
        private const val MAX_HEADER = 64L * 1024 * 1024
    }
}
