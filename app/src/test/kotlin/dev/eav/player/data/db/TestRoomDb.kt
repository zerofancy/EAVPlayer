package dev.eav.player.data.db

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers

/**
 * JVM 单元测试辅助：借助 [BundledSQLiteDriver] 构建真实 SQLite 内存版 [EavDatabase]，
 * 无需 Robolectric 即可在纯 JVM 环境下完整验证 Room SQL / 外键 / 事务 / Flow。
 */
object TestRoomDb {

    private class StubContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    fun createInMemory(): EavDatabase =
        Room.inMemoryDatabaseBuilder(StubContext(), EavDatabase::class.java)
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .allowMainThreadQueries()
            .build()
}
