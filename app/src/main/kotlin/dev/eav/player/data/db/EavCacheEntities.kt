package dev.eav.player.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 本地密文缓存/保存媒体元信息表（SQLite + Room，Schema v2）。
 *
 * 双层存储约定：
 * - [STORAGE_TIER_AUTO_CACHE]：播放时自动边下边存，位于 `cacheDir/eav-cache/`，参与 LRU 自动淘汰；
 * - [STORAGE_TIER_SAVED]：用户主动离线保存，位于 `filesDir/eav-saved/`，永久保留、不参与 LRU，支持用户手动管理。
 */
@Entity(tableName = "cached_media")
data class CachedMediaEntity(
    @PrimaryKey val mediaId: String,
    val title: String,
    val kind: String,
    val totalSize: Long,
    val headerSize: Int,
    val chunkCount: Int,
    val cachedChunks: Int,
    val cachedBytes: Long,
    val headerCached: Boolean,
    val envelopeBase64: String?,
    val cacheFilePath: String,
    val lastAccessedAt: Long,
    val updatedAt: Long,
    @ColumnInfo(defaultValue = "0")
    val durationMs: Long = 0L,
    @ColumnInfo(defaultValue = "'AUTO_CACHE'")
    val storageTier: String = STORAGE_TIER_AUTO_CACHE,
    @ColumnInfo(defaultValue = "0")
    val previewCached: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    val hasCover: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    val hasPreview: Boolean = false,
) {
    val isFullyCached: Boolean
        get() = headerCached && chunkCount > 0 && cachedChunks >= chunkCount

    val isSaved: Boolean
        get() = storageTier == STORAGE_TIER_SAVED

    companion object {
        const val STORAGE_TIER_AUTO_CACHE = "AUTO_CACHE"
        const val STORAGE_TIER_SAVED = "SAVED"
    }
}

/**
 * 已完整落盘的密文 chunk 登记表（替代裸位图文件，事务安全、支持单块失效自愈）。
 */
@Entity(
    tableName = "cached_chunk",
    primaryKeys = ["mediaId", "chunkIndex"],
    foreignKeys = [
        ForeignKey(
            entity = CachedMediaEntity::class,
            parentColumns = ["mediaId"],
            childColumns = ["mediaId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["mediaId"])],
)
data class CachedChunkEntity(
    val mediaId: String,
    val chunkIndex: Int,
    val offset: Long,
    val size: Int,
    val writtenAt: Long,
)
