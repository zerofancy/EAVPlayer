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
import java.io.RandomAccessFile

/**
 * 把 .eav 密文文件呈现为"逻辑明文文件"：
 *
 * ```
 * 逻辑视图: [明文头 headerSize][chunk0 明文][chunk1 明文]…
 * 磁盘实际: [明文头 + MAC][chunk0 密文‖tag][chunk1 密文‖tag]…
 * ```
 *
 * 每个 chunk 明文长度 = 密文 size − 16（GCM tag），映射确定；Extractor 面对普通明文流，
 * 解密、chunk 定位与头部 MAC 完整性校验全部藏在这一层（M2 本地文件；M3 换 HttpChunkSource 实现同接口）。
 *
 * 单块内存缓存：顺序读命中当前块，跨块时解密下一块。
 */
class EavDataSource(
    private val file: File,
    private val contentKey: ByteArray,
) : DataSource {

    private var raf: RandomAccessFile? = null
    private var header: EavHeader? = null
    private var headerBytes: ByteArray = ByteArray(0)
    private var chunkStart: LongArray = LongArray(0) // 每块的逻辑起始偏移
    private var totalLength = 0L
    private var position = 0L

    private var cachedIndex = -1
    private var cachedPlaintext: ByteArray? = null
    private var readCount = 0

    override fun addTransferListener(transferListener: TransferListener) = Unit

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        close()
        if (!file.exists()) throw IOException("eav file not found: $file")
        val reader = RandomAccessFile(file, "r")
        raf = reader
        try {
            // 读头并在本层完成 MAC 完整性校验（持有 contentKey 的一方负责）
            reader.seek(0)
            val prefix = ByteArray(EavConstants.PREFIX_SIZE)
            reader.readFully(prefix)
            val p = EavReader.parsePrefix(prefix)
            if (p.headerSize < EavConstants.PREFIX_SIZE || p.headerSize > MAX_HEADER) {
                throw IOException("implausible header size ${p.headerSize}")
            }
            val all = ByteArray(p.headerSize)
            reader.seek(0)
            reader.readFully(all)
            val header = try {
                EavReader.parseAndVerify(all, contentKey)
            } catch (e: EavFormatException) {
                throw IOException("EAV header verification failed: ${e.message}", e)
            }
            this.header = header
            this.headerBytes = all

            // 逻辑偏移表：header ‖ (chunk_i 密文 size − 16)
            val starts = LongArray(header.chunks.size)
            var pos = header.headerSize.toLong()
            for (i in header.chunks.indices) {
                starts[i] = pos
                pos += header.chunks[i].size - 16L
            }
            chunkStart = starts
            totalLength = pos
            readCount = 0
            android.util.Log.i("EavPlayer", "DS open header=${header.headerSize} chunks=${header.chunks.size} total=$totalLength")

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
            if (readCount++ < 200) android.util.Log.i("EavPlayer", "DS EOF at $position/$totalLength")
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
        if (readCount++ < 40 || readCount % 200 == 0) {
            android.util.Log.i("EavPlayer", "DS read pos=${position - written}+$written -> $position (req=$length)")
        }
        return written
    }

    override fun getUri(): Uri = Uri.fromFile(file)

    @Throws(IOException::class)
    override fun close() {
        raf?.close()
        raf = null
        header = null
        headerBytes = ByteArray(0)
        chunkStart = LongArray(0)
        totalLength = 0L
        position = 0L
        cachedIndex = -1
        cachedPlaintext = null
    }

    // ------------------------------------------------------------------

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

    private fun plaintextOf(index: Int, header: EavHeader): ByteArray {
        cachedPlaintext?.let { if (cachedIndex == index) return it }
        val reader = raf ?: throw IOException("closed")
        val entry = header.chunks[index]
        val cipherBytes = ByteArray(entry.size)
        reader.seek(entry.offset)
        reader.readFully(cipherBytes)
        val plain = try {
            ChunkCipher(contentKey, header.fileUuid, header.chunkSalt).open(index, cipherBytes)
        } catch (e: Exception) {
            throw IOException("chunk $index decrypt failed (corrupted?)", e)
        }
        android.util.Log.i("EavPlayer", "DS decrypt chunk[$index] ${cipherBytes.size}->${plain.size}")
        cachedIndex = index
        cachedPlaintext = plain
        return plain
    }

    companion object {
        private const val MAX_HEADER = 64L * 1024 * 1024
    }
}
