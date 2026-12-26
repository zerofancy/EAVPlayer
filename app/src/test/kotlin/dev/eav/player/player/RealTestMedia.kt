package dev.eav.player.player

import java.io.File

/**
 * 真实影片测试样本路径解析（默认使用项目 data/test-video/wedding.eav 与源 mp4）。
 * 支持通过系统属性或环境变量覆盖：
 * - `eav.test.mp4` / `EAV_TEST_MP4`
 * - `eav.test.eav` / `EAV_TEST_EAV`
 * - `eav.test.key` / `EAV_TEST_KEY`
 */
object RealTestMedia {

    private fun findRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        return File(".").absoluteFile
    }

    val mp4: File
        get() = configured("eav.test.mp4", "EAV_TEST_MP4")
            ?: File("/mnt/shared/婚纱婚礼/结婚录像/5月8日.mp4")

    val eav: File
        get() = configured("eav.test.eav", "EAV_TEST_EAV")
            ?: File(findRepoRoot(), "data/test-video/wedding.eav")

    val keyFile: File
        get() = configured("eav.test.key", "EAV_TEST_KEY")
            ?: File("${eav.path}.key")

    private fun configured(prop: String, env: String): File? =
        (System.getProperty(prop) ?: System.getenv(env))
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
}
