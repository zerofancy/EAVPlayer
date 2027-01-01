package dev.eav.player.update

import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.eav.player.data.AppPreferences
import top.ntutn.updater.UpdateVersion
import top.ntutn.updater.UpdaterConfig
import top.ntutn.updater.compose.AndroidUpdateHost
import top.ntutn.updater.compose.CheckTrigger
import top.ntutn.updater.compose.UpdateController
import top.ntutn.updater.compose.rememberUpdateController
import top.ntutn.updater.createAndroidBrowserOpener
import top.ntutn.updater.createAndroidUpdateDownloader
import top.ntutn.updater.createUpdateChecker

/**
 * 应用更新作用域：创建稳定的更新检查器 / 下载器，并把 [AndroidUpdateHost] 挂在应用根部。
 *
 * - 目标架构不支持（32 位进程）时 controller 为 null，仅展示不支持提示；
 * - 启动时按偏好执行一次静默检查（只有发现新版本才弹窗）；
 * - 更新提示 / 下载进度 / 安装状态与系统权限引导均由 SDK 的 Material 3 宿主提供。
 */
@Composable
fun EavUpdateScope(
    activity: Activity,
    foreground: Boolean,
    content: @Composable (
        controller: UpdateController?,
        version: UpdateVersion,
        autoCheck: Boolean,
        onAutoCheckChange: (Boolean) -> Unit,
    ) -> Unit,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val prefs = remember(appContext) { AppPreferences(appContext) }
    var autoCheck by remember(appContext) { mutableStateOf(prefs.autoCheckUpdates) }
    val version = remember(appContext) { AppUpdate.installedVersion(appContext) }
    val target = remember { AppUpdate.supportedTarget() }
    val changeAutoCheck: (Boolean) -> Unit = { enabled ->
        autoCheck = enabled
        prefs.autoCheckUpdates = enabled
    }

    if (target == null) {
        content(null, version, autoCheck, changeAutoCheck)
        return
    }

    val checker = remember(target, version) {
        createUpdateChecker(
            UpdaterConfig(
                baseUrl = AppUpdate.BASE_URL,
                software = AppUpdate.SOFTWARE,
                currentVersion = version,
                target = target,
                packageType = AppUpdate.PACKAGE_TYPE,
            ),
        )
    }
    val downloader = remember(appContext) { createAndroidUpdateDownloader(appContext) }
    val browserOpener = remember(appContext) { createAndroidBrowserOpener(appContext) }
    DisposableEffect(checker, downloader) {
        onDispose {
            checker.close()
            downloader.close()
        }
    }
    val controller = rememberUpdateController(checker, browserOpener, downloader)
    AndroidUpdateHost(controller = controller, activity = activity, foreground = foreground)
    LaunchedEffect(controller) {
        if (autoCheck) controller.check(CheckTrigger.Silent)
    }
    content(controller, version, autoCheck, changeAutoCheck)
}
