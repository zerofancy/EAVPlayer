package dev.eav.player.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Brightness6
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import dev.eav.core.format.EavPreviewPack
import dev.eav.core.hexToBytes
import dev.eav.player.crypto.DeviceKeyManager
import dev.eav.player.data.cache.ChunkCacheStore
import dev.eav.player.net.ApiClient
import dev.eav.player.player.EavDataSource
import dev.eav.player.player.EavExtractor
import dev.eav.player.player.FileChunkSource
import dev.eav.player.player.PreviewPackLoader
import dev.eav.player.player.RemotePlaybackPreparer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private enum class AspectMode(val label: String) {
    FIT("适应"),
    FILL("裁剪"),
    RATIO_16_9("16:9"),
    STRETCH("拉伸"),
}

private val PLAYBACK_SPEEDS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

private sealed interface GestureHudState {
    data object None : GestureHudState
    data class Brightness(val percent: Int) : GestureHudState
    data class Volume(val percent: Int) : GestureHudState
    data class Seek(val targetMs: Long, val deltaMs: Long) : GestureHudState
    data class Notice(val text: String) : GestureHudState
}

/**
 * 统一 EAV 播放页（纯 Jetpack Compose + Media3 官方 [PlayerSurface]）：
 * - [PlaybackSource.Local]（M2）：本地 `.eav` + `.key` sidecar，走 [FileChunkSource]
 * - [PlaybackSource.Cached]（M4）：飞行模式/离线直连 [FileChunkSource]（零网络）
 * - [PlaybackSource.Remote]（M3/M4）：优先本地完整缓存直连 [FileChunkSource]，否则走 [HttpChunkSource]
 * - M4 交互增强：左右滑进度 + 加密预览图浮层（拖动零网络请求）、左亮度/右音量手势、双击快进退/暂停、倍速与画面比例切换。
 */
@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    source: PlaybackSource,
    cacheStore: ChunkCacheStore,
    keyManager: DeviceKeyManager,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)

    val context = LocalContext.current

    // 进入播放页自动横屏 + 隐藏系统栏 + 常亮，退出还原系统亮度与屏幕方向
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
            window?.let { w ->
                val attrs = w.attributes
                attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                w.attributes = attrs
            }
            insetsController?.show(WindowInsetsCompat.Type.systemBars())
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity?.requestedOrientation = prevOrientation
        }
    }

    var sessionState by remember(source) { mutableStateOf<PlayerSessionState>(PlayerSessionState.Loading) }
    var previewPack by remember(source) { mutableStateOf<EavPreviewPack?>(null) }

    // 异步准备播放会话
    LaunchedEffect(source) {
        sessionState = PlayerSessionState.Loading
        previewPack = null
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
                        isOffline = true,
                        isSaved = false,
                        mediaId = null,
                        contentKey = key,
                        fileUuid = null,
                        serverUrl = null,
                        token = null,
                        dataSourceFactory = DataSource.Factory { EavDataSource(FileChunkSource(file), key) },
                        onRelease = {},
                    )
                }
            }

            is PlaybackSource.Cached -> {
                try {
                    val prepared = withContext(Dispatchers.IO) {
                        RemotePlaybackPreparer.prepareOffline(
                            mediaId = source.mediaId,
                            keyManager = keyManager,
                            cacheStore = cacheStore,
                        )
                    }
                    PlayerSessionState.Ready(
                        title = prepared.title,
                        uri = prepared.chunkSource.uri,
                        isOffline = true,
                        isSaved = prepared.isSaved,
                        mediaId = prepared.mediaId,
                        contentKey = prepared.contentKey,
                        fileUuid = prepared.header.fileUuid,
                        serverUrl = null,
                        token = null,
                        dataSourceFactory = DataSource.Factory {
                            EavDataSource(prepared.chunkSource, prepared.contentKey)
                        },
                        onRelease = prepared.onRelease,
                    )
                } catch (e: Exception) {
                    PlayerSessionState.Error("离线起播失败：${e.message ?: e}")
                }
            }

            is PlaybackSource.Remote -> {
                val apiClient = ApiClient(source.serverUrl)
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
                    PlayerSessionState.Ready(
                        title = prepared.title,
                        uri = prepared.chunkSource.uri,
                        isOffline = prepared.isOffline,
                        isSaved = prepared.isSaved,
                        mediaId = prepared.mediaId,
                        contentKey = prepared.contentKey,
                        fileUuid = prepared.header.fileUuid,
                        serverUrl = source.serverUrl,
                        token = source.token,
                        dataSourceFactory = DataSource.Factory {
                            EavDataSource(prepared.chunkSource, prepared.contentKey)
                        },
                        onRelease = {
                            prepared.onRelease()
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

    // 播放就绪后后台异步加载一次加密进度预览图包（零阻塞起播；拖动时零网络请求）
    LaunchedEffect(sessionState) {
        val ready = sessionState as? PlayerSessionState.Ready ?: return@LaunchedEffect
        val mediaId = ready.mediaId ?: return@LaunchedEffect
        val uuid = ready.fileUuid ?: return@LaunchedEffect
        val loadedPack = withContext(Dispatchers.IO) {
            val client = ready.serverUrl?.let { ApiClient(it) }
            try {
                PreviewPackLoader.load(
                    mediaId = mediaId,
                    contentKey = ready.contentKey,
                    fileUuid = uuid,
                    cacheStore = cacheStore,
                    apiClient = client,
                    token = ready.token,
                )
            } finally {
                client?.close()
            }
        }
        previewPack = loadedPack
    }

    DisposableEffect(sessionState) {
        val ready = sessionState as? PlayerSessionState.Ready
        onDispose { ready?.onRelease?.invoke() }
    }

    val observedMediaId = when (source) {
        is PlaybackSource.Remote -> source.media.id
        is PlaybackSource.Cached -> source.mediaId
        is PlaybackSource.Local -> null
    }
    val cacheStatusFlow = remember(observedMediaId) {
        observedMediaId?.let { cacheStore.observeMedia(it) } ?: flowOf(null)
    }
    val cachedMedia by cacheStatusFlow.collectAsState(initial = null)
    val badgeText = remember(source, sessionState, cachedMedia) {
        val ready = sessionState as? PlayerSessionState.Ready
        when (source) {
            is PlaybackSource.Local -> "本地文件"
            is PlaybackSource.Cached -> if (ready?.isSaved == true) "已保存 · 离线" else "完整缓存 · 离线"
            is PlaybackSource.Remote -> {
                if (ready?.isOffline == true) {
                    if (ready.isSaved) "已保存 · 本地直连" else "完整缓存 · 本地直连"
                } else {
                    val c = cachedMedia
                    when {
                        c == null || c.chunkCount <= 0 -> "流式"
                        c.isFullyCached -> "已缓存 ${c.chunkCount}/${c.chunkCount}"
                        else -> "流式 · 缓存 ${c.cachedChunks}/${c.chunkCount}"
                    }
                }
            }
        }
    }

    when (val state = sessionState) {
        PlayerSessionState.Loading -> PlayerLoadingScreen(
            message = when (source) {
                is PlaybackSource.Remote -> "正在获取密钥并校验容器头…"
                is PlaybackSource.Cached -> "正在本地解封密钥并校验容器头…"
                is PlaybackSource.Local -> "正在加载本地文件…"
            },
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
            previewPack = previewPack,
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
        val isOffline: Boolean,
        val isSaved: Boolean,
        val mediaId: String?,
        val contentKey: ByteArray,
        val fileUuid: ByteArray?,
        val serverUrl: String?,
        val token: String?,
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
    previewPack: EavPreviewPack?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    val player = remember(uri, dataSourceFactory) {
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

    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }
    var speedMenuExpanded by remember { mutableStateOf(false) }
    var aspectMode by remember { mutableStateOf(AspectMode.FIT) }

    var controlsVisible by remember { mutableStateOf(true) }
    var controlsTick by remember { mutableIntStateOf(0) }
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubPositionMs by remember { mutableLongStateOf(0L) }

    var hudState by remember { mutableStateOf<GestureHudState>(GestureHudState.None) }
    var hudClearTick by remember { mutableIntStateOf(0) }

    // 进度拖动预览帧解码缓存（同一帧下标只解码一次）
    var lastPreviewIndex by remember(previewPack) { mutableIntStateOf(-1) }
    var previewBitmap by remember(previewPack) { mutableStateOf<ImageBitmap?>(null) }

    val previewTargetMs: Long? = when {
        isScrubbing -> scrubPositionMs
        hudState is GestureHudState.Seek -> (hudState as GestureHudState.Seek).targetMs
        else -> null
    }

    LaunchedEffect(previewTargetMs, previewPack) {
        val targetMs = previewTargetMs
        val pack = previewPack
        if (targetMs == null || pack == null || pack.frames.isEmpty()) {
            return@LaunchedEffect
        }
        val idx = pack.findNearestIndex(targetMs * 1000L)
        if (idx >= 0 && idx != lastPreviewIndex) {
            val bmp = withContext(Dispatchers.Default) {
                val jpeg = pack.frameBytes(idx)
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.asImageBitmap()
            }
            if (bmp != null) {
                lastPreviewIndex = idx
                previewBitmap = bmp
            }
        }
    }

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

    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                player.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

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

    LaunchedEffect(controlsVisible, isPlaying, isScrubbing, speedMenuExpanded, controlsTick) {
        if (controlsVisible && isPlaying && !isScrubbing && !speedMenuExpanded) {
            delay(4000L)
            controlsVisible = false
        }
    }

    LaunchedEffect(hudClearTick) {
        if (hudClearTick > 0) {
            delay(900L)
            hudState = GestureHudState.None
        }
    }

    val shownPosMs = if (isScrubbing) scrubPositionMs else positionMs
    val edgeGuardPx = with(LocalDensity.current) { 24.dp.toPx() }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clipToBounds()
            // 单击显示/隐藏控制栏；双击左/中/右分别快退10s / 播放暂停 / 快进10s
            .pointerInput(player, durationMs) {
                detectTapGestures(
                    onTap = {
                        controlsVisible = !controlsVisible
                        if (controlsVisible) controlsTick++
                    },
                    onDoubleTap = { offset ->
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        when {
                            offset.x < w / 3f -> {
                                val target = (player.currentPosition - 10_000L).coerceAtLeast(0L)
                                player.seekTo(target)
                                positionMs = target
                                hudState = GestureHudState.Notice("快退 10 秒")
                                hudClearTick++
                            }
                            offset.x > w * 2f / 3f -> {
                                val maxDur = durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
                                val target = (player.currentPosition + 10_000L).coerceAtMost(maxDur)
                                player.seekTo(target)
                                positionMs = target
                                hudState = GestureHudState.Notice("快进 10 秒")
                                hudClearTick++
                            }
                            else -> {
                                if (player.isPlaying) {
                                    player.pause()
                                    hudState = GestureHudState.Notice("已暂停")
                                } else {
                                    if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
                                    player.play()
                                    hudState = GestureHudState.Notice("继续播放")
                                }
                                hudClearTick++
                            }
                        }
                    },
                )
            }
            // 水平滑动快进/快退（松手再 seekTo，拖动期间实时展示加密预览图）
            .pointerInput(player, durationMs) {
                var dragActive = false
                var startPosMs = 0L
                var accumDx = 0f
                detectHorizontalDragGestures(
                    onDragStart = { startOffset ->
                        val w = size.width.toFloat()
                        val h = size.height.toFloat()
                        dragActive = durationMs > 0L &&
                            startOffset.x > edgeGuardPx && startOffset.x < w - edgeGuardPx &&
                            startOffset.y > edgeGuardPx && startOffset.y < h - edgeGuardPx
                        if (dragActive) {
                            startPosMs = player.currentPosition.coerceAtLeast(0L)
                            accumDx = 0f
                            hudState = GestureHudState.Seek(startPosMs, 0L)
                        }
                    },
                    onHorizontalDrag = { _, dragAmount ->
                        if (!dragActive) return@detectHorizontalDragGestures
                        accumDx += dragAmount
                        val widthPx = size.width.toFloat().coerceAtLeast(1f)
                        val deltaMs = ((accumDx / widthPx) * 90_000f).toLong()
                        val targetMs = (startPosMs + deltaMs).coerceIn(0L, durationMs)
                        hudState = GestureHudState.Seek(targetMs, targetMs - startPosMs)
                    },
                    onDragEnd = {
                        if (dragActive) {
                            val finalSeek = hudState as? GestureHudState.Seek
                            if (finalSeek != null) {
                                player.seekTo(finalSeek.targetMs)
                                positionMs = finalSeek.targetMs
                            }
                            hudState = GestureHudState.None
                        }
                        dragActive = false
                    },
                    onDragCancel = {
                        dragActive = false
                        hudState = GestureHudState.None
                    },
                )
            }
            // 左侧竖滑调节窗口亮度，右侧竖滑调节媒体音量
            .pointerInput(context) {
                var dragMode = 0 // 0=none, 1=brightness, 2=volume
                var brightnessVal = 0.5f
                var volumeFloat = 0f
                var maxVol = 15
                detectVerticalDragGestures(
                    onDragStart = { startOffset ->
                        val w = size.width.toFloat()
                        val h = size.height.toFloat()
                        if (startOffset.x <= edgeGuardPx || startOffset.x >= w - edgeGuardPx ||
                            startOffset.y <= edgeGuardPx || startOffset.y >= h - edgeGuardPx
                        ) {
                            dragMode = 0
                            return@detectVerticalDragGestures
                        }
                        if (startOffset.x < w / 2f) {
                            dragMode = 1
                            val cur = context.findActivity()?.window?.attributes?.screenBrightness ?: -1f
                            brightnessVal = if (cur in 0.01f..1f) cur else 0.5f
                            hudState = GestureHudState.Brightness((brightnessVal * 100f).roundToInt())
                        } else {
                            dragMode = 2
                            maxVol = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
                            volumeFloat = (audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0).toFloat()
                            hudState = GestureHudState.Volume(((volumeFloat / maxVol) * 100f).roundToInt())
                        }
                    },
                    onVerticalDrag = { _, dragAmount ->
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        val deltaRatio = -dragAmount / (h * 0.7f)
                        when (dragMode) {
                            1 -> {
                                brightnessVal = (brightnessVal + deltaRatio).coerceIn(0.01f, 1.0f)
                                context.findActivity()?.window?.let { w ->
                                    val attrs = w.attributes
                                    attrs.screenBrightness = brightnessVal
                                    w.attributes = attrs
                                }
                                hudState = GestureHudState.Brightness((brightnessVal * 100f).roundToInt())
                            }
                            2 -> {
                                volumeFloat = (volumeFloat + deltaRatio * maxVol).coerceIn(0f, maxVol.toFloat())
                                val targetVol = volumeFloat.roundToInt()
                                audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                                hudState = GestureHudState.Volume(((volumeFloat / maxVol) * 100f).roundToInt())
                            }
                        }
                    },
                    onDragEnd = {
                        if (dragMode != 0) hudClearTick++
                        dragMode = 0
                    },
                    onDragCancel = {
                        dragMode = 0
                        hudState = GestureHudState.None
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        val safeVideoRatio = videoAspectRatio.coerceIn(0.25f, 4f)
        val surfaceModifier = when (aspectMode) {
            AspectMode.FIT -> Modifier.aspectRatio(safeVideoRatio)
            AspectMode.RATIO_16_9 -> Modifier.aspectRatio(16f / 9f)
            AspectMode.STRETCH -> Modifier.fillMaxSize()
            AspectMode.FILL -> {
                val containerRatio = if (maxHeight.value > 0f) maxWidth.value / maxHeight.value else safeVideoRatio
                if (safeVideoRatio > containerRatio) {
                    Modifier.requiredSize(width = maxHeight * safeVideoRatio, height = maxHeight)
                } else {
                    Modifier.requiredSize(width = maxWidth, height = maxWidth / safeVideoRatio)
                }
            }
        }

        // Media3 官方 Compose 视频渲染表面
        PlayerSurface(
            player = player,
            surfaceType = SURFACE_TYPE_SURFACE_VIEW,
            modifier = surfaceModifier,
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

        // 拖动进度预览图浮层（Slider 拖动 或 水平滑动手势共用，拖动零网络请求）
        if (previewTargetMs != null) {
            val deltaMs = (hudState as? GestureHudState.Seek)?.deltaMs
            SeekPreviewOverlay(
                targetMs = previewTargetMs,
                durationMs = durationMs,
                deltaMs = deltaMs,
                previewBitmap = previewBitmap,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(bottom = if (isScrubbing) 84.dp else 0.dp),
            )
        } else {
            // 亮度 / 音量 / 双击提示 HUD
            when (val hud = hudState) {
                is GestureHudState.Brightness -> MeterHud(
                    icon = Icons.Filled.Brightness6,
                    label = "亮度 ${hud.percent}%",
                    progress = hud.percent / 100f,
                    modifier = Modifier.align(Alignment.Center),
                )
                is GestureHudState.Volume -> MeterHud(
                    icon = Icons.AutoMirrored.Filled.VolumeUp,
                    label = "音量 ${hud.percent}%",
                    progress = hud.percent / 100f,
                    modifier = Modifier.align(Alignment.Center),
                )
                is GestureHudState.Notice -> Surface(
                    color = Color.Black.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.align(Alignment.Center),
                ) {
                    Text(
                        text = hud.text,
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
                else -> Unit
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
                // 顶部栏：返回 + 标题 + 来源/缓存状态标签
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

                // 中央控制：快退 10s / 播放暂停 / 快进 10s（拖动预览时隐藏以免遮挡预览图）
                if (previewTargetMs == null) {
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
                }

                // 底部进度条 + 时间 + 倍速 + 画面比例
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f)),
                            ),
                        )
                        .safeDrawingPadding()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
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
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "${formatDuration(shownPosMs)} / ${formatDuration(durationMs)}",
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            // 倍速选择
                            Box {
                                TextButton(onClick = {
                                    speedMenuExpanded = true
                                    controlsTick++
                                }) {
                                    Icon(
                                        imageVector = Icons.Filled.Speed,
                                        contentDescription = "倍速",
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = "${playbackSpeed}x",
                                        color = Color.White,
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                                DropdownMenu(
                                    expanded = speedMenuExpanded,
                                    onDismissRequest = { speedMenuExpanded = false },
                                ) {
                                    PLAYBACK_SPEEDS.forEach { spd ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = "${spd}x" + if (spd == playbackSpeed) " ✓" else "",
                                                )
                                            },
                                            onClick = {
                                                playbackSpeed = spd
                                                player.setPlaybackSpeed(spd)
                                                speedMenuExpanded = false
                                                controlsTick++
                                            },
                                        )
                                    }
                                }
                            }

                            // 画面比例切换
                            TextButton(
                                onClick = {
                                    val modes = AspectMode.entries
                                    aspectMode = modes[(aspectMode.ordinal + 1) % modes.size]
                                    hudState = GestureHudState.Notice("画面比例：${aspectMode.label}")
                                    hudClearTick++
                                    controlsTick++
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.AspectRatio,
                                    contentDescription = "画面比例",
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = aspectMode.label,
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SeekPreviewOverlay(
    targetMs: Long,
    durationMs: Long,
    deltaMs: Long?,
    previewBitmap: ImageBitmap?,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color.Black.copy(alpha = 0.82f),
        shape = RoundedCornerShape(10.dp),
        modifier = modifier,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (previewBitmap != null) {
                Image(
                    bitmap = previewBitmap,
                    contentDescription = "进度预览",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .width(176.dp)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(6.dp)),
                )
            }
            val deltaText = deltaMs?.let { d ->
                val sec = d / 1000L
                if (sec >= 0L) " (+${sec}s)" else " (${sec}s)"
            }.orEmpty()
            Text(
                text = "${formatDuration(targetMs)} / ${formatDuration(durationMs)}$deltaText",
                color = Color.White,
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
            )
        }
    }
}

@Composable
private fun MeterHud(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    progress: Float,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color.Black.copy(alpha = 0.74f),
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.width(168.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = Color.White)
            Text(text = label, color = Color.White, style = MaterialTheme.typography.labelMedium)
            LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                color = Color.White,
                trackColor = Color.White.copy(alpha = 0.3f),
                modifier = Modifier.fillMaxWidth(),
            )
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
                Text("返回")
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
