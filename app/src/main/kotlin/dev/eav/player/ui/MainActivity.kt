package dev.eav.player.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.eav.player.crypto.DeviceKeyManager
import dev.eav.player.crypto.KeyStorageMode
import dev.eav.player.data.AppPreferences
import dev.eav.player.data.cache.MediaSaveManager
import dev.eav.player.data.cache.RoomMediaCacheStore
import dev.eav.player.data.db.EavDatabase
import dev.eav.player.net.ApiClient
import dev.eav.player.net.MediaItem
import dev.eav.player.update.EavUpdateScope
import dev.eav.player.ui.cover.ContentKeyMemoryCache
import dev.eav.player.ui.cover.createEavImageLoader
import top.ntutn.updater.UpdateVersion
import top.ntutn.updater.compose.UpdateController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 全应用唯一 Activity（Single-Activity + 纯 Jetpack Compose）。
 * 所有界面与页面导航（媒体库 / 离线缓存 / 设置 ↔ 播放器）均在 [EavPlayerApp] 内完成。
 */
class MainActivity : ComponentActivity() {

    private var pendingPlayPath by mutableStateOf<String?>(null)
    private var foreground by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pendingPlayPath = intent.getStringExtra(EXTRA_EAV_PATH)?.takeIf { it.isNotBlank() }

        setContent {
            EavPlayerTheme {
                EavUpdateScope(
                    activity = this@MainActivity,
                    foreground = foreground,
                ) { controller, version, autoCheck, onAutoCheckChange ->
                    EavPlayerApp(
                        pendingPlayPath = pendingPlayPath,
                        onConsumePendingPlayPath = { pendingPlayPath = null },
                        updateController = controller,
                        updateVersion = version,
                        autoCheckUpdates = autoCheck,
                        onAutoCheckUpdatesChange = onAutoCheckChange,
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        foreground = true
    }

    override fun onPause() {
        super.onPause()
        foreground = false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(EXTRA_EAV_PATH)
            ?.takeIf { it.isNotBlank() }
            ?.let { pendingPlayPath = it }
    }

    companion object {
        /** 支持 adb 直启播放：am start -n dev.eav.player/.ui.MainActivity --es eav_path <path> */
        const val EXTRA_EAV_PATH = "eav_path"
    }
}

sealed interface PlaybackSource {
    data class Local(val path: String) : PlaybackSource
    data class Cached(val mediaId: String) : PlaybackSource
    data class Remote(
        val serverUrl: String,
        val token: String,
        val media: MediaItem,
    ) : PlaybackSource
}

private enum class MainTab(val label: String) {
    LIBRARY("媒体库"),
    OFFLINE("离线缓存"),
    SETTINGS("设置"),
}

private sealed interface AppRoute {
    data object Home : AppRoute
    data class Player(val source: PlaybackSource) : AppRoute
}

@Composable
private fun EavPlayerTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
private fun EavPlayerApp(
    pendingPlayPath: String?,
    onConsumePendingPlayPath: () -> Unit,
    updateController: UpdateController?,
    updateVersion: UpdateVersion,
    autoCheckUpdates: Boolean,
    onAutoCheckUpdatesChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val appCtx = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()

    val prefs = remember(appCtx) { AppPreferences(appCtx) }
    val keyManager = remember(appCtx) { DeviceKeyManager(appCtx) }
    val keyCache = remember { ContentKeyMemoryCache() }

    var maxAutoCacheBytes by remember { mutableLongStateOf(prefs.maxAutoCacheBytes) }
    val cacheStore = remember(appCtx) {
        val db = EavDatabase.getInstance(appCtx)
        RoomMediaCacheStore(
            dao = db.cacheDao(),
            cacheRootDir = File(appCtx.cacheDir, "eav-cache"),
            savedRootDir = File(appCtx.filesDir, "eav-saved"),
            maxAutoCacheBytesProvider = { prefs.maxAutoCacheBytes },
        )
    }
    val saveManager = remember(cacheStore, keyManager) { MediaSaveManager(cacheStore, keyManager) }
    val imageLoader = remember(appCtx, cacheStore, keyManager, keyCache) {
        createEavImageLoader(appCtx, cacheStore, keyManager, keyCache)
    }
    DisposableEffect(imageLoader) {
        onDispose { imageLoader.shutdown() }
    }

    var route by remember { mutableStateOf<AppRoute>(AppRoute.Home) }
    var activeTab by rememberSaveable { mutableStateOf(MainTab.LIBRARY) }

    var serverUrl by rememberSaveable { mutableStateOf(prefs.serverUrl) }
    var token by remember { mutableStateOf<String?>(null) }
    var libraryItems by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var isRefreshing by remember { mutableStateOf(false) }
    var libraryError by remember { mutableStateOf<String?>(null) }
    var status by rememberSaveable { mutableStateOf("未登录（离线已保存视频可直接播放）") }
    val logs = remember {
        mutableStateListOf("就绪。服务器默认 ${prefs.serverUrl}")
    }

    var keyStorageMode by remember { mutableStateOf(KeyStorageMode.SOFTWARE_KEYSTORE_WRAPPED) }
    var pubKeyFingerprint by remember { mutableStateOf("加载中…") }
    LaunchedEffect(keyManager) {
        withContext(Dispatchers.IO) {
            runCatching {
                val mode = keyManager.storageMode()
                val fp = keyManager.publicKeyFingerprint()
                keyStorageMode = mode
                pubKeyFingerprint = fp
            }.getOrNull()
        }
    }

    val allCached by cacheStore.observeAllMedia().collectAsState(initial = emptyList())
    val cachedById = remember(allCached) { allCached.associateBy { it.mediaId } }
    val savedMedia by cacheStore.observeSavedMedia().collectAsState(initial = emptyList())
    val autoCachedMedia by cacheStore.observeAutoCachedMedia().collectAsState(initial = emptyList())
    val savedBytes by cacheStore.observeSavedBytes().collectAsState(initial = 0L)
    val autoCachedBytes by cacheStore.observeAutoCachedBytes().collectAsState(initial = 0L)
    val saveTasks by saveManager.tasks.collectAsState()

    LaunchedEffect(pendingPlayPath) {
        if (!pendingPlayPath.isNullOrBlank()) {
            route = AppRoute.Player(PlaybackSource.Local(pendingPlayPath))
            onConsumePendingPlayPath()
        }
    }

    fun refreshLibrary(activeToken: String) {
        scope.launch {
            isRefreshing = true
            libraryError = null
            val client = ApiClient(serverUrl.trim())
            try {
                val items = withContext(Dispatchers.IO) { client.library(activeToken) }
                libraryItems = items
                status = "已连接 · 媒体库 ${items.size} 项"
                logs += "刷新媒体库成功：${items.size} 项"
            } catch (e: Exception) {
                libraryError = "获取媒体库失败：${e.message ?: e}"
                logs += "刷新媒体库失败：$e"
            } finally {
                client.close()
                isRefreshing = false
            }
        }
    }

    fun loginAndSync(password: String) {
        scope.launch {
            val trimmedUrl = serverUrl.trim()
            prefs.serverUrl = trimmedUrl
            status = "登录并同步设备公钥中…"
            val client = ApiClient(trimmedUrl)
            try {
                val newToken = withContext(Dispatchers.IO) {
                    val t = client.login(password)
                    val pk = keyManager.ensurePublicKey()
                    client.putPublicKey(t, pk)
                    t
                }
                token = newToken
                status = "已登录，正在刷新媒体库…"
                logs += "登录成功并已自动同步设备公钥（${keyManager.storageMode().name}）"
                val items = withContext(Dispatchers.IO) { client.library(newToken) }
                libraryItems = items
                status = "已连接 · 媒体库 ${items.size} 项"
                activeTab = MainTab.LIBRARY
            } catch (e: Exception) {
                status = "登录失败：${e.message ?: e}"
                logs += "登录失败：$e"
            } finally {
                client.close()
            }
        }
    }

    when (val current = route) {
        AppRoute.Home -> {
            Scaffold(
                bottomBar = {
                    NavigationBar {
                        NavigationBarItem(
                            selected = activeTab == MainTab.LIBRARY,
                            onClick = { activeTab = MainTab.LIBRARY },
                            icon = { Icon(Icons.Filled.CloudQueue, contentDescription = null) },
                            label = { Text(MainTab.LIBRARY.label) },
                        )
                        NavigationBarItem(
                            selected = activeTab == MainTab.OFFLINE,
                            onClick = { activeTab = MainTab.OFFLINE },
                            icon = { Icon(Icons.Filled.Folder, contentDescription = null) },
                            label = { Text(MainTab.OFFLINE.label) },
                        )
                        NavigationBarItem(
                            selected = activeTab == MainTab.SETTINGS,
                            onClick = { activeTab = MainTab.SETTINGS },
                            icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                            label = { Text(MainTab.SETTINGS.label) },
                        )
                    }
                },
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = innerPadding.calculateBottomPadding()),
                ) {
                    when (activeTab) {
                        MainTab.LIBRARY -> LibraryScreen(
                            serverUrl = serverUrl,
                            token = token,
                            libraryItems = libraryItems,
                            cachedById = cachedById,
                            saveTasks = saveTasks,
                            imageLoader = imageLoader,
                            isRefreshing = isRefreshing,
                            errorMessage = libraryError,
                            onRefresh = { token?.let(::refreshLibrary) },
                            onPlayRemote = { item ->
                                val activeToken = token
                                if (activeToken != null) {
                                    route = AppRoute.Player(
                                        PlaybackSource.Remote(
                                            serverUrl = serverUrl.trim(),
                                            token = activeToken,
                                            media = item,
                                        ),
                                    )
                                }
                            },
                            onSaveMedia = { item ->
                                val activeToken = token
                                if (activeToken != null) {
                                    saveManager.saveMedia(serverUrl.trim(), activeToken, item)
                                    logs += "开始离线保存：${item.title}"
                                }
                            },
                            onCancelSave = { id -> saveManager.cancel(id) },
                            onOpenSettings = { activeTab = MainTab.SETTINGS },
                            onOpenOffline = { activeTab = MainTab.OFFLINE },
                        )

                        MainTab.OFFLINE -> OfflineScreen(
                            savedMedia = savedMedia,
                            autoCachedMedia = autoCachedMedia,
                            savedBytes = savedBytes,
                            autoCachedBytes = autoCachedBytes,
                            maxAutoCacheBytes = maxAutoCacheBytes,
                            imageLoader = imageLoader,
                            onPlayOffline = { mediaId ->
                                route = AppRoute.Player(PlaybackSource.Cached(mediaId))
                            },
                            onPromoteToSaved = { mediaId ->
                                scope.launch(Dispatchers.IO) {
                                    saveManager.promoteAutoCacheToSaved(mediaId)
                                }
                            },
                            onDeleteMedia = { mediaId ->
                                scope.launch(Dispatchers.IO) {
                                    saveManager.cancel(mediaId)
                                    cacheStore.deleteMediaCache(mediaId)
                                }
                            },
                            onClearAutoCache = {
                                scope.launch(Dispatchers.IO) {
                                    cacheStore.clearAutoCache()
                                }
                            },
                        )

                        MainTab.SETTINGS -> SettingsScreen(
                            serverUrl = serverUrl,
                            onServerUrlChange = {
                                serverUrl = it
                                prefs.serverUrl = it.trim()
                                token = null
                                libraryItems = emptyList()
                            },
                            token = token,
                            status = status,
                            keyStorageMode = keyStorageMode,
                            publicKeyFingerprint = pubKeyFingerprint,
                            maxAutoCacheBytes = maxAutoCacheBytes,
                            onMaxAutoCacheBytesChange = { limit ->
                                maxAutoCacheBytes = limit
                                prefs.maxAutoCacheBytes = limit
                                scope.launch(Dispatchers.IO) {
                                    cacheStore.evictAutoCacheIfNeeded()
                                }
                            },
                            logs = logs,
                            updateController = updateController,
                            updateVersion = updateVersion,
                            autoCheckUpdates = autoCheckUpdates,
                            onAutoCheckUpdatesChange = onAutoCheckUpdatesChange,
                            onLoginAndSync = ::loginAndSync,
                            onLogout = {
                                token = null
                                libraryItems = emptyList()
                                keyCache.clear()
                                status = "已退出登录"
                            },
                            onSyncPublicKey = {
                                val t = token ?: return@SettingsScreen
                                scope.launch {
                                    val client = ApiClient(serverUrl.trim())
                                    try {
                                        withContext(Dispatchers.IO) {
                                            client.putPublicKey(t, keyManager.ensurePublicKey())
                                        }
                                        status = "设备公钥已重新同步"
                                        logs += "手动同步公钥成功"
                                    } catch (e: Exception) {
                                        status = "同步公钥失败：${e.message ?: e}"
                                    } finally {
                                        client.close()
                                    }
                                }
                            },
                            onPlayLocal = { path ->
                                if (path.isNotBlank()) route = AppRoute.Player(PlaybackSource.Local(path))
                            },
                        )
                    }
                }
            }
        }

        is AppRoute.Player -> PlayerScreen(
            source = current.source,
            cacheStore = cacheStore,
            keyManager = keyManager,
            onBack = { route = AppRoute.Home },
        )
    }
}
