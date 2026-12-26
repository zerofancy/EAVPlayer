package dev.eav.player.player

import android.net.FakeUri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import dev.eav.core.format.EavReader
import dev.eav.core.hexToBytes
import dev.eav.core.toHex
import dev.eav.player.data.cache.RoomMediaCacheStore
import dev.eav.player.data.db.EavDatabase
import dev.eav.player.data.db.TestRoomDb
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * M3 流式播放管线测试（SQLite + Room 缓存 + HttpChunkSource + EavDataSource + EavExtractor）：
 * 1. 全链路流式读取与异步落盘（写完后的缓存文件可直接被 FileChunkSource 离线回放）；
 * 2. 二次打开命中 SQLite+Room 本地缓存，零网络 Range 请求；
 * 3. 预读 2 块（读 chunk 0 自动预拉 chunk 1..2）；
 * 4. 拖动 Seek 直走目标块 Range，不下载中间块；
 * 5. 本地缓存块损坏时 GCM tag 认证失败自动失效 Room 登记并回源 HTTP 重拉自愈；
 * 6. 真实 4.86 GB 婚礼视频跨 2 GiB 偏移 Range 流式 Seek 对账。
 */
class HttpChunkSourceTest {

    private lateinit var tempDir: File
    private lateinit var db: EavDatabase
    private lateinit var cacheStore: RoomMediaCacheStore

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("eav-http-source-test").toFile()
        db = TestRoomDb.createInMemory()
        cacheStore = RoomMediaCacheStore(db.cacheDao(), tempDir)
    }

    @AfterTest
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
    }

    private fun readAll(ds: EavDataSource, bufSize: Int = 333): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(bufSize)
        while (true) {
            val n = ds.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun streamingReadsLogicalViewAndCachesFullEavToRoomAndDisk() = runBlocking {
        val built = TestEavBuilder.buildMultiChunk(chunkCount = 5)
        val mediaId = built.header.fileUuid.toHex()
        val headerFetches = AtomicInteger(0)
        val requestedRanges = CopyOnWriteArrayList<LongRange>()

        val source = HttpChunkSource(
            mediaId = mediaId,
            title = "demo.mp4",
            kind = "video",
            totalSize = built.file.size.toLong(),
            uri = FakeUri("eav://remote/$mediaId"),
            cacheStore = cacheStore,
            fetchHeader = {
                headerFetches.incrementAndGet()
                built.file.copyOfRange(0, built.header.headerSize)
            },
            fetchRange = { start, end ->
                requestedRanges += start..end
                built.file.copyOfRange(start.toInt(), end.toInt() + 1)
            },
            prefetchCount = 2,
        )

        val ds = EavDataSource(source, built.contentKey)
        try {
            val len = ds.open(DataSpec(FakeUri()))
            assertEquals(built.logical.size.toLong(), len)
            assertContentEquals(built.logical, readAll(ds))
        } finally {
            ds.close()
            source.awaitPendingWrites()
            source.release()
        }

        // 头仅拉一次，且每块按精确 chunk 边界拉取
        assertEquals(1, headerFetches.get())
        assertEquals(5, requestedRanges.distinct().size)
        for (entry in built.header.chunks) {
            val expectedRange = entry.offset..(entry.offset + entry.size - 1L)
            assertTrue(expectedRange in requestedRanges, "missing expected chunk range $expectedRange")
        }

        // Room 记录完整缓存，且磁盘密文文件可直接走 FileChunkSource 离线回放
        val meta = assertNotNull(cacheStore.getMedia(mediaId))
        assertTrue(meta.isFullyCached)
        assertEquals(5, meta.cachedChunks)

        val offlineFile = File(meta.cacheFilePath)
        val offlineDs = EavDataSource(FileChunkSource(offlineFile), built.contentKey)
        try {
            offlineDs.open(DataSpec(FakeUri(offlineFile.absolutePath)))
            assertContentEquals(built.logical, readAll(offlineDs))
        } finally {
            offlineDs.close()
        }

        // 二次创建新 HttpChunkSource（模拟冷重启）：全部命中 SQLite+Room 本地缓存，零网络请求
        val replayHttpCalls = AtomicInteger(0)
        val replayStore = RoomMediaCacheStore(db.cacheDao(), tempDir)
        val replaySource = HttpChunkSource(
            mediaId = mediaId,
            title = "demo.mp4",
            kind = "video",
            totalSize = built.file.size.toLong(),
            uri = FakeUri("eav://remote/$mediaId"),
            cacheStore = replayStore,
            fetchHeader = {
                replayHttpCalls.incrementAndGet()
                error("should hit cached header")
            },
            fetchRange = { _, _ ->
                replayHttpCalls.incrementAndGet()
                error("should hit cached chunks")
            },
            prefetchCount = 2,
        )
        val replayDs = EavDataSource(replaySource, built.contentKey)
        try {
            replayDs.open(DataSpec(FakeUri()))
            assertContentEquals(built.logical, readAll(replayDs))
        } finally {
            replayDs.close()
            replaySource.release()
        }
        assertEquals(0, replayHttpCalls.get(), "二次回放已缓存文件不应产生任何 HTTP 请求")
    }

    @Test
    fun seekFetchesTargetChunkByRangeWithoutDownloadingSkippedChunks() = runBlocking {
        val built = TestEavBuilder.buildMultiChunk(chunkCount = 6)
        val mediaId = built.header.fileUuid.toHex()
        val fetchedChunks = CopyOnWriteArrayList<Int>()

        val source = HttpChunkSource(
            mediaId = mediaId,
            title = "seek-test.mp4",
            kind = "video",
            totalSize = built.file.size.toLong(),
            uri = FakeUri("eav://remote/$mediaId"),
            cacheStore = cacheStore,
            fetchHeader = { built.file.copyOfRange(0, built.header.headerSize) },
            fetchRange = { start, end ->
                val idx = built.header.chunks.indexOfFirst { it.offset == start }
                fetchedChunks += idx
                built.file.copyOfRange(start.toInt(), end.toInt() + 1)
            },
            prefetchCount = 1, // 只预读下一块，便于断言跳过中间块
        )

        val ds = EavDataSource(source, built.contentKey)
        try {
            // 1. 读头建立 SeekMap
            val ext = EavExtractor()
            var seekMap: SeekMap? = null
            val ptsList = mutableListOf<Long>()
            ext.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput {
                    override fun format(format: androidx.media3.common.Format) = Unit
                    override fun sampleData(data: androidx.media3.common.DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) = length
                    override fun sampleData(data: androidx.media3.common.util.ParsableByteArray, length: Int, sampleDataPart: Int) = Unit
                    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                        ptsList += timeUs
                    }
                }
                override fun endTracks() = Unit
                override fun seekMap(map: SeekMap) { seekMap = map }
            })
            val holder = PositionHolder()
            val totalLen = ds.open(DataSpec(FakeUri()))
            val headInput = DefaultExtractorInput(ds, 0L, totalLen)
            assertEquals(Extractor.RESULT_CONTINUE, ext.read(headInput, holder))
            val map = assertNotNull(seekMap)

            // 2. 直接 Seek 到第 4 秒（chunk 4），跳过 chunk 0..3
            val targetPos = map.getSeekPoints(4_000_000L).first.position
            ds.close()
            val rem = ds.open(DataSpec(FakeUri(), targetPos, C.LENGTH_UNSET.toLong()))
            ext.seek(targetPos, 4_000_000L)
            val seekInput = DefaultExtractorInput(ds, targetPos, targetPos + rem)

            // 读出 chunk 4 的 3 个样本
            repeat(3) {
                assertEquals(Extractor.RESULT_CONTINUE, ext.read(seekInput, holder))
            }
            assertEquals(listOf(4_000_000L, 4_000_000L, 4_033_333L), ptsList)
        } finally {
            ds.close()
            source.awaitPendingWrites()
            source.release()
        }

        // 只拉了 chunk 4（以及最多预读 chunk 5），从未拉过 chunk 0..3
        assertTrue(4 in fetchedChunks)
        assertTrue(fetchedChunks.none { it in 0..3 }, "不应下载被跳过的块 0..3，实际: $fetchedChunks")
    }

    @Test
    fun prefetchWarmsUpcomingChunksInBackground() = runBlocking {
        val built = TestEavBuilder.buildMultiChunk(chunkCount = 5)
        val mediaId = built.header.fileUuid.toHex()
        val fetchedIndices = CopyOnWriteArrayList<Int>()

        val source = HttpChunkSource(
            mediaId = mediaId,
            title = "prefetch.mp4",
            kind = "video",
            totalSize = built.file.size.toLong(),
            uri = FakeUri("eav://remote/$mediaId"),
            cacheStore = cacheStore,
            fetchHeader = { built.file.copyOfRange(0, built.header.headerSize) },
            fetchRange = { start, end ->
                val idx = built.header.chunks.indexOfFirst { it.offset == start }
                fetchedIndices += idx
                built.file.copyOfRange(start.toInt(), end.toInt() + 1)
            },
            prefetchCount = 2,
        )

        val ds = EavDataSource(source, built.contentKey)
        try {
            ds.open(DataSpec(FakeUri(), built.header.headerSize.toLong(), C.LENGTH_UNSET.toLong()))
            // 只读 chunk 0 的前 16 字节
            val buf = ByteArray(16)
            assertEquals(16, ds.read(buf, 0, 16))
            // 等待后台预读触发完成
            repeat(40) {
                if (fetchedIndices.containsAll(listOf(0, 1, 2))) return@repeat
                delay(25L)
            }
            assertTrue(fetchedIndices.containsAll(listOf(0, 1, 2)), "应自动预读块 1 和 2，实际: $fetchedIndices")
        } finally {
            ds.close()
            source.awaitPendingWrites()
            source.release()
        }
    }

    @Test
    fun corruptedDiskCacheChunkHealsAutomaticallyViaGcmAndHttpRetry() = runBlocking {
        val built = TestEavBuilder.buildMultiChunk(chunkCount = 3)
        val mediaId = built.header.fileUuid.toHex()
        val chunk1Entry = built.header.chunks[1]

        // 预先把完整文件写入缓存 + Room
        cacheStore.ensureMedia(mediaId, "heal.mp4", "video", built.file.size.toLong())
        cacheStore.writeHeader(mediaId, built.file.copyOfRange(0, built.header.headerSize), 3)
        for (i in built.header.chunks.indices) {
            val e = built.header.chunks[i]
            cacheStore.writeChunk(mediaId, i, e.offset, built.file.copyOfRange(e.offset.toInt(), (e.offset + e.size).toInt()))
        }

        // 故意篡改磁盘缓存里 chunk 1 的密文，触发 GCM tag 校验失败
        val cacheFile = cacheStore.cacheFileFor(mediaId)
        RandomAccessFile(cacheFile, "rw").use { raf ->
            raf.seek(chunk1Entry.offset + 5)
            val orig = raf.readByte()
            raf.seek(chunk1Entry.offset + 5)
            raf.writeByte(orig.toInt() xor 0xFF)
        }

        val httpFallbackChunks = CopyOnWriteArrayList<Int>()
        val source = HttpChunkSource(
            mediaId = mediaId,
            title = "heal.mp4",
            kind = "video",
            totalSize = built.file.size.toLong(),
            uri = FakeUri("eav://remote/$mediaId"),
            cacheStore = RoomMediaCacheStore(db.cacheDao(), tempDir),
            fetchHeader = { error("header should come from cache") },
            fetchRange = { start, end ->
                val idx = built.header.chunks.indexOfFirst { it.offset == start }
                httpFallbackChunks += idx
                built.file.copyOfRange(start.toInt(), end.toInt() + 1)
            },
            prefetchCount = 0,
        )

        val ds = EavDataSource(source, built.contentKey)
        try {
            ds.open(DataSpec(FakeUri()))
            assertContentEquals(built.logical, readAll(ds))
        } finally {
            ds.close()
            source.awaitPendingWrites()
            source.release()
        }

        // 只有损坏的 chunk 1 走了 HTTP 重拉，chunk 0 和 2 继续命中本地缓存
        assertEquals(listOf(1), httpFallbackChunks)

        // 修复后的磁盘文件再次走 FileChunkSource 必须 100% 解密通过
        val healedDs = EavDataSource(FileChunkSource(cacheFile), built.contentKey)
        try {
            healedDs.open(DataSpec(FakeUri(cacheFile.absolutePath)))
            assertContentEquals(built.logical, readAll(healedDs))
        } finally {
            healedDs.close()
        }
    }

    @Test
    fun realLargeWeddingVideoStreamsAndSeeksPastTwoGiBOffset() = runBlocking {
        val eavFile = RealTestMedia.eav
        val keyFile = RealTestMedia.keyFile
        assumeTrue("真实测试文件不存在，跳过", eavFile.exists() && keyFile.exists())

        val contentKey = keyFile.readText().trim().hexToBytes()
        val headerBytes = RandomAccessFile(eavFile, "r").use { raf ->
            val prefix = ByteArray(48)
            raf.readFully(prefix)
            val p = EavReader.parsePrefix(prefix)
            ByteArray(p.headerSize).also { raf.seek(0L); raf.readFully(it) }
        }
        val header = EavReader.parseAndVerify(headerBytes, contentKey)
        val mediaId = header.fileUuid.toHex()

        val rangeCalls = AtomicInteger(0)
        val source = HttpChunkSource(
            mediaId = mediaId,
            title = eavFile.name,
            kind = "video",
            totalSize = eavFile.length(),
            uri = FakeUri("eav://remote/$mediaId"),
            cacheStore = cacheStore,
            fetchHeader = { headerBytes },
            fetchRange = { start, end ->
                rangeCalls.incrementAndGet()
                val len = (end - start + 1L).toInt()
                RandomAccessFile(eavFile, "r").use { raf ->
                    raf.seek(start)
                    ByteArray(len).also { raf.readFully(it) }
                }
            },
            prefetchCount = 0,
        )

        val ds = EavDataSource(source, contentKey)
        try {
            val ext = EavExtractor()
            var seekMap: SeekMap? = null
            var extractedSamples = 0
            ext.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput {
                    override fun format(format: androidx.media3.common.Format) = Unit
                    override fun sampleData(data: androidx.media3.common.DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) = length
                    override fun sampleData(data: androidx.media3.common.util.ParsableByteArray, length: Int, sampleDataPart: Int) = Unit
                    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                        extractedSamples++
                    }
                }
                override fun endTracks() = Unit
                override fun seekMap(map: SeekMap) { seekMap = map }
            })

            val totalLen = ds.open(DataSpec(FakeUri()))
            val holder = PositionHolder()
            ext.read(DefaultExtractorInput(ds, 0L, totalLen), holder)
            val map = assertNotNull(seekMap)

            // 找一个偏移量超过 2 GiB 的 chunk 直接 Seek 过去，验证 64-bit Range 流式与 Room 登记
            val targetIdx = header.chunks.indexOfFirst { it.offset > Int.MAX_VALUE.toLong() }
            assertTrue(targetIdx > 0, "4.86 GB 测试文件应包含 >2 GiB 偏移的 chunk")
            val targetTimeUs = header.chunks[targetIdx].startUs
            val seekPos = map.getSeekPoints(targetTimeUs).first.position

            ds.close()
            val rem = ds.open(DataSpec(FakeUri(), seekPos, C.LENGTH_UNSET.toLong()))
            ext.seek(seekPos, targetTimeUs)
            val input = DefaultExtractorInput(ds, seekPos, seekPos + rem)
            repeat(20) {
                assertEquals(Extractor.RESULT_CONTINUE, ext.read(input, holder))
            }
            assertEquals(20, extractedSamples)
            assertEquals(1, rangeCalls.get())
        } finally {
            ds.close()
            source.awaitPendingWrites()
            source.release()
        }

        val cached = assertNotNull(cacheStore.getMedia(mediaId))
        assertEquals(1, cached.cachedChunks)
        assertTrue(cached.cachedBytes > 0L)
    }
}
