package dev.eav.player.net

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Base64

@Serializable data class LoginRequest(val password: String)
@Serializable data class LoginResponse(val token: String)
@Serializable data class PubkeyRequest(val publicKey: String)
@Serializable data class KeyResponse(val envelope: String)

@Serializable
data class MediaItem(
    val id: String,
    val title: String,
    val kind: String,
    val size: Long,
    val payloadSize: Long,
    val createdAt: Long,
)

@Serializable
data class UploadIssueRequest(val filename: String, val size: Long, val kind: String)

@Serializable
data class UploadStatusResponse(
    val uploadId: String,
    val state: String,
    val expectedSize: Long,
    val chunkSize: Int,
    val chunks: Int,
    val receivedBytes: Long,
    val expiresAt: Long,
)

@Serializable data class LibraryResponse(val items: List<MediaItem>)

/**
 * 与 Ktor 服务端同构的 HTTP 客户端（CIO 引擎）。
 * M3 将在 [readData] 基础上增加流式/Range 读取接口供播放器 DataSource 使用。
 */
class ApiClient(baseUrl: String) {

    private val baseUrl = baseUrl.trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true }

    private val http = HttpClient(CIO) {
        install(ContentNegotiation) { json(json) }
        expectSuccess = false
    }

    suspend fun login(password: String): String {
        val resp: HttpResponse = http.post("$baseUrl/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest(password))
        }
        if (resp.status != HttpStatusCode.OK) error("login failed: HTTP ${resp.status}")
        return resp.body<LoginResponse>().token
    }

    suspend fun putPublicKey(token: String, publicKeyRaw: ByteArray) {
        val resp: HttpResponse = http.put("$baseUrl/api/me/pubkey") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(PubkeyRequest(Base64.getEncoder().encodeToString(publicKeyRaw)))
        }
        if (resp.status != HttpStatusCode.OK) error("register pubkey failed: HTTP ${resp.status}")
    }

    suspend fun library(token: String): List<MediaItem> {
        val resp: HttpResponse = http.get("$baseUrl/api/library") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        if (resp.status != HttpStatusCode.OK) error("library failed: HTTP ${resp.status}")
        return resp.body<LibraryResponse>().items
    }

    suspend fun readHeader(token: String, id: String): ByteArray {
        val resp: HttpResponse = http.get("$baseUrl/api/files/$id/header") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        if (resp.status != HttpStatusCode.OK) error("header failed: HTTP ${resp.status}")
        return resp.body<ByteArray>()
    }

    suspend fun readKeyEnvelope(token: String, id: String): ByteArray {
        val resp: HttpResponse = http.get("$baseUrl/api/files/$id/key") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        if (resp.status != HttpStatusCode.OK) error("key failed: HTTP ${resp.status}")
        return Base64.getDecoder().decode(resp.body<KeyResponse>().envelope)
    }

    suspend fun readData(token: String, id: String): ByteArray {
        val resp: HttpResponse = http.get("$baseUrl/api/files/$id/data") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        if (resp.status != HttpStatusCode.OK) error("data failed: HTTP ${resp.status}")
        return resp.body<ByteArray>()
    }

    /**
     * 断点续传上传：issue（幂等键按 文件路径|大小|修改时间 派生，重试自动从
     * receivedBytes 续传）→ 逐块 PUT → complete 加密入库。
     * @param onProgress 已发送字节 / 总字节
     */
    suspend fun upload(
        token: String,
        file: java.io.File,
        kind: String,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ): MediaItem {
        require(file.exists() && file.length() > 0) { "file missing or empty: $file" }
        val idempotencyKey = java.util.UUID.nameUUIDFromBytes(
            "${file.absolutePath}|${file.length()}|${file.lastModified()}".encodeToByteArray(),
        ).toString()

        // 1. 签发/恢复会话
        var resp: HttpResponse = http.post("$baseUrl/api/uploads") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header("Idempotency-Key", idempotencyKey)
            contentType(ContentType.Application.Json)
            setBody(UploadIssueRequest(file.name, file.length(), kind))
        }
        if (resp.status !in listOf(HttpStatusCode.Created, HttpStatusCode.OK)) {
            error("issue upload failed: HTTP ${resp.status} ${resp.bodyAsText()}")
        }
        val session = resp.body<UploadStatusResponse>()

        // 2. 从续传点开始逐块上传（receivedBytes 可能停在半块，向下取整重写该块）
        val startIndex = (session.receivedBytes / session.chunkSize).toInt()
        java.io.RandomAccessFile(file, "r").use { raf ->
            for (index in startIndex until session.chunks) {
                val offset = index.toLong() * session.chunkSize
                val length = minOf(session.chunkSize.toLong(), session.expectedSize - offset).toInt()
                val buffer = ByteArray(length)
                raf.seek(offset)
                raf.readFully(buffer)
                val chunkResp: HttpResponse = http.put("$baseUrl/api/uploads/${session.uploadId}/chunks/$index") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.OctetStream)
                    setBody(buffer)
                }
                if (chunkResp.status != HttpStatusCode.OK) {
                    error("chunk $index failed: HTTP ${chunkResp.status} ${chunkResp.bodyAsText()}")
                }
                onProgress(offset + length, session.expectedSize)
            }
        }

        // 3. 固化：服务端校验并流式加密入库
        resp = http.post("$baseUrl/api/uploads/${session.uploadId}/complete") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        if (resp.status != HttpStatusCode.OK) {
            error("complete failed: HTTP ${resp.status} ${resp.bodyAsText()}")
        }
        return resp.body<MediaItem>()
    }
}
