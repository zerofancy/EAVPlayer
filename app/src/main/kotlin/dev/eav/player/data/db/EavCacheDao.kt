package dev.eav.player.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface EavCacheDao {

    @Query("SELECT * FROM cached_media WHERE mediaId = :mediaId")
    suspend fun getMedia(mediaId: String): CachedMediaEntity?

    @Query("SELECT * FROM cached_media WHERE mediaId = :mediaId")
    fun observeMedia(mediaId: String): Flow<CachedMediaEntity?>

    @Query("SELECT * FROM cached_media ORDER BY lastAccessedAt DESC")
    suspend fun getAllMedia(): List<CachedMediaEntity>

    @Query("SELECT * FROM cached_media ORDER BY lastAccessedAt DESC")
    fun observeAllMedia(): Flow<List<CachedMediaEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMediaIgnore(entity: CachedMediaEntity): Long

    @Query(
        """
        UPDATE cached_media
        SET title = :title,
            kind = :kind,
            totalSize = CASE WHEN :totalSize > 0 THEN :totalSize ELSE totalSize END,
            cacheFilePath = :cacheFilePath,
            lastAccessedAt = :now,
            updatedAt = :now
        WHERE mediaId = :mediaId
        """,
    )
    suspend fun updateMediaMetadata(
        mediaId: String,
        title: String,
        kind: String,
        totalSize: Long,
        cacheFilePath: String,
        now: Long,
    )

    @Query(
        """
        UPDATE cached_media
        SET headerSize = :headerSize,
            chunkCount = :chunkCount,
            headerCached = 1,
            lastAccessedAt = :now,
            updatedAt = :now
        WHERE mediaId = :mediaId
        """,
    )
    suspend fun markHeaderCached(mediaId: String, headerSize: Int, chunkCount: Int, now: Long)

    @Query("UPDATE cached_media SET headerCached = 0, updatedAt = :now WHERE mediaId = :mediaId")
    suspend fun clearHeaderCached(mediaId: String, now: Long)

    @Query("UPDATE cached_media SET envelopeBase64 = :envelopeBase64, updatedAt = :now WHERE mediaId = :mediaId")
    suspend fun saveEnvelope(mediaId: String, envelopeBase64: String, now: Long)

    @Query("UPDATE cached_media SET lastAccessedAt = :now WHERE mediaId = :mediaId")
    suspend fun touchMedia(mediaId: String, now: Long)

    @Query("SELECT chunkIndex FROM cached_chunk WHERE mediaId = :mediaId ORDER BY chunkIndex ASC")
    suspend fun getCachedChunkIndices(mediaId: String): List<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChunk(chunk: CachedChunkEntity)

    @Query("DELETE FROM cached_chunk WHERE mediaId = :mediaId AND chunkIndex = :chunkIndex")
    suspend fun deleteChunk(mediaId: String, chunkIndex: Int)

    @Query("DELETE FROM cached_chunk WHERE mediaId = :mediaId")
    suspend fun deleteAllChunks(mediaId: String)

    @Query("DELETE FROM cached_media WHERE mediaId = :mediaId")
    suspend fun deleteMedia(mediaId: String)

    @Query("SELECT COUNT(*) FROM cached_chunk WHERE mediaId = :mediaId")
    suspend fun countCachedChunks(mediaId: String): Int

    @Query("SELECT COALESCE(SUM(size), 0) FROM cached_chunk WHERE mediaId = :mediaId")
    suspend fun sumCachedChunkBytes(mediaId: String): Long

    @Query(
        """
        UPDATE cached_media
        SET cachedChunks = :cachedChunks,
            cachedBytes = :cachedBytes,
            lastAccessedAt = :now,
            updatedAt = :now
        WHERE mediaId = :mediaId
        """,
    )
    suspend fun updateCacheStats(mediaId: String, cachedChunks: Int, cachedBytes: Long, now: Long)

    /** 幂等登记媒体行（若已存在则保留缓存统计与信封，仅刷新标题/路径/访问时间）。 */
    @Transaction
    suspend fun ensureMedia(
        mediaId: String,
        title: String,
        kind: String,
        totalSize: Long,
        cacheFilePath: String,
        now: Long,
    ) {
        val inserted = insertMediaIgnore(
            CachedMediaEntity(
                mediaId = mediaId,
                title = title,
                kind = kind,
                totalSize = totalSize,
                headerSize = 0,
                chunkCount = 0,
                cachedChunks = 0,
                cachedBytes = 0L,
                headerCached = false,
                envelopeBase64 = null,
                cacheFilePath = cacheFilePath,
                lastAccessedAt = now,
                updatedAt = now,
            ),
        )
        if (inserted == -1L) {
            updateMediaMetadata(mediaId, title, kind, totalSize, cacheFilePath, now)
        }
    }

    /** 原子登记单个已落盘 chunk 并刷新汇总统计。 */
    @Transaction
    suspend fun recordChunkCached(
        mediaId: String,
        chunkIndex: Int,
        offset: Long,
        size: Int,
        now: Long,
    ) {
        upsertChunk(
            CachedChunkEntity(
                mediaId = mediaId,
                chunkIndex = chunkIndex,
                offset = offset,
                size = size,
                writtenAt = now,
            ),
        )
        val count = countCachedChunks(mediaId)
        val bytes = sumCachedChunkBytes(mediaId)
        updateCacheStats(mediaId, count, bytes, now)
    }

    /** 原子移除损坏 chunk 登记并刷新汇总统计。 */
    @Transaction
    suspend fun removeChunkAndRefresh(mediaId: String, chunkIndex: Int, now: Long) {
        deleteChunk(mediaId, chunkIndex)
        val count = countCachedChunks(mediaId)
        val bytes = sumCachedChunkBytes(mediaId)
        updateCacheStats(mediaId, count, bytes, now)
    }

    /** 清空某媒体的全部块登记（如底层缓存文件被系统清理后重建）。 */
    @Transaction
    suspend fun resetMediaCache(mediaId: String, now: Long) {
        deleteAllChunks(mediaId)
        clearHeaderCached(mediaId, now)
        updateCacheStats(mediaId, 0, 0L, now)
    }
}
