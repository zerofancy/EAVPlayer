package dev.eav.player.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * EAVPlayer 本地 SQLite + Room 数据库。
 *
 * 版本历史：
 * - v1（M3）：`cached_media` + `cached_chunk`
 * - v2（M4）：`cached_media` 增加 `durationMs`、`storageTier`（`AUTO_CACHE` vs `SAVED`）、
 *   `previewCached`、`hasCover`、`hasPreview`
 */
@Database(
    entities = [
        CachedMediaEntity::class,
        CachedChunkEntity::class,
    ],
    version = 2,
    exportSchema = true,
)
abstract class EavDatabase : RoomDatabase() {

    abstract fun cacheDao(): EavCacheDao

    companion object {
        private const val DB_NAME = "eav_player.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_media ADD COLUMN durationMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_media ADD COLUMN storageTier TEXT NOT NULL DEFAULT 'AUTO_CACHE'")
                db.execSQL("ALTER TABLE cached_media ADD COLUMN previewCached INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_media ADD COLUMN hasCover INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_media ADD COLUMN hasPreview INTEGER NOT NULL DEFAULT 0")
            }
        }

        @Volatile
        private var instance: EavDatabase? = null

        fun getInstance(context: Context): EavDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    EavDatabase::class.java,
                    DB_NAME,
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
    }
}
