package dev.eav.player.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.compose.PlayerSurface
import androidx.media3.ui.compose.SURFACE_TYPE_SURFACE_VIEW
import dev.eav.core.hexToBytes
import dev.eav.player.crypto.DeviceKeyManager
import dev.eav.player.data.cache.ChunkCacheStore
import dev.eav.player.net.ApiClient
import dev.eav.player.player.EavDataSource
import dev.eav.player.player.EavExtractor
import dev.eav.player.player.FileChunkSource
import dev.eav.player.player.HttpChunkSource
import dev.eav.player.player.RemotePlaybackPreparer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * 统一 EAV 播放页（纯 Jetpack Compose + Media3 官方 [PlayerSurface]）：
 * - [PlaybackSource.Local]（M2）：读取本地 `.eav` + 同名 `.key` sidecar，走 [FileChunkSource]
 * - [PlaybackSource.Remote]（M3）：拉取 `header`/`key`（HPKE 解封）+ 走 [HttpChunkSource] HTTP Range 流式播放，
 *   并在后台异步将密文块写入本地缓存 + SQLite/Room 登记。
 */
@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    source: PlaybackSource,
    cacheStore: ChunkCacheStore,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)

    val context = LocalContext.current

    // 进入播放页自动切换横屏 + 隐藏系统栏 + 保持常亮，退出还原
    DisposableEffect(context) {
        val activity = context.findActivity()
        val window = activity?.window
        val prevOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val insetsController = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        insetsController?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsController?.hide(WindowInsetsCompat.Type.systemBars())

        onDispose {
            insetsController?.show(WindowInsetsCompat.Type.systemBars())
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity?.requestedOrientation = prevOrientation
        }
    }

    var sessionState by remember(source) { mutableStateOf<PlayerSessionState>(PlayerSessionState.Loading) }

    // 异步准备播放会话（本地或远程流式）
    LaunchedEffect(source) {
        sessionState = PlayerSessionState.Loading
        sessionState = when (source) {
            is PlaybackSource.Local -> {
                val loaded = withContext(Dispatchers.IO) { loadLocalEav(source.path) }
                val err = loaded.error
                if (err != null) {
                    PlayerSessionState.Error(err)
                } else {
                    val file = loaded.eavFile!!
                    val key = loaded.contentKey!!
                    PlayerSessionState.Ready(
                        title = file.name,
                        uri = Uri.fromFile(file),
                        dataSourceFactory = DataSource.Factory { EavDataSource(FileChunkSource(file), key) },
                        onRelease = {},
                    )
                }
            }

            is PlaybackSource.Remote -> {
                val apiClient = ApiClient(source.serverUrl)
                val keyManager = DeviceKeyManager(context.applicationContext)
                try {
                    val prepared = withContext(Dispatchers.IO) {
                        RemotePlaybackPreparer.prepare(
                            apiClient = apiClient,
                            token = source.token,
                            media = source.media,
                            keyManager = keyManager,
                            cacheStore = cacheStore,
                        )
                    }
                    val httpSource: HttpChunkSource = prepared.chunkSource
                    PlayerSessionState.Ready(
                        title = source.media.title,
                        uri = httpSource.uri,
                        dataSourceFactory = DataSource.Factory {
                            EavDataSource(httpSource, prepared.contentKey)
                        },
                        onRelease = {
                            httpSource.release()
                            apiClient.close()
                        },
                    )
                } catch (e: Exception) {
                    apiClient.close()
                    PlayerSessionState.Error("流式起播准备失败：${e.message ?: e}")
                }
            }
        }
    }

    // 退出或切换播放源时释放流式会话资源
    DisposableEffect(sessionState) {
        val ready = sessionState as? PlayerSessionState.Ready
        onDispose { ready?.onRelease?.invoke() }
    }

    val cacheStatusFlow = remember(source) {
        when (source) {
            is PlaybackSource.Remote -> cacheStore.observeMedia(source.media.id)
            is PlaybackSource.Local -> flowOf(null)
        }
    }
    val cachedMedia by cacheStatusFlow.collectAsState(initial = null)
    val badgeText = remember(source, cachedMedia) {
        when (source) {
            is PlaybackSource.Local -> "本地"
            is PlaybackSource.Remote -> {
                val c = cachedMedia
                when {
                    c == null || c.chunkCount <= 0 -> "流式"
                    c.isFullyCached -> "已缓存 ${c.chunkCount}/${c.chunkCount}"
                    else -> "流式 · 缓存 ${c.cachedChunks}/${c.chunkCount}"
                }
            }
        }
    }

    when (val state = sessionState) {
        PlayerSessionState.Loading -> PlayerLoadingScreen(
            message = if (source is PlaybackSource.Remote) "正在获取密钥并校验容器头…" else "正在加载本地文件…",
            onBack = onBack,
        )

        is PlayerSessionState.Error -> PlayerErrorScreen(
            message = state.message,
            onBack = onBack,
        )

        is PlayerSessionState.Ready -> ActivePlayerView(
            title = state.title,
            badgeText = badgeText,
            uri = state.uri,
            dataSourceFactory = state.dataSourceFactory,
            onBack = onBack,
        )
    }
}

private sealed interface PlayerSessionState {
    data object Loading : PlayerSessionState
    data class Error(val message: String) : PlayerSessionState
    class Ready(
        val title: String,
        val uri: Uri,
        val dataSourceFactory: DataSource.Factory,
        val onRelease: () -> Unit,
    ) : PlayerSessionState
}

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ActivePlayerView(
    title: String,
    badgeText: String,
    uri: Uri,
    dataSourceFactory: DataSource.Factory,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val player = remember(uri, dataSourceFactory) {
        // 适配高码率 EAV 分块流式：10~20s 缓冲窗口（约 2~4 个 GOP 块），兼顾起播/Seek 速度与内存占用
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 10_000,
                /* maxBufferMs = */ 20_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000,
            )
            .build()
        ExoPlayer.Builder(context.applicationContext)
            .setLoadControl(loadControl)
            .build()
            .apply {
                val mediaSource = ProgressiveMediaSource.Factory(
                    dataSourceFactory,
                    EavExtractor.FACTORY,
                ).createMediaSource(MediaItem.fromUri(uri))
                setMediaSource(mediaSource)
                prepare()
                playWhenReady = true
            }
    }

    var isPlaying by remember(player) { mutableStateOf(true) }
    var playbackState by remember(player) { mutableIntStateOf(Player.STATE_BUFFERING) }
    var durationMs by remember(player) { mutableLongStateOf(0L) }
    var positionMs by remember(player) { mutableLongStateOf(0L) }
    var videoAspectRatio by remember(player) { mutableFloatStateOf(16f / 9f) }
    var playbackError by remember(player) { mutableStateOf<String?>(null) }

    var controlsVisible by remember { mutableStateOf(true) }
    var controlsTick by remember { mutableIntStateOf(0) }
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubPositionMs by remember { mutableLongStateOf(0L) }

    // 监听 ExoPlayer 状态并在离开页面时释放
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(state: Int) {
                playbackState = state
                if (player.duration > 0L) durationMs = player.duration
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoAspectRatio =
                        (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                playbackError = error.localizedMessage ?: error.errorCodeName
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    // 切后台时自动暂停
    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                player.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 定时同步进度与总时长
    LaunchedEffect(player) {
        while (true) {
            if (!isScrubbing) {
                positionMs = player.currentPosition.coerceAtLeast(0L)
            }
            if (player.duration > 0L) {
                durationMs = player.duration
            }
            delay(250L)
        }
    }

    // 播放中自动隐藏控制栏
    LaunchedEffect(controlsVisible, isPlaying, isScrubbing, controlsTick) {
        if (controlsVisible && isPlaying && !isScrubbing) {
            delay(4000L)
            controlsVisible = false
        }
    }

    val shownPosMs = if (isScrubbing) scrubPositionMs else positionMs

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                controlsVisible = !controlsVisible
                if (controlsVisible) controlsTick++
            },
        contentAlignment = Alignment.Center,
    ) {
        // Media3 官方 Compose 视频渲染表面
        PlayerSurface(
            player = player,
            surfaceType = SURFACE_TYPE_SURFACE_VIEW,
            modifier = Modifier.aspectRatio(videoAspectRatio.coerceIn(0.25f, 4f)),
        )

        // 缓冲指示
        if (playbackState == Player.STATE_BUFFERING && playbackError == null) {
            CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier.size(48.dp),
            )
        }

        // 播放错误提示
        playbackError?.let { err ->
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.78f), MaterialTheme.shapes.medium)
                    .padding(20.dp),
            ) {
                Text("播放失败：$err", color = Color.White)
                Spacer(Modifier.height(12.dp))
                Button(onClick = onBack) { Text("返回") }
            }
        }

        // Compose 播放控制覆盖层
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // 顶部栏：返回 + 标题 + 流式/缓存状态标签
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent),
                            ),
                        )
                        .safeDrawingPadding()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                            tint = Color.White,
                        )
                    }
                    Text(
                        text = title,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        color = Color.White.copy(alpha = 0.18f),
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            text = badgeText,
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }

                // 中央控制：快退 10s / 播放暂停 / 快进 10s
                Row(
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.align(Alignment.Center),
                ) {
                    IconButton(
                        onClick = {
                            val target = (player.currentPosition - 10_000L).coerceAtLeast(0L)
                            player.seekTo(target)
                            positionMs = target
                            controlsTick++
                        },
                        modifier = Modifier
                            .size(52.dp)
                            .background(Color.Black.copy(alpha = 0.45f), CircleShape),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Replay10,
                            contentDescription = "快退 10 秒",
                            tint = Color.White,
                            modifier = Modifier.size(30.dp),
                        )
                    }

                    IconButton(
                        onClick = {
                            if (player.isPlaying) {
                                player.pause()
                            } else {
                                if (player.playbackState == Player.STATE_ENDED) {
                                    player.seekTo(0L)
                                }
                                player.play()
                            }
                            controlsTick++
                        },
                        modifier = Modifier
                            .size(64.dp)
                            .background(Color.Black.copy(alpha = 0.55f), CircleShape),
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (isPlaying) "暂停" else "播放",
                            tint = Color.White,
                            modifier = Modifier.size(38.dp),
                        )
                    }

                    IconButton(
                        onClick = {
                            val maxDur = durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
                            val target = (player.currentPosition + 10_000L).coerceAtMost(maxDur)
                            player.seekTo(target)
                            positionMs = target
                            controlsTick++
                        },
                        modifier = Modifier
                            .size(52.dp)
                            .background(Color.Black.copy(alpha = 0.45f), CircleShape),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Forward10,
                            contentDescription = "快进 10 秒",
                            tint = Color.White,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }

                // 底部进度条与时间
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f)),
                            ),
                        )
                        .safeDrawingPadding()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    val safeDuration = durationMs.coerceAtLeast(1L)
                    val sliderState = remember { SliderState() }
                    LaunchedEffect(shownPosMs, safeDuration, isScrubbing) {
                        if (!isScrubbing) {
                            sliderState.value = shownPosMs.coerceIn(0L, safeDuration).toFloat() / safeDuration.toFloat()
                        }
                    }
                    Slider(
                        state = sliderState,
                        onValueChange = { fraction ->
                            isScrubbing = true
                            sliderState.value = fraction
                            scrubPositionMs = (fraction * safeDuration).toLong()
                        },
                        onValueChangeFinished = {
                            val target = scrubPositionMs.coerceIn(0L, safeDuration)
                            player.seekTo(target)
                            positionMs = target
                            isScrubbing = false
                            controlsTick++
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = Color.White,
                            inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = formatDuration(shownPosMs),
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                        )
                        Text(
                            text = formatDuration(durationMs),
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerLoadingScreen(message: String, onBack: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .safeDrawingPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CircularProgressIndicator(color = Color.White)
            Text(text = message, color = Color.White, style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onBack) { Text("取消") }
        }
    }
}

@Composable
private fun PlayerErrorScreen(message: String, onBack: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.error,
            )
            Button(onClick = onBack) {
                Text("返回控制台")
            }
        }
    }
}

private data class LocalEavLoad(
    val eavFile: File? = null,
    val contentKey: ByteArray? = null,
    val error: String? = null,
)

private fun loadLocalEav(path: String): LocalEavLoad {
    val eavFile = File(path)
    if (!eavFile.exists()) return LocalEavLoad(error = "缺少文件: $path")
    val keyFile = File("$path.key")
    if (!keyFile.exists()) return LocalEavLoad(error = "缺少 key 文件: $path.key")
    val contentKey = try {
        keyFile.readText().trim().hexToBytes()
    } catch (e: Exception) {
        return LocalEavLoad(error = "key 文件解析失败: ${e.message}")
    }
    if (contentKey.size != 32) return LocalEavLoad(error = "key 必须是 32 字节 hex")
    return LocalEavLoad(eavFile = eavFile, contentKey = contentKey)
}

private fun formatDuration(ms: Long): String {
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

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
