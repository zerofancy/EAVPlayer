package dev.eav.player.player

import android.net.Uri
import dev.eav.core.EavConstants
import dev.eav.core.format.EavHeader
import dev.eav.core.format.EavReader
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * EAV 密文数据源抽象（参见 `docs/EAV-SPEC-v0.md` §4）：
 * - [FileChunkSource]：本地 `.eav` 文件（M2 本地播 / M4 离线回放）
 * - [HttpChunkSource]：HTTP Range 流式拉取 + 预读 + 本地密文缓存（M3）
 *
 * 上层 [EavDataSource] 统一负责逻辑明文视图、头部 MAC 校验与 per-chunk AES-256-GCM 解密，
 * [EavExtractor] 完全感知不到底层数据源差异。
 */
interface ChunkSource : Closeable {
    val uri: Uri

    /** 每次 DataSource.open 时调用（ExoPlayer seek 会 close 后再次 open）。 */
    @Throws(IOException::class)
    fun open() = Unit

    /** 读取完整明文头字节（含末尾 32B MAC）。 */
    @Throws(IOException::class)
    fun readHeaderBytes(): ByteArray

    /** 按 chunk 表读取第 [chunkIndex] 块的完整密文（含 16B GCM tag）。 */
    @Throws(IOException::class)
    fun readChunkCiphertext(header: EavHeader, chunkIndex: Int): ByteArray

    /**
     * 头部 MAC 校验失败时通知底层源（例如清理损坏的本地缓存头）。
     * @return true 表示底层源已清理/切换，调用方应重试一次读取。
     */
    fun onHeaderCorrupted(): Boolean = false

    /**
     * 指定 chunk 的 GCM tag 认证失败时通知底层源（例如清除缓存位图并回源重拉）。
     * @return true 表示底层源已清理损坏缓存，调用方应重试一次读取。
     */
    fun onChunkCorrupted(chunkIndex: Int): Boolean = false
}

/**
 * 本地 `.eav` 文件数据源（M2 / M4 离线播）。
 */
class FileChunkSource(private val file: File) : ChunkSource {

    private var raf: RandomAccessFile? = null

    override val uri: Uri
        get() = Uri.fromFile(file)

    @Throws(IOException::class)
    override fun open() {
        close()
        if (!file.exists()) throw IOException("eav file not found: $file")
        raf = RandomAccessFile(file, "r")
    }

    @Throws(IOException::class)
    override fun readHeaderBytes(): ByteArray {
        val reader = raf ?: throw IOException("FileChunkSource not opened")
        reader.seek(0L)
        val prefix = ByteArray(EavConstants.PREFIX_SIZE)
        reader.readFully(prefix)
        val p = EavReader.parsePrefix(prefix)
        if (p.headerSize < EavConstants.PREFIX_SIZE || p.headerSize > MAX_HEADER) {
            throw IOException("implausible header size ${p.headerSize}")
        }
        val all = ByteArray(p.headerSize)
        reader.seek(0L)
        reader.readFully(all)
        return all
    }

    @Throws(IOException::class)
    override fun readChunkCiphertext(header: EavHeader, chunkIndex: Int): ByteArray {
        val reader = raf ?: throw IOException("FileChunkSource not opened")
        val entry = header.chunks[chunkIndex]
        val cipherBytes = ByteArray(entry.size)
        reader.seek(entry.offset)
        reader.readFully(cipherBytes)
        return cipherBytes
    }

    @Throws(IOException::class)
    override fun close() {
        raf?.close()
        raf = null
    }

    companion object {
        private const val MAX_HEADER = 64L * 1024 * 1024
    }
}
