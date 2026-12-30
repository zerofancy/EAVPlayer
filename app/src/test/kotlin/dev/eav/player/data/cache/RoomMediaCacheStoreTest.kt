package dev.eav.player.data.cache

import dev.eav.player.data.db.TestRoomDb
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SQLite + Room 缓存存储层单元测试：
 * 覆盖媒体登记、稀疏偏移落盘、chunk 登记统计、HPKE 信封持久化、单块失效与缓存文件丢失自愈。
 */
class RoomMediaCacheStoreTest {

    private lateinit var tempDir: File
    private lateinit var db: dev.eav.player.data.db.EavDatabase
    private lateinit var store: RoomMediaCacheStore
    private var now = 1_000_000L

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("eav-room-cache-test").toFile()
        db = TestRoomDb.createInMemory()
        store = RoomMediaCacheStore(db.cacheDao(), tempDir, clock = { now })
    }

    @AfterTest
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun headerChunksEnvelopeAndStatsPersistInRoom() = runBlocking {
        val mediaId = "0123456789abcdef0123456789abcdef"
        store.ensureMedia(mediaId, "wedding.mp4", "video", totalSize = 5000L)

        // 写头 + HPKE 信封
        val header = ByteArray(128) { it.toByte() }
        val envelope = ByteArray(80) { (it + 7).toByte() }
        store.writeHeader(mediaId, header, chunkCount = 3)
        store.saveKeyEnvelope(mediaId, envelope)

        assertContentEquals(header, store.readHeaderIfCached(mediaId))
        assertContentEquals(envelope, store.getKeyEnvelope(mediaId))

        // 乱序稀疏写入：先写 chunk 2，再写 chunk 0
        val chunk2 = ByteArray(300) { 0x22 }
        val chunk0 = ByteArray(200) { 0x00 }
        store.writeChunk(mediaId, chunkIndex = 2, offset = 700L, ciphertext = chunk2)
        store.writeChunk(mediaId, chunkIndex = 0, offset = 128L, ciphertext = chunk0)

        assertContentEquals(chunk0, store.readChunkIfCached(mediaId, 0, 128L, 200))
        assertNull(store.readChunkIfCached(mediaId, 1, 328L, 372))
        assertContentEquals(chunk2, store.readChunkIfCached(mediaId, 2, 700L, 300))

        val meta = assertNotNull(store.getMedia(mediaId))
        assertTrue(meta.headerCached)
        assertEquals(3, meta.chunkCount)
        assertEquals(2, meta.cachedChunks)
        assertEquals(500L, meta.cachedBytes)
        assertFalse(meta.isFullyCached)

        // 写完最后一块 chunk 1 → isFullyCached = true
        val chunk1 = ByteArray(372) { 0x11 }
        store.writeChunk(mediaId, chunkIndex = 1, offset = 328L, ciphertext = chunk1)
        val fullMeta = assertNotNull(store.observeMedia(mediaId).first())
        assertEquals(3, fullMeta.cachedChunks)
        assertEquals(872L, fullMeta.cachedBytes)
        assertTrue(fullMeta.isFullyCached)

        // 失效单块 chunk 1 → 位图与 Room 同步更新
        store.invalidateChunk(mediaId, 1)
        assertNull(store.readChunkIfCached(mediaId, 1, 328L, 372))
        val afterInvalidate = assertNotNull(store.getMedia(mediaId))
        assertEquals(2, afterInvalidate.cachedChunks)
        assertEquals(500L, afterInvalidate.cachedBytes)
        assertFalse(afterInvalidate.isFullyCached)
    }

    @Test
    fun resetsRoomCacheWhenDiskFileWasEvictedByOs() = runBlocking {
        val mediaId = "fedcba9876543210fedcba9876543210"
        store.ensureMedia(mediaId, "clip.mp4", "video", totalSize = 1000L)
        store.writeHeader(mediaId, ByteArray(64) { 1 }, chunkCount = 2)
        store.writeChunk(mediaId, 0, 64L, ByteArray(100) { 2 })

        // 模拟操作系统清除了 cacheDir 里的底层文件
        assertTrue(store.cacheFileFor(mediaId).delete())

        // 重新用新 store 实例打开同一 Room DB → 自动重置缓存登记
        val reopened = RoomMediaCacheStore(db.cacheDao(), tempDir, clock = { now + 5000 })
        reopened.ensureMedia(mediaId, "clip.mp4", "video", totalSize = 1000L)

        assertNull(reopened.readHeaderIfCached(mediaId))
        assertNull(reopened.readChunkIfCached(mediaId, 0, 64L, 100))
        val meta = assertNotNull(reopened.getMedia(mediaId))
        assertFalse(meta.headerCached)
        assertEquals(0, meta.cachedChunks)
        assertEquals(0L, meta.cachedBytes)
    }

    @Test
    fun lruEvictsOnlyAutoCacheAndPreservesSavedAndActiveMedia(): Unit = runBlocking {
        val cacheDir = File(tempDir, "auto-cache")
        val savedDir = File(tempDir, "saved-files")
        var maxBytes = 500L
        val lruStore = RoomMediaCacheStore(
            dao = db.cacheDao(),
            cacheRootDir = cacheDir,
            savedRootDir = savedDir,
            maxAutoCacheBytesProvider = { maxBytes },
            clock = { now },
        )

        val idOld = "11111111111111111111111111111111"
        val idActive = "22222222222222222222222222222222"
        val idSaved = "33333333333333333333333333333333"
        val idNew = "44444444444444444444444444444444"

        // 1. 写入最旧自动缓存（200B）
        now = 1_000L
        lruStore.ensureMedia(idOld, "old.mp4", "video", 200L)
        lruStore.writeChunk(idOld, 0, 0L, ByteArray(200) { 1 })

        // 2. 写入活跃自动缓存（200B，标记为播放中）
        now = 2_000L
        lruStore.ensureMedia(idActive, "active.mp4", "video", 200L)
        lruStore.markActive(idActive)
        lruStore.writeChunk(idActive, 0, 0L, ByteArray(200) { 2 })

        // 3. 写入用户手动保存（300B，落入 savedDir，不计入自动缓存上限）
        now = 3_000L
        lruStore.prepareForSave(idSaved, "saved.mp4", "video", 300L)
        lruStore.writeChunk(idSaved, 0, 0L, ByteArray(300) { 3 })
        lruStore.writePreviewCiphertext(idSaved, byteArrayOf(9, 8, 7))
        assertTrue(lruStore.savedFileFor(idSaved).exists())
        assertTrue(lruStore.savedPreviewFileFor(idSaved).exists())

        // 4. 写入新自动缓存（250B）→ 自动缓存总计 650B > 500B，触发 LRU 淘汰最旧的非活跃 idOld
        now = 4_000L
        lruStore.ensureMedia(idNew, "new.mp4", "video", 250L)
        lruStore.writeChunk(idNew, 0, 0L, ByteArray(250) { 4 })

        assertNull(lruStore.getMedia(idOld), "最旧自动缓存应被 LRU 淘汰")
        assertFalse(lruStore.cacheFileFor(idOld).exists())
        assertNotNull(lruStore.getMedia(idActive), "活跃媒体必须豁免淘汰")
        assertNotNull(lruStore.getMedia(idSaved), "手动保存媒体必须豁免淘汰")
        assertTrue(lruStore.savedFileFor(idSaved).exists())
        assertNotNull(lruStore.getMedia(idNew))

        // 5. 将自动缓存的 idNew 转存为永久保存 → 文件从 cacheDir 搬迁至 savedDir
        lruStore.writePreviewCiphertext(idNew, byteArrayOf(5, 6))
        lruStore.prepareForSave(idNew, "new.mp4", "video", 250L)
        val promoted = assertNotNull(lruStore.getMedia(idNew))
        assertTrue(promoted.isSaved)
        assertTrue(lruStore.savedFileFor(idNew).exists())
        assertTrue(lruStore.savedPreviewFileFor(idNew).exists())
        assertFalse(lruStore.cacheFileFor(idNew).exists())

        // 6. 一键清空自动缓存：保留 SAVED 与活跃项
        lruStore.unmarkActive(idActive)
        val cleared = lruStore.clearAutoCache()
        assertEquals(1, cleared)
        assertNull(lruStore.getMedia(idActive))
        assertNotNull(lruStore.getMedia(idSaved))
        assertNotNull(lruStore.getMedia(idNew))
    }
}
