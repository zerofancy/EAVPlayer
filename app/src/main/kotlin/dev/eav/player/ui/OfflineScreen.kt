package dev.eav.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.AsyncImage
import dev.eav.player.data.db.CachedMediaEntity
import dev.eav.player.ui.cover.EavCoverRequest

/**
 * 本地离线与缓存管理页（飞行模式 / 未登录可直接进入）：
 * - 分区展示「已保存（永久 · filesDir）」与「自动缓存（LRU · cacheDir）」；
 * - 支持直接离线播放（直连 FileChunkSource）、自动缓存转存为永久保存、单条删除与一键清空自动缓存。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OfflineScreen(
    savedMedia: List<CachedMediaEntity>,
    autoCachedMedia: List<CachedMediaEntity>,
    savedBytes: Long,
    autoCachedBytes: Long,
    maxAutoCacheBytes: Long,
    imageLoader: ImageLoader,
    onPlayOffline: (String) -> Unit,
    onPromoteToSaved: (String) -> Unit,
    onDeleteMedia: (String) -> Unit,
    onClearAutoCache: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("离线与缓存") },
                actions = {
                    if (autoCachedMedia.isNotEmpty()) {
                        TextButton(onClick = onClearAutoCache) {
                            Icon(Icons.Filled.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("清空自动缓存")
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // 存储总览卡片
            item(key = "storage_summary") {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("已保存（永久 · filesDir）", style = MaterialTheme.typography.labelLarge)
                            Text(
                                text = "${savedMedia.size} 项 · ${formatByteSize(savedBytes)}",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("自动缓存（LRU · cacheDir）", style = MaterialTheme.typography.labelMedium)
                            val limitText = if (maxAutoCacheBytes > 0L) formatByteSize(maxAutoCacheBytes) else "不限"
                            Text(
                                text = "${formatByteSize(autoCachedBytes)} / $limitText",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (maxAutoCacheBytes > 0L) {
                            val ratio = (autoCachedBytes.toFloat() / maxAutoCacheBytes.toFloat()).coerceIn(0f, 1f)
                            LinearProgressIndicator(
                                progress = { ratio },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            // 已保存（永久）列表
            item(key = "saved_header") {
                Text(
                    text = "已保存（永久离线 · 不受自动清理影响）",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (savedMedia.isEmpty()) {
                item(key = "saved_empty") {
                    Text(
                        text = "暂无手动保存的媒体。在媒体库点击下载图标即可永久保存到本地。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(savedMedia, key = { "saved_${it.mediaId}" }) { entity ->
                    OfflineMediaCard(
                        entity = entity,
                        imageLoader = imageLoader,
                        onPlay = { onPlayOffline(entity.mediaId) },
                        onPromote = null,
                        onDelete = { onDeleteMedia(entity.mediaId) },
                    )
                }
            }

            // 自动缓存列表
            item(key = "auto_header") {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "自动缓存（播放时边下边存 · 超上限自动 LRU 淘汰）",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
            if (autoCachedMedia.isEmpty()) {
                item(key = "auto_empty") {
                    Text(
                        text = "暂无自动缓存记录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(autoCachedMedia, key = { "auto_${it.mediaId}" }) { entity ->
                    OfflineMediaCard(
                        entity = entity,
                        imageLoader = imageLoader,
                        onPlay = { onPlayOffline(entity.mediaId) },
                        onPromote = if (entity.isFullyCached) {
                            { onPromoteToSaved(entity.mediaId) }
                        } else {
                            null
                        },
                        onDelete = { onDeleteMedia(entity.mediaId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun OfflineMediaCard(
    entity: CachedMediaEntity,
    imageLoader: ImageLoader,
    onPlay: () -> Unit,
    onPromote: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    val canPlayOffline = entity.isFullyCached && entity.kind == "video"
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .then(if (canPlayOffline) Modifier.clickable(onClick = onPlay) else Modifier),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(108.dp)
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.VideoFile,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                AsyncImage(
                    model = EavCoverRequest(mediaId = entity.mediaId),
                    imageLoader = imageLoader,
                    contentDescription = entity.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                if (entity.durationMs > 0L) {
                    Surface(
                        color = Color.Black.copy(alpha = 0.72f),
                        shape = RoundedCornerShape(4.dp),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp),
                    ) {
                        Text(
                            text = formatMediaDuration(entity.durationMs),
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = entity.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val statusText = when {
                    entity.isFullyCached -> "完整可离线播 · ${formatByteSize(entity.cachedBytes)}"
                    entity.chunkCount > 0 -> "部分缓存 ${entity.cachedChunks}/${entity.chunkCount} 块 · ${formatByteSize(entity.cachedBytes)}"
                    else -> "仅元信息"
                }
                Text(
                    text = statusText + if (entity.previewCached) " · 含预览图" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (canPlayOffline) {
                    IconButton(onClick = onPlay) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = "离线播放",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                if (onPromote != null) {
                    IconButton(onClick = onPromote) {
                        Icon(
                            imageVector = Icons.Filled.BookmarkAdd,
                            contentDescription = "转存为永久保存",
                        )
                    }
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = "删除本地文件",
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}
