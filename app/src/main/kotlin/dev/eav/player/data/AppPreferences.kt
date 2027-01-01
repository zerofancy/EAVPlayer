package dev.eav.player.data

import android.content.Context
import dev.eav.player.data.cache.RoomMediaCacheStore

/**
 * 轻量本地配置（SharedPreferences）：记住服务器地址与自动缓存 LRU 容量上限。
 */
class AppPreferences(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
        set(value) {
            prefs.edit().putString(KEY_SERVER_URL, value).apply()
        }

    var maxAutoCacheBytes: Long
        get() = prefs.getLong(KEY_MAX_AUTO_CACHE_BYTES, RoomMediaCacheStore.DEFAULT_MAX_AUTO_CACHE_BYTES)
        set(value) {
            prefs.edit().putLong(KEY_MAX_AUTO_CACHE_BYTES, value).apply()
        }

    /** 启动时静默检查应用更新（发现新版本才提示）。 */
    var autoCheckUpdates: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK_UPDATES, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_CHECK_UPDATES, value).apply()
        }

    companion object {
        private const val PREFS_NAME = "eav_player_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_MAX_AUTO_CACHE_BYTES = "max_auto_cache_bytes"
        private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
        const val DEFAULT_SERVER_URL = "https://eavplayer.ntutn.top/"

        val CACHE_LIMIT_OPTIONS: List<Pair<String, Long>> = listOf(
            "512 MiB" to 512L * 1024 * 1024,
            "1 GiB" to 1L * 1024 * 1024 * 1024,
            "2 GiB" to 2L * 1024 * 1024 * 1024,
            "4 GiB" to 4L * 1024 * 1024 * 1024,
            "8 GiB" to 8L * 1024 * 1024 * 1024,
            "不限" to 0L,
        )
    }
}
