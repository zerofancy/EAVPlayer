package dev.eav.server.upload

import dev.eav.server.MediaEntry
import dev.eav.server.MediaService
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.min

/**
 * 上传服务：会话签发 → 分块写入（可断点续传）→ complete 校验并流式加密固化。
 *
 * 设计参照 updater-server 的上传基建（会话/租约、幂等键、状态机、限流、错误分类、
 * cleanup），差异点：updater 的文件体直传 R2（服务端不接收字节），而本服务必须拿到
 * 明文做加密，因此改为分块上传到本地暂存文件，complete 时走加密管线。
 */
class UploadService(
    private val repo: UploadRepository,
    private val media: MediaService,
    private val authorize: (String?) -> Unit,
    private val maxUploadBytes: Long,
    private val now: () -> Long = System::currentTimeMillis,
) {
    // 单用户自用：放宽突发（签发 10 次/桶、20/min；固化 5 次/桶、30/min），仍能兜住失控客户端
    private val issuing = TokenBucket(perMinute = 20.0, capacity = 10.0, now = now)
    private val completing = TokenBucket(perMinute = 30.0, capacity = 5.0, now = now)
    private val stateLock = Any()

    init {
        cleanupExpired()
    }

    fun authenticate(header: String?) = authorize(header)

    // ------------------------------------------------------------------
    // 会话签发（幂等：同 Idempotency-Key 重放返回同一会话）
    // ------------------------------------------------------------------

    fun issue(idempotencyKey: String, filename: String, kind: String, size: Long): Pair<UploadRecord, Boolean> {
        issuing.check()
        if (!validUuid(idempotencyKey)) uploadInvalid("Idempotency-Key 必须是 UUID")
        safeFilename(filename)
        if (size <= 0) uploadInvalid("文件不能为空")
        if (size > maxUploadBytes) {
            throw UploadFailure(413, "FILE_TOO_LARGE", "文件超过上传大小限制 $maxUploadBytes 字节")
        }
        if (kind !in SUPPORTED_KINDS) uploadInvalid("kind 必须是 image、audio 或 video")
        // blob 单 chunk 封装受 chunk 表 u32/Int 限制；视频按 GOP 多 chunk 只受总大小限制
        if (kind != "video" && size > BLOB_MAX_BYTES) {
            throw UploadFailure(413, "FILE_TOO_LARGE", "blob 类文件上限 ${BLOB_MAX_BYTES} 字节")
        }

        synchronized(stateLock) {
            repo.findByIdempotencyKey(idempotencyKey)?.let { existing ->
                if (existing.filename != filename || existing.expectedSize != size || existing.kind != kind) {
                    throw UploadFailure(409, "IDEMPOTENCY_CONFLICT", "相同 Idempotency-Key 已用于其他文件")
                }
                if (existing.status != "READY" && existing.expiresAt <= now()) {
                    repo.delete(existing.id) // 过期会话无法续传，按新会话重建
                } else {
                    return existing to false
                }
            }
            cleanupExpiredLocked()

            val time = now()
            val id = UUID.randomUUID().toString()
            val record = UploadRecord(
                id = id,
                idempotencyKey = idempotencyKey,
                filename = filename,
                kind = kind,
                expectedSize = size,
                chunkSize = CHUNK_SIZE,
                chunks = ceil(size.toDouble() / CHUNK_SIZE).toInt(),
                createdAt = time,
                expiresAt = time + UPLOAD_TTL_MS,
            )
            check(repo.stagingFile(id).createNewFile()) { "staging file exists: $id" }
            repo.save(record)
            return record to true
        }
    }

    // ------------------------------------------------------------------
    // 状态查询（断点续传的起点）
    // ------------------------------------------------------------------

    fun status(id: String): Pair<UploadRecord, Long> {
        val record = activeRecord(id)
        return record to repo.stagingFile(id).length()
    }

    // ------------------------------------------------------------------
    // 分块写入（offset 定位，同 offset 重写幂等）
    // ------------------------------------------------------------------

    fun writeChunk(id: String, index: Int, data: ByteArray): Pair<UploadRecord, Long> {
        val record = activeRecord(id)
        if (record.status != "UPLOADING") uploadConflict("当前状态 ${record.status} 不接受分块")
        if (index < 0 || index >= record.chunks) {
            uploadInvalid("chunk index $index 越界，有效范围 0..${record.chunks - 1}")
        }
        val expectedLen = chunkLength(record, index)
        if (data.size != expectedLen) {
            throw UploadFailure(400, "CHUNK_SIZE_MISMATCH", "chunk $index 期望 $expectedLen 字节，收到 ${data.size}")
        }
        val offset = index.toLong() * record.chunkSize
        repo.writeChunk(record.id, offset, data)
        return record to repo.stagingFile(record.id).length()
    }

    // ------------------------------------------------------------------
    // 固化：校验收齐 → 流式加密入库 → READY（幂等：READY 直接返回）
    // ------------------------------------------------------------------

    fun complete(id: String): MediaEntry {
        completing.check()
        val record = activeRecord(id)
        synchronized(stateLock) {
            when (record.status) {
                "READY" -> return media.entry(record.mediaId ?: error("READY record without mediaId"))
                "FAILED" -> uploadConflict("上传已失败：${record.lastError ?: "未知错误"}，请重新发起")
                "VERIFYING" -> uploadConflict("正在处理中，请稍后查询状态")
                "UPLOADING" -> {
                    val received = repo.stagingFile(record.id).length()
                    if (received != record.expectedSize) {
                        throw UploadFailure(
                            409, "INCOMPLETE",
                            "已接收 $received / ${record.expectedSize} 字节，分块未全部上传",
                        )
                    }
                    repo.save(record.copy(status = "VERIFYING"))
                }
            }
        }

        return try {
            val staging = repo.stagingFile(record.id)
            val entry = when (record.kind) {
                "video" -> media.ingestVideoFile(record.filename, record.expectedSize, staging)
                else -> staging.inputStream().use { input ->
                    media.ingestStream(record.filename, record.kind, record.expectedSize, input)
                }
            }
            synchronized(stateLock) {
                repo.save(record.copy(status = "READY", mediaId = entry.id, lastError = null))
                repo.stagingFile(record.id).delete()
            }
            entry
        } catch (failure: UploadFailure) {
            synchronized(stateLock) { repo.save(record.copy(status = "FAILED", lastError = failure.message)) }
            throw failure
        } catch (e: Exception) {
            synchronized(stateLock) { repo.save(record.copy(status = "FAILED", lastError = e.message)) }
            throw UploadFailure(500, "INGEST_FAILED", "入库处理失败：${e.message}", retryable = true)
        }
    }

    // ------------------------------------------------------------------
    // 取消与清理
    // ------------------------------------------------------------------

    fun abort(id: String) {
        val record = repo.get(id) ?: uploadNotFound()
        if (!validUuid(id)) uploadInvalid("upload id 无效")
        if (record.status == "READY") uploadConflict("上传已完成，无法取消（可在媒体库删除）")
        synchronized(stateLock) { repo.delete(id) }
    }

    /** 过期会话清理（记录 + 暂存文件）；在签发时机会性执行。 */
    fun cleanupExpired() {
        synchronized(stateLock) { cleanupExpiredLocked() }
    }

    private fun cleanupExpiredLocked() {
        for (record in repo.all()) {
            if (record.status in listOf("UPLOADING", "FAILED") && record.expiresAt <= now()) {
                repo.delete(record.id)
            }
        }
    }

    // ------------------------------------------------------------------

    private fun activeRecord(id: String): UploadRecord {
        if (!validUuid(id)) uploadInvalid("upload id 无效")
        val record = repo.get(id) ?: uploadNotFound()
        if (record.status != "READY" && record.expiresAt <= now()) uploadExpired()
        return record
    }

    private fun chunkLength(record: UploadRecord, index: Int): Int {
        val offset = index.toLong() * record.chunkSize
        return min(record.chunkSize.toLong(), record.expectedSize - offset).toInt()
    }

    companion object {
        private val SUPPORTED_KINDS = setOf("image", "audio", "video")
        const val BLOB_MAX_BYTES = Int.MAX_VALUE - 16L
        const val DEFAULT_MAX_UPLOAD_BYTES = 8L * 1024 * 1024 * 1024 // 8 GiB
    }
}

/** 令牌桶限流（沿用 uploader-server 的 UploadLimiter 模式）。 */
private class TokenBucket(
    private val perMinute: Double,
    private val capacity: Double,
    private val now: () -> Long,
) {
    private var at = now()
    private var tokens = capacity

    @Synchronized
    fun check() {
        val time = now()
        tokens = min(capacity, tokens + (time - at).coerceAtLeast(0) * perMinute / 60_000.0)
        at = time
        if (tokens < 1) {
            val retryAfter = kotlin.math.ceil((1 - tokens) * 60 / perMinute).toInt().coerceAtLeast(1)
            throw UploadFailure(429, "RATE_LIMITED", "操作过于频繁，请稍后重试", retryable = true, retryAfter = retryAfter)
        }
        tokens--
    }
}
