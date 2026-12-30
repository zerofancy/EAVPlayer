package dev.eav.player.data.cache

import dev.eav.core.format.EavReader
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
 * 密文块缓存与离线保存存储接口（由 [RoomMediaCacheStore] 基于 SQLite + Room 实现）。
 *
 * 双层存储约定：
 * - **自动缓存**（`AUTO_CACHE`）：播放时边下边存，位于 `cacheDir/eav-cache/`，受 LRU 容量上限约束；
 * - **手动保存**（`SAVED`）：用户明确保存，位于 `filesDir/eav-saved/`，永久留存、不参与 LRU；
 * - 磁盘上始终原样保存 `.eav` / `.preview.eavp` / 封面密文，绝不落盘明文媒体帧、明文封面或明文 contentKey。
 */
interface ChunkCacheStore {
    suspend fun ensureMedia(
        mediaId: String,
        title: String,
        kind: String,
        totalSize: Long,
        durationMs: Long = 0L,
        hasCover: Boolean = false,
        hasPreview: Boolean = false,
    )

    suspend fun readHeaderIfCached(mediaId: String): ByteArray?
    suspend fun writeHeader(mediaId: String, headerBytes: ByteArray, chunkCount: Int)
    suspend fun invalidateHeader(mediaId: String)
    suspend fun getKeyEnvelope(mediaId: String): ByteArray?
    suspend fun saveKeyEnvelope(mediaId: String, envelope: ByteArray)
    suspend fun readChunkIfCached(mediaId: String, chunkIndex: Int, offset: Long, size: Int): ByteArray?
    suspend fun writeChunk(mediaId: String, chunkIndex: Int, offset: Long, ciphertext: ByteArray)
    suspend fun invalidateChunk(mediaId: String, chunkIndex: Int)
    suspend fun isChunkCached(mediaId: String, chunkIndex: Int): Boolean

    // 内嵌封面密文读写（优先直读本地 `.eav` 内嵌区，其次读自动缓存封面切片）
    suspend fun readCoverCiphertext(mediaId: String): ByteArray?
    suspend fun writeCoverCache(mediaId: String, encryptedCover: ByteArray)
    suspend fun writeEmbeddedCover(mediaId: String, offset: Long, encryptedCover: ByteArray)

    // 独立加密进度预览图包读写（随自动缓存落 cacheDir，随手动保存落 filesDir）
    suspend fun readPreviewCiphertext(mediaId: String): ByteArray?
    suspend fun writePreviewCiphertext(mediaId: String, encryptedPreview: ByteArray)

    // 双层存储管理 & LRU 淘汰
    fun markActive(mediaId: String)
    fun unmarkActive(mediaId: String)
    suspend fun prepareForSave(
        mediaId: String,
        title: String,
        kind: String,
        totalSize: Long,
        durationMs: Long = 0L,
        hasCover: Boolean = false,
        hasPreview: Boolean = false,
    )
    suspend fun evictAutoCacheIfNeeded(excludeMediaId: String? = null): Int
    suspend fun deleteMediaCache(mediaId: String)
    suspend fun clearAutoCache(): Int

    suspend fun getMedia(mediaId: String): CachedMediaEntity?
    fun observeMedia(mediaId: String): Flow<CachedMediaEntity?>
    fun observeAllMedia(): Flow<List<CachedMediaEntity>>
    fun observeAutoCachedMedia(): Flow<List<CachedMediaEntity>>
    fun observeSavedMedia(): Flow<List<CachedMediaEntity>>
    fun observeAutoCachedBytes(): Flow<Long>
    fun observeSavedBytes(): Flow<Long>
}

/**
 * 基于 SQLite + Room 元数据登记 + 双目录密文文件的存储实现：
 * - [cacheRootDir]（`cacheDir/eav-cache`）：自动缓存目录，带 LRU 自动清理；
 * - [savedRootDir]（`filesDir/eav-saved`）：用户手动保存目录，永久留存。
 */
class RoomMediaCacheStore(
    private val dao: EavCacheDao,
    private val cacheRootDir: File,
    private val savedRootDir: File = File(cacheRootDir.parentFile ?: cacheRootDir, "eav-saved"),
    private val maxAutoCacheBytesProvider: () -> Long = { DEFAULT_MAX_AUTO_CACHE_BYTES },
    private val clock: () -> Long = System::currentTimeMillis,
) : ChunkCacheStore {

    private val fileLocks = ConcurrentHashMap<String, ReentrantReadWriteLock>()
    private val loadedBitSets = ConcurrentHashMap<String, BitSet>()
    private val activeMediaIds = ConcurrentHashMap.newKeySet<String>()
    private val lastTouchAt = ConcurrentHashMap<String, Long>()
    private val evictLock = Any()

    private fun lockFor(mediaId: String): ReentrantReadWriteLock =
        fileLocks.computeIfAbsent(mediaId) { ReentrantReadWriteLock() }

    fun cacheFileFor(mediaId: String): File {
        if (!cacheRootDir.exists()) cacheRootDir.mkdirs()
        return File(cacheRootDir, "$mediaId.eav.cache")
    }

    fun savedFileFor(mediaId: String): File {
        if (!savedRootDir.exists()) savedRootDir.mkdirs()
        return File(savedRootDir, "$mediaId.eav")
    }

    fun autoPreviewFileFor(mediaId: String): File {
        if (!cacheRootDir.exists()) cacheRootDir.mkdirs()
        return File(cacheRootDir, "$mediaId.preview.eavp")
    }

    fun savedPreviewFileFor(mediaId: String): File {
        if (!savedRootDir.exists()) savedRootDir.mkdirs()
        return File(savedRootDir, "$mediaId.preview.eavp")
    }

    fun autoCoverFileFor(mediaId: String): File {
        val dir = File(cacheRootDir, "covers")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "$mediaId.cover.eavc")
    }

    private suspend fun activeDataFileFor(mediaId: String): File {
        val meta = dao.getMedia(mediaId)
        return when {
            meta != null && meta.cacheFilePath.isNotBlank() -> File(meta.cacheFilePath)
            meta?.isSaved == true -> savedFileFor(mediaId)
            else -> cacheFileFor(mediaId)
        }
    }

    override suspend fun ensureMedia(
        mediaId: String,
        title: String,
        kind: String,
        totalSize: Long,
        durationMs: Long,
        hasCover: Boolean,
        hasPreview: Boolean,
    ) {
        val defaultFile = cacheFileFor(mediaId)
        val now = clock()
        dao.ensureMedia(
            mediaId = mediaId,
            title = title,
            kind = kind,
            totalSize = totalSize,
            defaultCacheFilePath = defaultFile.absolutePath,
            durationMs = durationMs,
            hasCover = hasCover,
            hasPreview = hasPreview,
            now = now,
        )

        val existing = dao.getMedia(mediaId)
        val file = existing?.cacheFilePath?.takeIf { it.isNotBlank() }?.let(::File) ?: defaultFile
        if (existing != null && (existing.headerCached || existing.cachedChunks > 0) && !file.exists()) {
            dao.resetMediaCache(mediaId, now)
            loadedBitSets[mediaId] = BitSet()
            return
        }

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
            touchThrottled(mediaId)
        }
        return bytes
    }

    override suspend fun writeHeader(mediaId: String, headerBytes: ByteArray, chunkCount: Int) {
        val file = activeDataFileFor(mediaId)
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

    override suspend fun isChunkCached(mediaId: String, chunkIndex: Int): Boolean {
        val bits = loadBitSet(mediaId)
        return synchronized(bits) { bits.get(chunkIndex) }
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

        val file = activeDataFileFor(mediaId)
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
        touchThrottled(mediaId)
        return bytes
    }

    override suspend fun writeChunk(
        mediaId: String,
        chunkIndex: Int,
        offset: Long,
        ciphertext: ByteArray,
    ) {
        val file = activeDataFileFor(mediaId)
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

        val meta = dao.getMedia(mediaId)
        if (meta != null && !meta.isSaved) {
            evictAutoCacheIfNeeded(excludeMediaId = mediaId)
        }
    }

    override suspend fun invalidateChunk(mediaId: String, chunkIndex: Int) {
        loadedBitSets[mediaId]?.let { bits ->
            synchronized(bits) { bits.clear(chunkIndex) }
        }
        dao.removeChunkAndRefresh(mediaId, chunkIndex, clock())
    }

    // ------------------------------------------------------------------
    // 内嵌封面密文读写
    // ------------------------------------------------------------------

    override suspend fun readCoverCiphertext(mediaId: String): ByteArray? {
        // 1. 若本地 `.eav` 已包含内嵌封面，直接按 coverRecord 偏移切片读取
        val meta = dao.getMedia(mediaId)
        if (meta != null && meta.headerCached && meta.headerSize > 0) {
            val file = File(meta.cacheFilePath)
            val embedded = lockFor(mediaId).read {
                runCatching {
                    if (!file.exists() || file.length() < meta.headerSize.toLong()) return@runCatching null
                    RandomAccessFile(file, "r").use { raf ->
                        val headBytes = ByteArray(meta.headerSize)
                        raf.seek(0L)
                        raf.readFully(headBytes)
                        val cover = EavReader.parse(headBytes).cover ?: return@runCatching null
                        if (file.length() < cover.offset + cover.size.toLong()) return@runCatching null
                        val buf = ByteArray(cover.size)
                        raf.seek(cover.offset)
                        raf.readFully(buf)
                        buf
                    }
                }.getOrNull()
            }
            if (embedded != null) return embedded
        }

        // 2. 回退到独立拉取的封面密文缓存（列表浏览时尚未下载视频主体）
        val cached = autoCoverFileFor(mediaId)
        return if (cached.exists() && cached.length() > 0L) {
            runCatching { cached.readBytes() }.getOrNull()
        } else {
            null
        }
    }

    override suspend fun writeCoverCache(mediaId: String, encryptedCover: ByteArray) {
        val file = autoCoverFileFor(mediaId)
        file.parentFile?.mkdirs()
        file.writeBytes(encryptedCover)
    }

    override suspend fun writeEmbeddedCover(mediaId: String, offset: Long, encryptedCover: ByteArray) {
        val file = activeDataFileFor(mediaId)
        lockFor(mediaId).write {
            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(offset)
                raf.write(encryptedCover)
            }
        }
    }

    // ------------------------------------------------------------------
    // 独立加密进度预览图包读写
    // ------------------------------------------------------------------

    override suspend fun readPreviewCiphertext(mediaId: String): ByteArray? {
        val saved = savedPreviewFileFor(mediaId)
        if (saved.exists() && saved.length() > 0L) {
            return runCatching { saved.readBytes() }.getOrNull()
        }
        val auto = autoPreviewFileFor(mediaId)
        if (auto.exists() && auto.length() > 0L) {
            return runCatching { auto.readBytes() }.getOrNull()
        }
        return null
    }

    override suspend fun writePreviewCiphertext(mediaId: String, encryptedPreview: ByteArray) {
        val isSaved = dao.getMedia(mediaId)?.isSaved == true
        val target = if (isSaved) savedPreviewFileFor(mediaId) else autoPreviewFileFor(mediaId)
        target.parentFile?.mkdirs()
        target.writeBytes(encryptedPreview)
        dao.updatePreviewCached(mediaId, true, clock())
    }

    // ------------------------------------------------------------------
    // 双层存储切换（AUTO_CACHE → SAVED）与 LRU 淘汰
    // ------------------------------------------------------------------

    override fun markActive(mediaId: String) {
        activeMediaIds.add(mediaId)
    }

    override fun unmarkActive(mediaId: String) {
        activeMediaIds.remove(mediaId)
    }

    /**
     * 将媒体切换为「用户手动保存（filesDir/eav-saved）」：
     * - 若此前在 `cacheDir/eav-cache` 已有部分或完整数据，直接搬迁至 `savedRootDir`（含预览包），免重复下载；
     * - 更新 Room `storageTier = SAVED`，使其永久脱离 LRU 自动清理。
     */
    override suspend fun prepareForSave(
        mediaId: String,
        title: String,
        kind: String,
        totalSize: Long,
        durationMs: Long,
        hasCover: Boolean,
        hasPreview: Boolean,
    ) {
        ensureMedia(mediaId, title, kind, totalSize, durationMs, hasCover, hasPreview)
        val existing = dao.getMedia(mediaId) ?: return
        val targetFile = savedFileFor(mediaId)
        val now = clock()

        if (!existing.isSaved || existing.cacheFilePath != targetFile.absolutePath) {
            val oldFile = File(existing.cacheFilePath)
            lockFor(mediaId).write {
                targetFile.parentFile?.mkdirs()
                if (oldFile.exists() && oldFile.absolutePath != targetFile.absolutePath) {
                    if (!oldFile.renameTo(targetFile)) {
                        oldFile.copyTo(targetFile, overwrite = true)
                        oldFile.delete()
                    }
                }
            }
            // 同步搬迁已缓存的进度预览包
            val oldPreview = autoPreviewFileFor(mediaId)
            val newPreview = savedPreviewFileFor(mediaId)
            if (oldPreview.exists() && oldPreview.absolutePath != newPreview.absolutePath) {
                newPreview.parentFile?.mkdirs()
                if (!oldPreview.renameTo(newPreview)) {
                    oldPreview.copyTo(newPreview, overwrite = true)
                    oldPreview.delete()
                }
            }
            dao.updateStorageTierAndPath(
                mediaId = mediaId,
                storageTier = CachedMediaEntity.STORAGE_TIER_SAVED,
                cacheFilePath = targetFile.absolutePath,
                now = now,
            )
        }
    }

    /**
     * 仅对 `AUTO_CACHE`（`cacheDir`）执行 LRU 淘汰；`SAVED`（`filesDir`）与正在播放/下载的活跃条目绝对豁免。
     * @return 本次淘汰的媒体条数
     */
    override suspend fun evictAutoCacheIfNeeded(excludeMediaId: String?): Int {
        val limit = maxAutoCacheBytesProvider()
        if (limit <= 0L) return 0 // <=0 表示不限
        var currentBytes = dao.sumCachedBytesByTier(CachedMediaEntity.STORAGE_TIER_AUTO_CACHE)
        if (currentBytes <= limit) return 0

        val targetBytes = (limit * EVICT_WATERMARK_RATIO).toLong()
        val candidates = dao.getAutoCacheLruCandidates()
        var evicted = 0
        for (entity in candidates) {
            if (currentBytes <= targetBytes) break
            if (entity.mediaId == excludeMediaId || entity.mediaId in activeMediaIds) continue
            deleteMediaInternal(entity)
            currentBytes = (currentBytes - entity.cachedBytes).coerceAtLeast(0L)
            evicted++
        }
        return evicted
    }

    override suspend fun deleteMediaCache(mediaId: String) {
        val entity = dao.getMedia(mediaId)
        if (entity != null) {
            deleteMediaInternal(entity)
        } else {
            // 兜底清理孤立文件
            cacheFileFor(mediaId).delete()
            savedFileFor(mediaId).delete()
            autoPreviewFileFor(mediaId).delete()
            savedPreviewFileFor(mediaId).delete()
            autoCoverFileFor(mediaId).delete()
        }
    }

    override suspend fun clearAutoCache(): Int {
        val candidates = dao.getAutoCacheLruCandidates()
        var removed = 0
        for (entity in candidates) {
            if (entity.mediaId in activeMediaIds) continue
            deleteMediaInternal(entity)
            removed++
        }
        return removed
    }

    override suspend fun getMedia(mediaId: String): CachedMediaEntity? = dao.getMedia(mediaId)

    override fun observeMedia(mediaId: String): Flow<CachedMediaEntity?> = dao.observeMedia(mediaId)

    override fun observeAllMedia(): Flow<List<CachedMediaEntity>> = dao.observeAllMedia()

    override fun observeAutoCachedMedia(): Flow<List<CachedMediaEntity>> =
        dao.observeMediaByTier(CachedMediaEntity.STORAGE_TIER_AUTO_CACHE)

    override fun observeSavedMedia(): Flow<List<CachedMediaEntity>> =
        dao.observeMediaByTier(CachedMediaEntity.STORAGE_TIER_SAVED)

    override fun observeAutoCachedBytes(): Flow<Long> =
        dao.observeCachedBytesByTier(CachedMediaEntity.STORAGE_TIER_AUTO_CACHE)

    override fun observeSavedBytes(): Flow<Long> =
        dao.observeCachedBytesByTier(CachedMediaEntity.STORAGE_TIER_SAVED)

    // ------------------------------------------------------------------

    private suspend fun deleteMediaInternal(entity: CachedMediaEntity) {
        val mediaId = entity.mediaId
        lockFor(mediaId).write {
            File(entity.cacheFilePath).delete()
            cacheFileFor(mediaId).delete()
            savedFileFor(mediaId).delete()
            autoPreviewFileFor(mediaId).delete()
            savedPreviewFileFor(mediaId).delete()
            autoCoverFileFor(mediaId).delete()
            loadedBitSets.remove(mediaId)
            lastTouchAt.remove(mediaId)
        }
        dao.deleteMedia(mediaId)
    }

    private suspend fun touchThrottled(mediaId: String) {
        val now = clock()
        val prev = lastTouchAt[mediaId] ?: 0L
        if (now - prev >= TOUCH_THROTTLE_MS) {
            lastTouchAt[mediaId] = now
            dao.touchMedia(mediaId, now)
        }
    }

    private suspend fun loadBitSet(mediaId: String): BitSet {
        loadedBitSets[mediaId]?.let { return it }
        val indices = dao.getCachedChunkIndices(mediaId)
        val bitSet = BitSet()
        for (idx in indices) {
            if (idx >= 0) bitSet.set(idx)
        }
        return loadedBitSets.putIfAbsent(mediaId, bitSet) ?: bitSet
    }

    companion object {
        const val DEFAULT_MAX_AUTO_CACHE_BYTES: Long = 2L * 1024 * 1024 * 1024 // 2 GiB
        private const val EVICT_WATERMARK_RATIO = 0.85
        private const val TOUCH_THROTTLE_MS = 60_000L
    }
}
