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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.AsyncImage
import dev.eav.player.data.cache.SaveTaskState
import dev.eav.player.data.db.CachedMediaEntity
import dev.eav.player.net.MediaItem
import dev.eav.player.ui.cover.EavCoverRequest
import java.util.Locale

private val KIND_FILTERS = listOf(
    "all" to "全部",
    "video" to "视频",
    "image" to "图片",
    "audio" to "音频",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    serverUrl: String,
    token: String?,
    libraryItems: List<MediaItem>,
    cachedById: Map<String, CachedMediaEntity>,
    saveTasks: Map<String, SaveTaskState>,
    imageLoader: ImageLoader,
    isRefreshing: Boolean,
    errorMessage: String?,
    onRefresh: () -> Unit,
    onPlayRemote: (MediaItem) -> Unit,
    onSaveMedia: (MediaItem) -> Unit,
    onCancelSave: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenOffline: () -> Unit,
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedKind by rememberSaveable { mutableStateOf("all") }

    val filteredItems = remember(libraryItems, searchQuery, selectedKind) {
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        libraryItems.filter { item ->
            val kindOk = selectedKind == "all" || item.kind == selectedKind
            val queryOk = q.isEmpty() || item.title.lowercase(Locale.ROOT).contains(q)
            kindOk && queryOk
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("媒体库") },
                actions = {
                    if (token != null) {
                        IconButton(onClick = onRefresh, enabled = !isRefreshing) {
                            if (isRefreshing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(Icons.Filled.Refresh, contentDescription = "刷新媒体库")
                            }
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        if (token == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.CloudOff,
                        contentDescription = null,
                        modifier = Modifier.size(48.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "尚未连接云端媒体库",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = "登录后即可浏览加密云端媒体，或直接查看已保存到本地的离线视频。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = onOpenSettings) {
                            Text("连接服务器")
                        }
                        FilledTonalButton(onClick = onOpenOffline) {
                            Text("查看本地离线")
                        }
                    }
                }
            }
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("搜索媒体标题…") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Filled.Close, contentDescription = "清空搜索")
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )

            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(KIND_FILTERS) { (key, label) ->
                    FilterChip(
                        selected = selectedKind == key,
                        onClick = { selectedKind = key },
                        label = { Text(label) },
                    )
                }
            }

            errorMessage?.let { err ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = err,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            if (filteredItems.isEmpty() && !isRefreshing) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (libraryItems.isEmpty()) "云端媒体库为空" else "没有匹配的媒体",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(filteredItems, key = { it.id }) { item ->
                        MediaLibraryCard(
                            item = item,
                            cached = cachedById[item.id],
                            saveTask = saveTasks[item.id],
                            serverUrl = serverUrl,
                            token = token,
                            imageLoader = imageLoader,
                            onPlay = { onPlayRemote(item) },
                            onSave = { onSaveMedia(item) },
                            onCancelSave = { onCancelSave(item.id) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MediaLibraryCard(
    item: MediaItem,
    cached: CachedMediaEntity?,
    saveTask: SaveTaskState?,
    serverUrl: String,
    token: String,
    imageLoader: ImageLoader,
    onPlay: () -> Unit,
    onSave: () -> Unit,
    onCancelSave: () -> Unit,
) {
    val isPlayable = item.kind == "video"
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isPlayable) Modifier.clickable(onClick = onPlay) else Modifier),
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 16:9 加密内嵌封面图（Coil 3 自定义解密 Fetcher）
                Box(
                    modifier = Modifier
                        .width(124.dp)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = when (item.kind) {
                            "video" -> Icons.Filled.VideoFile
                            "audio" -> Icons.Filled.AudioFile
                            else -> Icons.Filled.Image
                        },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(30.dp),
                    )
                    if (item.hasCover) {
                        AsyncImage(
                            model = EavCoverRequest(
                                mediaId = item.id,
                                serverUrl = serverUrl,
                                token = token,
                            ),
                            imageLoader = imageLoader,
                            contentDescription = item.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    if (item.durationMs > 0L) {
                        Surface(
                            color = Color.Black.copy(alpha = 0.72f),
                            shape = RoundedCornerShape(4.dp),
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(4.dp),
                        ) {
                            Text(
                                text = formatMediaDuration(item.durationMs),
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
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${formatByteSize(item.size)} · ${cacheBadgeSummary(cached)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (cached?.isSaved == true && cached.isFullyCached) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(4.dp),
                            ) {
                                Text(
                                    text = "已永久保存",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        } else if (cached?.isFullyCached == true) {
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                shape = RoundedCornerShape(4.dp),
                            ) {
                                Text(
                                    text = "已完整缓存",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (item.hasPreview) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(4.dp),
                            ) {
                                Text(
                                    text = "支持拖动预览",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (isPlayable) {
                        IconButton(onClick = onPlay) {
                            Icon(
                                imageVector = Icons.Filled.PlayArrow,
                                contentDescription = "播放",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    when {
                        saveTask?.status == SaveTaskState.Status.DOWNLOADING -> {
                            IconButton(onClick = onCancelSave) {
                                Icon(Icons.Filled.Close, contentDescription = "取消保存")
                            }
                        }
                        cached?.isSaved == true && cached.isFullyCached -> {
                            Icon(
                                imageVector = Icons.Filled.DownloadDone,
                                contentDescription = "已保存",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                        isPlayable -> {
                            IconButton(onClick = onSave) {
                                Icon(
                                    imageVector = Icons.Filled.Download,
                                    contentDescription = "保存到本地",
                                )
                            }
                        }
                    }
                }
            }

            if (saveTask != null && saveTask.status == SaveTaskState.Status.DOWNLOADING) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { saveTask.progress },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = if (saveTask.totalChunks > 0) {
                        "正在保存到本地：${saveTask.completedChunks}/${saveTask.totalChunks} 块"
                    } else {
                        "正在准备离线保存…"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            } else if (saveTask?.status == SaveTaskState.Status.FAILED && !saveTask.error.isNullOrBlank()) {
                Text(
                    text = "保存失败：${saveTask.error}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

private fun cacheBadgeSummary(cached: CachedMediaEntity?): String = when {
    cached == null || cached.chunkCount <= 0 -> "未缓存"
    cached.isFullyCached -> "${cached.chunkCount} 块"
    else -> "缓存 ${cached.cachedChunks}/${cached.chunkCount} 块"
}

internal fun formatByteSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KiB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MiB", mb)
    return String.format(Locale.US, "%.2f GiB", mb / 1024.0)
}

internal fun formatMediaDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}
