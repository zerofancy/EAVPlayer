package dev.eav.player.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.eav.core.EavConstants
import dev.eav.core.format.EavReader
import dev.eav.core.toHex
import dev.eav.player.crypto.DeviceKeyManager
import dev.eav.player.data.cache.ChunkCacheStore
import dev.eav.player.data.db.CachedMediaEntity
import dev.eav.player.net.ApiClient
import dev.eav.player.net.MediaItem
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 开发控制台界面（纯 Jetpack Compose，M4 再演进为正式媒体库 UI）：
 * 登录 → 生成/加载设备密钥 → 注册公钥 → 浏览媒体库并流式播放（M3，SQLite+Room 缓存）→ 播放本地 EAV（M2）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConsoleScreen(
    serverUrl: String,
    onServerUrlChange: (String) -> Unit,
    token: String?,
    onTokenChange: (String?) -> Unit,
    libraryItems: List<MediaItem>,
    onLibraryItemsChange: (List<MediaItem>) -> Unit,
    status: String,
    onStatusChange: (String) -> Unit,
    logs: List<String>,
    onAppendLog: (String) -> Unit,
    cacheStore: ChunkCacheStore,
    onPlayLocal: (String) -> Unit,
    onPlayRemote: (MediaItem) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyManager = remember(context) { DeviceKeyManager(context.applicationContext) }

    val passwordState = rememberTextFieldState("changeme")
    var localPath by rememberSaveable { mutableStateOf("/data/data/dev.eav.player/files/eav-sample.eav") }

    val apiClient = remember(serverUrl) { ApiClient(serverUrl.trim()) }
    DisposableEffect(apiClient) {
        onDispose { apiClient.close() }
    }

    val cachedMediaList by cacheStore.observeAllMedia().collectAsState(initial = emptyList())
    val cachedById = remember(cachedMediaList) { cachedMediaList.associateBy { it.mediaId } }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("EAV Player") })
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = serverUrl,
                onValueChange = onServerUrlChange,
                label = { Text("服务器地址") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedSecureTextField(
                state = passwordState,
                label = { Text("口令") },
                modifier = Modifier.fillMaxWidth(),
            )

            FilledTonalButton(
                onClick = {
                    scope.launch {
                        try {
                            onStatusChange("登录中…")
                            val t = apiClient.login(passwordState.text.toString())
                            onTokenChange(t)
                            onAppendLog("登录成功，token = ${t.take(16)}…")
                            onStatusChange("已登录")
                        } catch (e: Exception) {
                            onAppendLog("登录失败: $e")
                            onStatusChange("登录失败")
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("1. 登录")
            }

            FilledTonalButton(
                onClick = {
                    val t = token
                    if (t == null) {
                        onAppendLog("请先登录")
                        return@FilledTonalButton
                    }
                    scope.launch {
                        try {
                            val pk = keyManager.ensurePublicKey()
                            onAppendLog("设备公钥: ${pk.toHex()}")
                            apiClient.putPublicKey(t, pk)
                            onAppendLog("公钥已注册到服务端")
                            onStatusChange("公钥已注册")
                        } catch (e: Exception) {
                            onAppendLog("注册失败: $e")
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("2. 生成/加载设备密钥并注册公钥")
            }

            FilledTonalButton(
                onClick = {
                    val t = token
                    if (t == null) {
                        onAppendLog("请先登录")
                        return@FilledTonalButton
                    }
                    scope.launch {
                        try {
                            val items = apiClient.library(t)
                            onLibraryItemsChange(items)
                            onAppendLog("媒体库 ${items.size} 项:")
                            items.forEach {
                                onAppendLog("  [${it.kind}] ${it.title} id=${it.id.take(8)}… size=${formatSize(it.size)}")
                            }
                            onStatusChange("媒体库: ${items.size} 项")
                        } catch (e: Exception) {
                            onAppendLog("获取媒体库失败: $e")
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("3. 刷新媒体库")
            }

            // M3 远程媒体库列表：视频条目支持直接点击流式播放，并展示 Room 记录的本地缓存进度
            if (libraryItems.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "远程媒体库（点击视频流式播放 · M3）",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    libraryItems.forEach { item ->
                        MediaLibraryItemCard(
                            item = item,
                            cached = cachedById[item.id],
                            onStreamPlay = { onPlayRemote(item) },
                        )
                    }
                }
            }

            FilledTonalButton(
                onClick = {
                    val t = token
                    if (t == null) {
                        onAppendLog("请先登录")
                        return@FilledTonalButton
                    }
                    scope.launch {
                        try {
                            val items = apiClient.library(t)
                            onLibraryItemsChange(items)
                            val item = items.firstOrNull()
                            if (item == null) {
                                onAppendLog("媒体库为空")
                                return@launch
                            }
                            onAppendLog("拉取 ${item.title} …")
                            val headerBytes = apiClient.readHeader(t, item.id)
                            val envelope = apiClient.readKeyEnvelope(t, item.id)
                            val ciphertext = apiClient.readData(t, item.id)

                            val uuid = headerBytes.copyOfRange(8, 24)
                            val info = EavConstants.hpkeInfo(uuid)
                            val contentKey = keyManager.openKeyEnvelope(envelope, info)
                            onAppendLog("content key 解封成功: ${contentKey.toHex().take(16)}…")

                            val header = EavReader.parseAndVerify(headerBytes, contentKey)
                            onAppendLog("头 MAC 校验通过: ${header.chunks.size} chunk, flags=0x${header.flags.toString(16)}")

                            val plaintexts = EavReader.decryptAll(header, contentKey, ciphertext)
                            val payloadSize = plaintexts.sumOf { it.size.toLong() }
                            onAppendLog("解密完成: $payloadSize 字节 (服务端记录 ${item.payloadSize})")
                            onStatusChange(if (payloadSize == item.payloadSize) "✓ 全链路验证通过" else "✗ 大小不匹配")
                        } catch (e: Exception) {
                            onAppendLog("验证失败: $e")
                            onStatusChange("验证失败")
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("4. 拉取第一条并解密验证")
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            OutlinedTextField(
                value = localPath,
                onValueChange = { localPath = it },
                label = { Text("本地 .eav 文件路径") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = { onPlayLocal(localPath.trim()) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("5. 播放本地 EAV 文件（M2）")
            }

            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "状态：$status",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "运行日志",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = logs.joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun MediaLibraryItemCard(
    item: MediaItem,
    cached: CachedMediaEntity?,
    onStreamPlay: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val cacheSummary = when {
                    cached == null || cached.chunkCount <= 0 -> "未缓存"
                    cached.isFullyCached -> "已完整缓存（${cached.chunkCount} 块）"
                    else -> "缓存 ${cached.cachedChunks}/${cached.chunkCount} 块（${formatSize(cached.cachedBytes)}）"
                }
                Text(
                    text = "[${item.kind}] ${formatSize(item.size)} · $cacheSummary",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (item.kind == "video") {
                Button(onClick = onStreamPlay) {
                    Text("流式播放")
                }
            }
        }
    }
}

private fun formatSize(bytes: Long): String {
    if (bytes < 1024L) return "${bytes} B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KiB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MiB", mb)
    return String.format(Locale.US, "%.2f GiB", mb / 1024.0)
}
