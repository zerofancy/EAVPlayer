package dev.eav.player.update

import android.content.Context
import android.os.Build
import top.ntutn.updater.TargetDetection
import top.ntutn.updater.UpdateTarget
import top.ntutn.updater.UpdateVersion
import top.ntutn.updater.detectUpdateTarget

/**
 * 应用更新服务（https://zp.ntutn.top）接入配置。
 *
 * 软件内部名 `eavplayer`、包类型 `apk`、版本按安装包 `versionCode` 比较；
 * 只在 64 位进程（ARM64 / X86_64）上启用，32 位进程不发起更新查询。
 */
object AppUpdate {
    const val BASE_URL = "https://zp.ntutn.top"
    const val SOFTWARE = "eavplayer"
    const val PACKAGE_TYPE = "apk"

    /** 当前已安装版本的 versionCode / versionName（取自 PackageManager，更新安装后自动更新）。 */
    fun installedVersion(context: Context): UpdateVersion {
        val app = context.applicationContext
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        return UpdateVersion(code.coerceAtLeast(1L), info.versionName ?: code.toString())
    }

    /** 当前进程对应的更新目标；32 位或不支持的平台返回 null。 */
    fun supportedTarget(): UpdateTarget? =
        (detectUpdateTarget() as? TargetDetection.Supported)?.target
}
