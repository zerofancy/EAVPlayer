package dev.eav.player.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 本地密文缓存媒体元信息表（SQLite + Room）。
 *
 * 磁盘上的 `cacheFilePath` 按原 `.eav` 容器绝对偏移存放明文头与各密文 chunk，
 * 本表记录整体缓存进度、HPKE 信封（密文形态，仍受设备私钥保护）与最近访问时间（供 M4 LRU 淘汰）。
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
) {
    val isFullyCached: Boolean
        get() = headerCached && chunkCount > 0 && cachedChunks >= chunkCount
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
