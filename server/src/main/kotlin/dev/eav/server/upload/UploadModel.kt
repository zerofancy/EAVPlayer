package dev.eav.server.upload

import kotlinx.serialization.Serializable

import java.util.UUID

/** 分块大小：服务端固定 4 MiB，issue 时下发给客户端。 */
const val CHUNK_SIZE = 4 * 1024 * 1024

/** 上传会话租约时长（对齐 updater-server 的 24h 完成期限）。 */
const val UPLOAD_TTL_MS = 24L * 60 * 60 * 1000

/** 上传错误：带机器可读 code 与可重试标记（错误分类沿用 updater-server 惯例）。 */
class UploadFailure(
    val status: Int,
    val code: String,
    override val message: String,
    val retryable: Boolean = false,
    val retryAfter: Int? = null,
) : RuntimeException(message)

fun uploadInvalid(message: String): Nothing = throw UploadFailure(400, "INVALID_REQUEST", message)
fun uploadExpired(): Nothing = throw UploadFailure(410, "UPLOAD_EXPIRED", "上传会话已过期，请重新发起")
fun uploadNotFound(): Nothing = throw UploadFailure(404, "NOT_FOUND", "上传不存在或已清理")
fun uploadConflict(message: String): Nothing = throw UploadFailure(409, "STATE_CONFLICT", message)

fun validUuid(value: String): Boolean =
    runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

/** 文件名校验：拒绝路径、控制字符与超长名称（沿用 updater-server 规则）。 */
fun safeFilename(name: String) {
    if (name.isBlank() || name == "." || name == ".." ||
        name.any { it == '/' || it == '\\' || it.isISOControl() } ||
        name.codePointCount(0, name.length) > 200 || name.toByteArray().size > 512
    ) {
        uploadInvalid("文件名无效，不允许路径、控制字符或超长名称")
    }
}

/**
 * 上传会话记录。
 * 状态机：UPLOADING → VERIFYING → READY | FAILED
 * （VERIFYING 仅存在于处理中；进程崩溃后由 repository 恢复为 UPLOADING，可重新 complete）
 */
@Serializable
data class UploadRecord(
    val id: String,
    val idempotencyKey: String,
    val filename: String,
    val kind: String, // image | audio（video 待 M1c）
    val expectedSize: Long,
    val chunkSize: Int,
    val chunks: Int,
    val createdAt: Long,
    val expiresAt: Long,
    val status: String = "UPLOADING",
    val mediaId: String? = null,
    val lastError: String? = null,
)
