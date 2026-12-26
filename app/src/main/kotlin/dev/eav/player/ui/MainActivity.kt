package dev.eav.player.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.eav.player.data.cache.RoomMediaCacheStore
import dev.eav.player.data.db.EavDatabase
import dev.eav.player.net.MediaItem
import java.io.File

/**
 * 全应用唯一 Activity（Single-Activity + 纯 Jetpack Compose）。
 * 所有界面与页面导航（开发控制台 ↔ 播放器）均在 [EavPlayerApp] 内完成。
 */
class MainActivity : ComponentActivity() {

    private var pendingPlayPath by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pendingPlayPath = intent.getStringExtra(EXTRA_EAV_PATH)?.takeIf { it.isNotBlank() }

        setContent {
            EavPlayerTheme {
                EavPlayerApp(
                    pendingPlayPath = pendingPlayPath,
                    onConsumePendingPlayPath = { pendingPlayPath = null },
                )
            }
        }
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
    data class Remote(
        val serverUrl: String,
        val token: String,
        val media: MediaItem,
    ) : PlaybackSource
}

private sealed interface AppRoute {
    data object Console : AppRoute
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
) {
    val context = LocalContext.current
    val cacheStore = remember(context) {
        val appCtx = context.applicationContext
        val db = EavDatabase.getInstance(appCtx)
        RoomMediaCacheStore(
            dao = db.cacheDao(),
            cacheRootDir = File(appCtx.cacheDir, "eav-cache"),
        )
    }

    var route by remember { mutableStateOf<AppRoute>(AppRoute.Console) }

    // 提升控制台登录态与媒体列表，确保进入播放页返回后不丢失会话状态
    var serverUrl by rememberSaveable { mutableStateOf("https://eavplayer.ntutn.top/") }
    var token by remember { mutableStateOf<String?>(null) }
    var libraryItems by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var status by rememberSaveable { mutableStateOf("就绪") }
    val logs = remember {
        mutableStateListOf(
            "就绪。默认走公网映射 https://eavplayer.ntutn.top/，局域网可用 http://192.168.5.42:39571",
        )
    }

    LaunchedEffect(pendingPlayPath) {
        if (!pendingPlayPath.isNullOrBlank()) {
            route = AppRoute.Player(PlaybackSource.Local(pendingPlayPath))
            onConsumePendingPlayPath()
        }
    }

    when (val current = route) {
        AppRoute.Console -> ConsoleScreen(
            serverUrl = serverUrl,
            onServerUrlChange = {
                serverUrl = it
                token = null
                libraryItems = emptyList()
            },
            token = token,
            onTokenChange = { token = it },
            libraryItems = libraryItems,
            onLibraryItemsChange = { libraryItems = it },
            status = status,
            onStatusChange = { status = it },
            logs = logs,
            onAppendLog = { logs += it },
            cacheStore = cacheStore,
            onPlayLocal = { path ->
                if (path.isNotBlank()) route = AppRoute.Player(PlaybackSource.Local(path))
            },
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
        )

        is AppRoute.Player -> PlayerScreen(
            source = current.source,
            cacheStore = cacheStore,
            onBack = { route = AppRoute.Console },
        )
    }
}
