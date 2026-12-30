package dev.eav.player.data.cache

import dev.eav.core.EavConstants
import dev.eav.core.format.EavReader
import dev.eav.player.crypto.DeviceKeyManager
import dev.eav.player.net.ApiClient
import dev.eav.player.net.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** 单个媒体的离线保存任务状态。 */
data class SaveTaskState(
    val mediaId: String,
    val title: String,
    val completedChunks: Int,
    val totalChunks: Int,
    val status: Status,
    val error: String? = null,
) {
    enum class Status { DOWNLOADING, COMPLETED, FAILED }

    val progress: Float
        get() = if (totalChunks > 0) (completedChunks.toFloat() / totalChunks).coerceIn(0f, 1f) else 0f
}

/**
 * 用户手动离线保存管理器（M4）：
 * - 将完整 `.eav`（含内嵌封面密文区）+ 独立 `.preview.eavp` 进度预览包保存到 `filesDir/eav-saved/`；
 * - 若此前在 `cacheDir/eav-cache/` 已有部分或全部自动缓存，自动搬迁并只补下载缺失块（天然断点续传）；
 * - 保存完成后脱离 LRU 自动清理，可在离线管理页永久留存或手动删除。
 */
class MediaSaveManager(
    private val cacheStore: ChunkCacheStore,
    private val keyManager: DeviceKeyManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()

    private val _tasks = MutableStateFlow<Map<String, SaveTaskState>>(emptyMap())
    val tasks: StateFlow<Map<String, SaveTaskState>> = _tasks.asStateFlow()

    fun isDownloading(mediaId: String): Boolean = jobs[mediaId]?.isActive == true

    /**
     * 启动或续传离线保存任务。
     */
    fun saveMedia(serverUrl: String, token: String, media: MediaItem) {
        if (jobs[media.id]?.isActive == true) return

        val job = scope.launch {
            cacheStore.markActive(media.id)
            val apiClient = ApiClient(serverUrl.trim())
            try {
                updateTask(
                    SaveTaskState(
                        mediaId = media.id,
                        title = media.title,
                        completedChunks = 0,
                        totalChunks = 0,
                        status = SaveTaskState.Status.DOWNLOADING,
                    ),
                )

                // 1. 切换/搬迁至 filesDir/eav-saved/
                cacheStore.prepareForSave(
                    mediaId = media.id,
                    title = media.title,
                    kind = media.kind,
                    totalSize = media.size,
                    durationMs = media.durationMs,
                    hasCover = media.hasCover,
                    hasPreview = media.hasPreview,
                )

                // 2. 拉取或复用头 + HPKE 信封并验 MAC
                val headerBytes = cacheStore.readHeaderIfCached(media.id)
                    ?: apiClient.readHeader(token, media.id)
                val prefix = EavReader.parsePrefix(headerBytes)
                val info = EavConstants.hpkeInfo(prefix.fileUuid)

                val cachedEnvelope = cacheStore.getKeyEnvelope(media.id)
                val contentKey = if (cachedEnvelope != null) {
                    runCatching { keyManager.openKeyEnvelope(cachedEnvelope, info) }.getOrElse {
                        apiClient.putPublicKey(token, keyManager.ensurePublicKey())
                        val fresh = apiClient.readKeyEnvelope(token, media.id)
                        cacheStore.saveKeyEnvelope(media.id, fresh)
                        keyManager.openKeyEnvelope(fresh, info)
                    }
                } else {
                    val fetched = try {
                        apiClient.readKeyEnvelope(token, media.id)
                    } catch (_: Exception) {
                        apiClient.putPublicKey(token, keyManager.ensurePublicKey())
                        apiClient.readKeyEnvelope(token, media.id)
                    }
                    cacheStore.saveKeyEnvelope(media.id, fetched)
                    keyManager.openKeyEnvelope(fetched, info)
                }

                val header = EavReader.parseAndVerify(headerBytes, contentKey)
                cacheStore.writeHeader(media.id, headerBytes, header.chunks.size)

                // 3. 若容器包含内嵌封面，把封面密文原样写入 .eav 的 coverOffset 保证单文件完整自包含
                header.cover?.let { cover ->
                    val existingCover = cacheStore.readCoverCiphertext(media.id)
                    val coverCipher = if (existingCover != null && existingCover.size == cover.size) {
                        existingCover
                    } else {
                        apiClient.readDataRange(
                            token = token,
                            id = media.id,
                            start = cover.offset,
                            endInclusive = cover.offset + cover.size.toLong() - 1L,
                        )
                    }
                    cacheStore.writeEmbeddedCover(media.id, cover.offset, coverCipher)
                }

                // 4. 按 chunk 顺序拉取缺失块（跳过已缓存块）
                val total = header.chunks.size
                var done = (0 until total).count { cacheStore.isChunkCached(media.id, it) }
                updateTask(
                    SaveTaskState(
                        mediaId = media.id,
                        title = media.title,
                        completedChunks = done,
                        totalChunks = total,
                        status = SaveTaskState.Status.DOWNLOADING,
                    ),
                )

                for (i in header.chunks.indices) {
                    if (cacheStore.isChunkCached(media.id, i)) continue
                    val entry = header.chunks[i]
                    val cipher = apiClient.readDataRange(
                        token = token,
                        id = media.id,
                        start = entry.offset,
                        endInclusive = entry.offset + entry.size.toLong() - 1L,
                    )
                    cacheStore.writeChunk(media.id, i, entry.offset, cipher)
                    done++
                    updateTask(
                        SaveTaskState(
                            mediaId = media.id,
                            title = media.title,
                            completedChunks = done,
                            totalChunks = total,
                            status = SaveTaskState.Status.DOWNLOADING,
                        ),
                    )
                }

                // 5. 若服务端有进度预览图包，同步保存到 filesDir/eav-saved/<id>.preview.eavp
                if (media.hasPreview && cacheStore.readPreviewCiphertext(media.id) == null) {
                    val previewBytes = runCatching { apiClient.readPreviewPack(token, media.id) }.getOrNull()
                    if (previewBytes != null && previewBytes.isNotEmpty()) {
                        cacheStore.writePreviewCiphertext(media.id, previewBytes)
                    }
                }

                updateTask(
                    SaveTaskState(
                        mediaId = media.id,
                        title = media.title,
                        completedChunks = total,
                        totalChunks = total,
                        status = SaveTaskState.Status.COMPLETED,
                    ),
                )
            } catch (e: CancellationException) {
                removeTask(media.id)
                throw e
            } catch (e: Exception) {
                updateTask(
                    SaveTaskState(
                        mediaId = media.id,
                        title = media.title,
                        completedChunks = _tasks.value[media.id]?.completedChunks ?: 0,
                        totalChunks = _tasks.value[media.id]?.totalChunks ?: 0,
                        status = SaveTaskState.Status.FAILED,
                        error = e.message ?: e.toString(),
                    ),
                )
            } finally {
                apiClient.close()
                cacheStore.unmarkActive(media.id)
                jobs.remove(media.id)
            }
        }
        jobs[media.id] = job
    }

    /** 将本地已有完整自动缓存直接转存为永久保存（无需联网）。 */
    suspend fun promoteAutoCacheToSaved(mediaId: String) {
        val meta = cacheStore.getMedia(mediaId) ?: return
        cacheStore.prepareForSave(
            mediaId = meta.mediaId,
            title = meta.title,
            kind = meta.kind,
            totalSize = meta.totalSize,
            durationMs = meta.durationMs,
            hasCover = meta.hasCover,
            hasPreview = meta.hasPreview,
        )
    }

    fun cancel(mediaId: String) {
        jobs.remove(mediaId)?.cancel()
        removeTask(mediaId)
    }

    private fun updateTask(state: SaveTaskState) {
        _tasks.update { it + (state.mediaId to state) }
    }

    private fun removeTask(mediaId: String) {
        _tasks.update { it - mediaId }
    }
}
