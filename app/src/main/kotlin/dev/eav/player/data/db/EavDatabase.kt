package dev.eav.player.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * EAVPlayer 本地 SQLite + Room 数据库。
 *
 * 当前版本 1：
 * - `cached_media`：流式/本地缓存媒体元信息、总块数、已缓存块数/字节、HPKE 信封与最近访问时间
 * - `cached_chunk`：按块粒度的密文落盘登记表（级联外键）
 */
@Database(
    entities = [
        CachedMediaEntity::class,
        CachedChunkEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class EavDatabase : RoomDatabase() {

    abstract fun cacheDao(): EavCacheDao

    companion object {
        private const val DB_NAME = "eav_player.db"

        @Volatile
        private var instance: EavDatabase? = null

        fun getInstance(context: Context): EavDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    EavDatabase::class.java,
                    DB_NAME,
                ).build().also { instance = it }
            }
    }
}
