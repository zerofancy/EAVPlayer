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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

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

private sealed interface AppRoute {
    data object Console : AppRoute
    data class Player(val path: String) : AppRoute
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
    var route by remember { mutableStateOf<AppRoute>(AppRoute.Console) }

    LaunchedEffect(pendingPlayPath) {
        if (!pendingPlayPath.isNullOrBlank()) {
            route = AppRoute.Player(pendingPlayPath)
            onConsumePendingPlayPath()
        }
    }

    when (val current = route) {
        AppRoute.Console -> ConsoleScreen(
            onPlayLocal = { path ->
                if (path.isNotBlank()) route = AppRoute.Player(path)
            },
        )

        is AppRoute.Player -> PlayerScreen(
            path = current.path,
            onBack = { route = AppRoute.Console },
        )
    }
}
