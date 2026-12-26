package dev.eav.player.player

import android.net.Uri
import dev.eav.core.format.EavHeader
import dev.eav.core.format.EavReader
import dev.eav.player.data.cache.ChunkCacheStore
import dev.eav.player.net.ApiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * M3 流式数据源：按 chunk 边界发 HTTP Range 拉取密文，支持后台预读（默认预读后续 2 块，
 * 含当前块共缓冲 2~3 块）、Seek 时取消过时预读、异步密文落盘 + SQLite/Room 登记，
 * 以及 GCM 认证失败时的单块缓存失效与自动回源重拉。
 *
 * 生命周期约定：
 * - [open] / [close]：对应 Media3 `DataSource` 的单次读取周期（ExoPlayer seek 会先 close 再 open，
 *   因此 close 只取消在途预读，保留已缓存的头与后台写盘队列）；
 * - [release]：退出播放页时调用，彻底释放协程作用域。
 */
class HttpChunkSource(
    private val mediaId: String,
    private val title: String,
    private val kind: String,
    private val totalSize: Long,
    override val uri: Uri,
    private val cacheStore: ChunkCacheStore,
    private val fetchHeader: suspend () -> ByteArray,
    private val fetchRange: suspend (start: Long, endInclusive: Long) -> ByteArray,
    private val prefetchCount: Int = DEFAULT_PREFETCH_COUNT,
    private val ramCacheCapacity: Int = DEFAULT_RAM_CACHE_CAPACITY,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    initialHeaderBytes: ByteArray? = null,
) : ChunkSource {

    private val netScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val diskWriteScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val diskWriteMutex = Mutex()
    // 限制同时滞留在内存里等待落盘的字节总量（默认 24 MiB），高码率 1080p 块不会打爆堆内存
    private val pendingWriteBytes = AtomicLong(0L)
    private val pendingWriteJobs = ConcurrentHashMap.newKeySet<Job>()

    private val inFlight = ConcurrentHashMap<Int, Deferred<ByteArray>>()
    private val ramCacheLock = Any()
    private val ramCache = object : LinkedHashMap<Int, ByteArray>(ramCacheCapacity + 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?): Boolean =
            size > ramCacheCapacity
    }

    @Volatile
    private var memoryHeaderBytes: ByteArray? = initialHeaderBytes

    @Volatile
    private var lastRequestedIndex: Int = -1

    private val mediaEnsured = AtomicBoolean(false)
    private val bypassHeaderCacheOnce = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    @Throws(IOException::class)
    override fun open() {
        if (released.get()) throw IOException("HttpChunkSource already released")
        ensureMediaRegistered()
    }

    @Throws(IOException::class)
    override fun readHeaderBytes(): ByteArray {
        ensureMediaRegistered()
        memoryHeaderBytes?.let { return it }

        val skipCache = bypassHeaderCacheOnce.getAndSet(false)
        val bytes = runBlockingIo("read header") {
            if (!skipCache) {
                cacheStore.readHeaderIfCached(mediaId)?.let { return@runBlockingIo it }
            }
            val fetched = fetchHeader()
            val parsed = runCatching { EavReader.parse(fetched) }.getOrNull()
            if (parsed != null) {
                enqueueDiskWrite(fetched.size.toLong()) {
                    cacheStore.writeHeader(mediaId, fetched, parsed.chunks.size)
                }
            }
            fetched
        }
        memoryHeaderBytes = bytes
        return bytes
    }

    @Throws(IOException::class)
    override fun readChunkCiphertext(header: EavHeader, chunkIndex: Int): ByteArray {
        if (chunkIndex !in header.chunks.indices) {
            throw IOException("chunkIndex $chunkIndex out of bounds 0 until ${header.chunks.size}")
        }
        ensureMediaRegistered()

        // 检测到跳块 Seek：立刻取消不在新窗口内的旧预读请求，释放带宽给目标块
        val prev = lastRequestedIndex
        lastRequestedIndex = chunkIndex
        if (prev >= 0 && (chunkIndex < prev || chunkIndex > prev + prefetchCount + 1)) {
            cancelPrefetchesOutside(chunkIndex, chunkIndex + prefetchCount)
        }

        // 1. 命中内存 LRU（含预读命中）
        ramGet(chunkIndex)?.let { cached ->
            schedulePrefetch(header, chunkIndex)
            return cached
        }

        // 2. 命中本地磁盘密文缓存（SQLite/Room 位图登记）
        val entry = header.chunks[chunkIndex]
        val diskHit = runBlockingIo("read cached chunk $chunkIndex") {
            cacheStore.readChunkIfCached(mediaId, chunkIndex, entry.offset, entry.size)
        }
        if (diskHit != null) {
            ramPut(chunkIndex, diskHit)
            schedulePrefetch(header, chunkIndex)
            return diskHit
        }

        // 3. 复用已有预读任务或发起新的 HTTP Range 请求
        val deferred = getOrLaunchFetch(header, chunkIndex)
        val bytes = runBlockingIo("fetch chunk $chunkIndex") {
            deferred.await()
        }
        schedulePrefetch(header, chunkIndex)
        return bytes
    }

    override fun onHeaderCorrupted(): Boolean {
        memoryHeaderBytes = null
        bypassHeaderCacheOnce.set(true)
        try {
            runBlocking { cacheStore.invalidateHeader(mediaId) }
        } catch (_: Exception) {
            // 忽略清理异常，由后续 HTTP 回源覆盖
        }
        return true
    }

    override fun onChunkCorrupted(chunkIndex: Int): Boolean {
        ramRemove(chunkIndex)
        inFlight.remove(chunkIndex)?.cancel()
        try {
            runBlocking { cacheStore.invalidateChunk(mediaId, chunkIndex) }
        } catch (_: Exception) {
            // 忽略清理异常，由后续 HTTP 回源覆盖
        }
        return true
    }

    /**
     * Media3 单次读取周期结束（如 seek 重开或暂停停止）：
     * 取消在途网络任务，但不关闭持久化写盘队列与已缓存头，保证后续 seek 秒级恢复。
     */
    override fun close() {
        val entries = inFlight.entries.toList()
        for ((idx, job) in entries) {
            if (inFlight.remove(idx, job)) {
                job.cancel()
            }
        }
    }

    /** 退出播放页时彻底释放后台协程。 */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        close()
        netScope.cancel()
        diskWriteScope.cancel()
        ramClear()
    }

    /** 等待所有异步落盘 + Room 登记任务完成（测试或优雅退出用）。 */
    suspend fun awaitPendingWrites() {
        while (true) {
            val snapshot = pendingWriteJobs.toList()
            if (snapshot.isEmpty()) break
            snapshot.forEach { it.join() }
        }
    }

    // ------------------------------------------------------------------

    private fun ensureMediaRegistered() {
        if (mediaEnsured.get()) return
        runBlockingIo("ensure media cache metadata") {
            cacheStore.ensureMedia(mediaId, title, kind, totalSize)
        }
        mediaEnsured.set(true)
    }

    private fun getOrLaunchFetch(header: EavHeader, chunkIndex: Int): Deferred<ByteArray> {
        val entry = header.chunks[chunkIndex]
        val endInclusive = entry.offset + entry.size.toLong() - 1L
        return inFlight.computeIfAbsent(chunkIndex) {
            var self: Deferred<ByteArray>? = null
            val created = netScope.async {
                try {
                    val data = fetchRange(entry.offset, endInclusive)
                    if (data.size != entry.size) {
                        throw IOException("chunk $chunkIndex size mismatch: expected ${entry.size}, got ${data.size}")
                    }
                    ramPut(chunkIndex, data)
                    enqueueDiskWrite(data.size.toLong()) {
                        cacheStore.writeChunk(mediaId, chunkIndex, entry.offset, data)
                    }
                    data
                } finally {
                    self?.let { inFlight.remove(chunkIndex, it) }
                }
            }
            self = created
            created
        }
    }

    private fun schedulePrefetch(header: EavHeader, currentIndex: Int) {
        if (released.get() || prefetchCount <= 0) return
        val maxIndex = minOf(header.chunks.lastIndex, currentIndex + prefetchCount)
        for (nextIdx in (currentIndex + 1)..maxIndex) {
            if (ramGet(nextIdx) != null) continue
            if (inFlight.containsKey(nextIdx)) continue
            val entry = header.chunks[nextIdx]
            // 先异步检查磁盘缓存；磁盘未命中才走 HTTP 预读
            netScope.launch {
                val diskHit = runCatching {
                    cacheStore.readChunkIfCached(mediaId, nextIdx, entry.offset, entry.size)
                }.getOrNull()
                if (diskHit != null) {
                    ramPut(nextIdx, diskHit)
                } else if (!released.get()) {
                    try {
                        getOrLaunchFetch(header, nextIdx).await()
                    } catch (_: Exception) {
                        // 预读失败不影响主播放路径
                    }
                }
            }
        }
    }

    private fun cancelPrefetchesOutside(windowStart: Int, windowEnd: Int) {
        for ((idx, deferred) in inFlight.entries.toList()) {
            if (idx !in windowStart..windowEnd) {
                if (inFlight.remove(idx, deferred)) {
                    deferred.cancel()
                }
            }
        }
    }

    private fun enqueueDiskWrite(byteCost: Long, block: suspend () -> Unit) {
        if (released.get()) return
        // 按字节预算限制在途异步写盘队列，避免高码率大 chunk 突发堆积造成堆 OOM；
        // 超预算时仅跳过本次后台落盘（前台播放不受阻塞，后续重播到该块仍可再落盘）。
        if (pendingWriteBytes.addAndGet(byteCost) > MAX_PENDING_WRITE_BYTES) {
            pendingWriteBytes.addAndGet(-byteCost)
            return
        }
        lateinit var job: Job
        job = diskWriteScope.launch {
            try {
                diskWriteMutex.withLock {
                    try {
                        block()
                    } catch (_: Exception) {
                        // 后台缓存写盘失败不影响前台播放
                    }
                }
            } finally {
                pendingWriteBytes.addAndGet(-byteCost)
                pendingWriteJobs.remove(job)
            }
        }
        pendingWriteJobs.add(job)
    }

    private fun <T> runBlockingIo(action: String, block: suspend () -> T): T {
        return try {
            runBlocking { block() }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("interrupted while $action").apply { initCause(e) }
        } catch (e: CancellationException) {
            throw InterruptedIOException("cancelled while $action").apply { initCause(e) }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("failed to $action: ${e.message}", e)
        }
    }

    private fun ramGet(index: Int): ByteArray? = synchronized(ramCacheLock) { ramCache[index] }

    private fun ramPut(index: Int, data: ByteArray) = synchronized(ramCacheLock) {
        ramCache[index] = data
    }

    private fun ramRemove(index: Int) = synchronized(ramCacheLock) {
        ramCache.remove(index)
    }

    private fun ramClear() = synchronized(ramCacheLock) {
        ramCache.clear()
    }

    companion object {
        const val DEFAULT_PREFETCH_COUNT = 2
        const val DEFAULT_RAM_CACHE_CAPACITY = 2
        private const val MAX_PENDING_WRITE_BYTES = 24L * 1024 * 1024

        fun create(
            apiClient: ApiClient,
            token: String,
            mediaId: String,
            title: String,
            kind: String,
            totalSize: Long,
            cacheStore: ChunkCacheStore,
            initialHeaderBytes: ByteArray? = null,
            prefetchCount: Int = DEFAULT_PREFETCH_COUNT,
        ): HttpChunkSource = HttpChunkSource(
            mediaId = mediaId,
            title = title,
            kind = kind,
            totalSize = totalSize,
            uri = Uri.parse("eav://remote/$mediaId"),
            cacheStore = cacheStore,
            fetchHeader = { apiClient.readHeader(token, mediaId) },
            fetchRange = { start, end -> apiClient.readDataRange(token, mediaId, start, end) },
            prefetchCount = prefetchCount,
            initialHeaderBytes = initialHeaderBytes,
        )
    }
}
