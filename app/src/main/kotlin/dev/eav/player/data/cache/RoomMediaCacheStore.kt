package dev.eav.player.data.cache

import dev.eav.player.data.db.CachedMediaEntity
import dev.eav.player.data.db.EavCacheDao
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * 密文块缓存存储接口（由 [RoomMediaCacheStore] 基于 SQLite + Room 实现）。
 *
 * 约定：磁盘上始终原样保存 `.eav` 密文（明文头 + 各 chunk 密文按原容器绝对偏移落盘），
 * 不落盘任何明文媒体帧或明文 contentKey；chunk 完整性由 GCM tag 天然校验。
 */
interface ChunkCacheStore {
    suspend fun ensureMedia(mediaId: String, title: String, kind: String, totalSize: Long)
    suspend fun readHeaderIfCached(mediaId: String): ByteArray?
    suspend fun writeHeader(mediaId: String, headerBytes: ByteArray, chunkCount: Int)
    suspend fun invalidateHeader(mediaId: String)
    suspend fun getKeyEnvelope(mediaId: String): ByteArray?
    suspend fun saveKeyEnvelope(mediaId: String, envelope: ByteArray)
    suspend fun readChunkIfCached(mediaId: String, chunkIndex: Int, offset: Long, size: Int): ByteArray?
    suspend fun writeChunk(mediaId: String, chunkIndex: Int, offset: Long, ciphertext: ByteArray)
    suspend fun invalidateChunk(mediaId: String, chunkIndex: Int)
    suspend fun getMedia(mediaId: String): CachedMediaEntity?
    fun observeMedia(mediaId: String): Flow<CachedMediaEntity?>
    fun observeAllMedia(): Flow<List<CachedMediaEntity>>
}

/**
 * 基于 SQLite + Room 元数据登记 + 本地稀疏密文文件的缓存实现。
 *
 * - 热路径命中判断走内存 [BitSet]（从 Room `cached_chunk` 表按需加载一次，O(1) 查表）；
 * - 磁盘文件按 `entry.offset` 原样落盘，写盘后在 Room 事务内登记 chunk 并刷新统计；
 * - 若系统清理了缓存文件，自动重置该媒体在 Room 中的块登记，无缝回源重拉。
 */
class RoomMediaCacheStore(
    private val dao: EavCacheDao,
    private val cacheRootDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
) : ChunkCacheStore {

    private val fileLocks = ConcurrentHashMap<String, ReentrantReadWriteLock>()
    private val loadedBitSets = ConcurrentHashMap<String, BitSet>()

    private fun lockFor(mediaId: String): ReentrantReadWriteLock =
        fileLocks.computeIfAbsent(mediaId) { ReentrantReadWriteLock() }

    fun cacheFileFor(mediaId: String): File {
        if (!cacheRootDir.exists()) cacheRootDir.mkdirs()
        return File(cacheRootDir, "$mediaId.eav.cache")
    }

    override suspend fun ensureMedia(mediaId: String, title: String, kind: String, totalSize: Long) {
        val file = cacheFileFor(mediaId)
        val now = clock()
        dao.ensureMedia(mediaId, title, kind, totalSize, file.absolutePath, now)

        // 如果系统清掉了缓存目录里的文件，但 DB 里还有旧记录，重置该媒体缓存状态
        val existing = dao.getMedia(mediaId)
        if (existing != null && (existing.headerCached || existing.cachedChunks > 0) && !file.exists()) {
            dao.resetMediaCache(mediaId, now)
            loadedBitSets[mediaId] = BitSet()
            return
        }

        // 预热该媒体的已缓存 chunk 位图
        loadBitSet(mediaId)
    }

    override suspend fun readHeaderIfCached(mediaId: String): ByteArray? {
        val meta = dao.getMedia(mediaId) ?: return null
        if (!meta.headerCached || meta.headerSize <= 0) return null
        val file = File(meta.cacheFilePath)
        val bytes = lockFor(mediaId).read {
            if (!file.exists() || file.length() < meta.headerSize.toLong()) {
                null
            } else {
                RandomAccessFile(file, "r").use { raf ->
                    val buf = ByteArray(meta.headerSize)
                    raf.seek(0L)
                    raf.readFully(buf)
                    buf
                }
            }
        }
        if (bytes == null) {
            dao.resetMediaCache(mediaId, clock())
            loadedBitSets[mediaId] = BitSet()
        } else {
            dao.touchMedia(mediaId, clock())
        }
        return bytes
    }

    override suspend fun writeHeader(mediaId: String, headerBytes: ByteArray, chunkCount: Int) {
        val file = cacheFileFor(mediaId)
        lockFor(mediaId).write {
            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(0L)
                raf.write(headerBytes)
            }
        }
        dao.markHeaderCached(mediaId, headerBytes.size, chunkCount, clock())
    }

    override suspend fun invalidateHeader(mediaId: String) {
        dao.clearHeaderCached(mediaId, clock())
    }

    override suspend fun getKeyEnvelope(mediaId: String): ByteArray? {
        val b64 = dao.getMedia(mediaId)?.envelopeBase64 ?: return null
        return runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
    }

    override suspend fun saveKeyEnvelope(mediaId: String, envelope: ByteArray) {
        val b64 = Base64.getEncoder().encodeToString(envelope)
        dao.saveEnvelope(mediaId, b64, clock())
    }

    override suspend fun readChunkIfCached(
        mediaId: String,
        chunkIndex: Int,
        offset: Long,
        size: Int,
    ): ByteArray? {
        val bits = loadBitSet(mediaId)
        val present = synchronized(bits) { bits.get(chunkIndex) }
        if (!present) return null

        val file = cacheFileFor(mediaId)
        val bytes = lockFor(mediaId).read {
            if (!file.exists() || file.length() < offset + size.toLong()) {
                null
            } else {
                RandomAccessFile(file, "r").use { raf ->
                    val buf = ByteArray(size)
                    raf.seek(offset)
                    raf.readFully(buf)
                    buf
                }
            }
        }
        if (bytes == null) {
            invalidateChunk(mediaId, chunkIndex)
            return null
        }
        return bytes
    }

    override suspend fun writeChunk(
        mediaId: String,
        chunkIndex: Int,
        offset: Long,
        ciphertext: ByteArray,
    ) {
        val file = cacheFileFor(mediaId)
        lockFor(mediaId).write {
            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(offset)
                raf.write(ciphertext)
            }
        }
        dao.recordChunkCached(mediaId, chunkIndex, offset, ciphertext.size, clock())
        val bits = loadBitSet(mediaId)
        synchronized(bits) { bits.set(chunkIndex) }
    }

    override suspend fun invalidateChunk(mediaId: String, chunkIndex: Int) {
        loadedBitSets[mediaId]?.let { bits ->
            synchronized(bits) { bits.clear(chunkIndex) }
        }
        dao.removeChunkAndRefresh(mediaId, chunkIndex, clock())
    }

    override suspend fun getMedia(mediaId: String): CachedMediaEntity? = dao.getMedia(mediaId)

    override fun observeMedia(mediaId: String): Flow<CachedMediaEntity?> = dao.observeMedia(mediaId)

    override fun observeAllMedia(): Flow<List<CachedMediaEntity>> = dao.observeAllMedia()

    private suspend fun loadBitSet(mediaId: String): BitSet {
        loadedBitSets[mediaId]?.let { return it }
        val indices = dao.getCachedChunkIndices(mediaId)
        val bitSet = BitSet()
        for (idx in indices) {
            if (idx >= 0) bitSet.set(idx)
        }
        return loadedBitSets.putIfAbsent(mediaId, bitSet) ?: bitSet
    }
}
