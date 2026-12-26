package dev.eav.server.upload

import dev.eav.server.MediaEntry
import dev.eav.server.toPublicDto
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.toByteArray
import kotlinx.serialization.Serializable

@Serializable
data class UploadIssueRequest(val filename: String, val size: Long, val kind: String)

@Serializable
data class UploadStatusResponse(
    val uploadId: String,
    val state: String,
    val filename: String,
    val kind: String,
    val expectedSize: Long,
    val chunkSize: Int,
    val chunks: Int,
    val receivedBytes: Long,
    val expiresAt: Long,
    val mediaId: String? = null,
    val lastError: String? = null,
)

private fun UploadRecord.toStatus(receivedBytes: Long) = UploadStatusResponse(
    uploadId = id,
    state = status,
    filename = filename,
    kind = kind,
    expectedSize = expectedSize,
    chunkSize = chunkSize,
    chunks = chunks,
    receivedBytes = receivedBytes,
    expiresAt = expiresAt,
    mediaId = mediaId,
    lastError = lastError,
)

/**
 * 上传接口：
 *   POST   /api/uploads                    签发会话（Idempotency-Key: UUID，201 新建 / 200 重放）
 *   GET    /api/uploads/{id}               状态（receivedBytes 即续传起点）
 *   PUT    /api/uploads/{id}/chunks/{i}    分块写入（原始字节，幂等）
 *   POST   /api/uploads/{id}/complete      校验并加密入库，返回 MediaEntry（幂等）
 *   DELETE /api/uploads/{id}               取消并清理
 */
fun Route.uploadRoutes(uploads: UploadService) = route("/api/uploads") {
    post {
        uploads.authenticate(call.request.headers["Authorization"])
        val key = call.request.headers["Idempotency-Key"]
            ?: uploadInvalid("缺少 Idempotency-Key 请求头")
        val body = call.receive<UploadIssueRequest>()
        val (record, created) = uploads.issue(key, body.filename, body.kind, body.size)
        call.respond(
            if (created) HttpStatusCode.Created else HttpStatusCode.OK,
            record.toStatus(if (created) 0 else uploads.status(record.id).second),
        )
    }

    get("/{id}") {
        uploads.authenticate(call.request.headers["Authorization"])
        val (record, received) = uploads.status(call.parameters["id"] ?: uploadInvalid("缺少 id"))
        call.respond(record.toStatus(received))
    }

    put("/{id}/chunks/{index}") {
        uploads.authenticate(call.request.headers["Authorization"])
        val id = call.parameters["id"] ?: uploadInvalid("缺少 id")
        val index = call.parameters["index"]?.toIntOrNull() ?: uploadInvalid("chunk index 无效")
        val data = call.receiveChannel().toByteArray()
        val (record, received) = uploads.writeChunk(id, index, data)
        call.respond(record.toStatus(received))
    }

    post("/{id}/complete") {
        uploads.authenticate(call.request.headers["Authorization"])
        val id = call.parameters["id"] ?: uploadInvalid("缺少 id")
        val entry: MediaEntry = uploads.complete(id)
        call.respond(entry.toPublicDto())
    }

    delete("/{id}") {
        uploads.authenticate(call.request.headers["Authorization"])
        val id = call.parameters["id"] ?: uploadInvalid("缺少 id")
        uploads.abort(id)
        call.respond(HttpStatusCode.NoContent)
    }
}
