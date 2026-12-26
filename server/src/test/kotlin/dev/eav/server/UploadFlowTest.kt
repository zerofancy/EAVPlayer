package dev.eav.server

import dev.eav.core.EavConstants
import dev.eav.core.crypto.Hpke
import dev.eav.core.format.EavReader
import dev.eav.server.upload.CHUNK_SIZE
import dev.eav.server.upload.UploadFailure
import dev.eav.server.upload.UploadRepository
import dev.eav.server.upload.UploadService
import io.ktor.client.call.body
import io.ktor.client.request.delete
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
import io.ktor.http.content.TextContent
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.Test

/**
 * 上传基建 E2E：签发（幂等）→ 分块（幂等/续传）→ complete 加密入库 → 全链路解密比对，
 * 覆盖错误分类（401/400/409/410/501）与取消清理。
 */
class UploadFlowTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    private fun tokenOf(text: String): String =
        json.parseToJsonElement(text).jsonObject.getValue("token").jsonPrimitive.content

    private fun field(text: String, name: String): String =
        json.parseToJsonElement(text).jsonObject.getValue(name).jsonPrimitive.content

    private fun longField(text: String, name: String): Long =
        json.parseToJsonElement(text).jsonObject.getValue(name).jsonPrimitive.content.toLong()

    private fun intField(text: String, name: String): Int = longField(text, name).toInt()

    private suspend fun HttpResponse.errorCode(): String =
        json.parseToJsonElement(bodyAsText()).jsonObject.getValue("error")
            .jsonObject.getValue("code").jsonPrimitive.content

    @Test
    fun uploadFlowWithResumeAndVerify() = testApplication {
        val dataDir = kotlin.io.path.createTempDirectory("eav-upload-test").toFile()
        val service = MediaService(dataDir, "pw123")
        application { apiModule(service) }

        // ---- 登录 + 注册公钥（供最后解密验证）----
        var resp = client.post("/api/auth/login") {
            setBody(TextContent("""{"password":"pw123"}""", ContentType.Application.Json))
        }
        val token = tokenOf(resp.bodyAsText())
        val auth = "Bearer $token"
        val (sk, pk) = Hpke.generateX25519KeyPair()
        resp = client.put("/api/me/pubkey") {
            header(HttpHeaders.Authorization, auth)
            setBody(TextContent("""{"publicKey":"${Base64.getEncoder().encodeToString(pk)}"}""", ContentType.Application.Json))
        }
        assertEquals(HttpStatusCode.OK, resp.status)

        // ---- 未认证 → 401 ----
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/uploads").status)

        // ---- 1. 签发（3 块：4MiB + 4MiB + 1000B）----
        val payloadSize = 2L * CHUNK_SIZE + 1000
        val payload = ByteArray(payloadSize.toInt()).also { random.nextBytes(it) }
        val idempotencyKey = UUID.randomUUID().toString()
        val issueBody = TextContent(
            """{"filename":"clip.bin","size":$payloadSize,"kind":"image"}""",
            ContentType.Application.Json,
        )
        resp = client.post("/api/uploads") {
            header(HttpHeaders.Authorization, auth)
            header("Idempotency-Key", idempotencyKey)
            setBody(issueBody)
        }
        assertEquals(HttpStatusCode.Created, resp.status)
        val uploadId = field(resp.bodyAsText(), "uploadId")
        assertEquals(3, intField(resp.bodyAsText(), "chunks"))
        assertEquals(CHUNK_SIZE, intField(resp.bodyAsText(), "chunkSize"))
        assertEquals(0, longField(resp.bodyAsText(), "receivedBytes"))

        // 幂等重放 → 200 同一会话
        resp = client.post("/api/uploads") {
            header(HttpHeaders.Authorization, auth)
            header("Idempotency-Key", idempotencyKey)
            setBody(issueBody)
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals(uploadId, field(resp.bodyAsText(), "uploadId"))

        // 同键不同文件 → 409
        resp = client.post("/api/uploads") {
            header(HttpHeaders.Authorization, auth)
            header("Idempotency-Key", idempotencyKey)
            setBody(TextContent("""{"filename":"other.bin","size":$payloadSize,"kind":"image"}""", ContentType.Application.Json))
        }
        assertEquals(HttpStatusCode.Conflict, resp.status)
        assertEquals("IDEMPOTENCY_CONFLICT", resp.errorCode())

        // kind=video 现已支持（M1c）：签发成功；该会话不完成，不影响后续媒体库计数
        resp = client.post("/api/uploads") {
            header(HttpHeaders.Authorization, auth)
            header("Idempotency-Key", UUID.randomUUID().toString())
            setBody(TextContent("""{"filename":"v.mp4","size":1000,"kind":"video"}""", ContentType.Application.Json))
        }
        assertEquals(HttpStatusCode.Created, resp.status)
        // 取消该 video 会话（覆盖 video 会话 abort 路径，也清理暂存）
        val videoUploadId = field(resp.bodyAsText(), "uploadId")
        assertEquals(
            HttpStatusCode.NoContent,
            client.delete("/api/uploads/$videoUploadId") { header(HttpHeaders.Authorization, auth) }.status,
        )

        // ---- 2. 分块：先传第 0 块 ----
        suspend fun putChunk(index: Int, bytes: ByteArray): HttpResponse = client.put("/api/uploads/$uploadId/chunks/$index") {
            header(HttpHeaders.Authorization, auth)
            setBody(bytes)
        }

        resp = putChunk(0, payload.copyOfRange(0, CHUNK_SIZE))
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals(CHUNK_SIZE.toLong(), longField(resp.bodyAsText(), "receivedBytes"))

        // 同 offset 重写幂等
        resp = putChunk(0, payload.copyOfRange(0, CHUNK_SIZE))
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals(CHUNK_SIZE.toLong(), longField(resp.bodyAsText(), "receivedBytes"))

        // 续传视角：重放签发应看到已收字节
        resp = client.post("/api/uploads") {
            header(HttpHeaders.Authorization, auth)
            header("Idempotency-Key", idempotencyKey)
            setBody(issueBody)
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals(CHUNK_SIZE.toLong(), longField(resp.bodyAsText(), "receivedBytes"))

        // 未收齐就 complete → 409 INCOMPLETE
        resp = client.post("/api/uploads/$uploadId/complete") { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.Conflict, resp.status)
        assertEquals("INCOMPLETE", resp.errorCode())

        // 错误块长 → 400 CHUNK_SIZE_MISMATCH
        resp = putChunk(1, ByteArray(1234))
        assertEquals(HttpStatusCode.BadRequest, resp.status)
        assertEquals("CHUNK_SIZE_MISMATCH", resp.errorCode())

        // 越界 index → 400
        resp = putChunk(99, ByteArray(10))
        assertEquals(HttpStatusCode.BadRequest, resp.status)
        assertEquals("INVALID_REQUEST", resp.errorCode())

        // ---- 3. 传完剩余块 ----
        resp = putChunk(1, payload.copyOfRange(CHUNK_SIZE, 2 * CHUNK_SIZE))
        assertEquals(HttpStatusCode.OK, resp.status)
        resp = putChunk(2, payload.copyOfRange(2 * CHUNK_SIZE, payloadSize.toInt()))
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals(payloadSize, longField(resp.bodyAsText(), "receivedBytes"))

        // ---- 4. complete → 入库 ----
        resp = client.post("/api/uploads/$uploadId/complete") { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.OK, resp.status)
        val completeText = resp.bodyAsText()
        assertEquals(false, completeText.contains("wrappedKey"), "complete 响应不应暴露 wrappedKey")
        val mediaId = field(completeText, "id")
        assertEquals(payloadSize, longField(completeText, "payloadSize"))

        // 幂等：再次 complete 返回同一媒体
        resp = client.post("/api/uploads/$uploadId/complete") { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals(mediaId, field(resp.bodyAsText(), "id"))

        // ---- 5. 全链路解密比对 ----
        val headerBytes = client.get("/api/files/$mediaId/header") { header(HttpHeaders.Authorization, auth) }.body<ByteArray>()
        val envelope = Base64.getDecoder().decode(
            field(client.get("/api/files/$mediaId/key") { header(HttpHeaders.Authorization, auth) }.bodyAsText(), "envelope"),
        )
        val info = EavConstants.hpkeInfo(EavReader.parsePrefix(headerBytes).fileUuid)
        val contentKey = Hpke.openEnvelope(envelope, info, aad = info, decap = { enc -> Hpke.decapSoftware(sk, enc) })
        val ciphertext = client.get("/api/files/$mediaId/data") { header(HttpHeaders.Authorization, auth) }.body<ByteArray>()
        val header = EavReader.parseAndVerify(headerBytes, contentKey)
        val plaintexts = EavReader.decryptAll(header, contentKey, ciphertext)
        assertEquals(1, plaintexts.size)
        assertContentEquals(payload, plaintexts[0])

        // ---- 6. 取消与清理 ----
        val (_, abortIdResp) = client.post("/api/uploads") {
            header(HttpHeaders.Authorization, auth)
            header("Idempotency-Key", UUID.randomUUID().toString())
            setBody(TextContent("""{"filename":"gone.bin","size":5000,"kind":"image"}""", ContentType.Application.Json))
        }.let { it.status to field(it.bodyAsText(), "uploadId") }
        resp = client.delete("/api/uploads/$abortIdResp") { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.NoContent, resp.status)
        resp = client.get("/api/uploads/$abortIdResp") { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.NotFound, resp.status)

        // 已完成的会话不能取消
        resp = client.delete("/api/uploads/$uploadId") { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.Conflict, resp.status)

        // 暂存文件已清理（READY 后 .part 删除）
        val stagingLeft = dataDir.resolve("uploads").listFiles()?.any { it.name.endsWith(".part") } ?: false
        assertEquals(false, stagingLeft)

        // 媒体库里应有 1 条记录
        val library = client.get("/api/library") { header(HttpHeaders.Authorization, auth) }.bodyAsText()
        assertEquals(1, json.parseToJsonElement(library).jsonObject.getValue("items").toString().split("\"id\"").size - 1)
    }

    /** 纯单元级：注入可控时钟验证 24h 租约过期与过期重建语义。 */
    @Test
    fun expiredSessionIsRejected() {
        val dataDir = kotlin.io.path.createTempDirectory("eav-upload-expiry").toFile()
        val service = MediaService(dataDir, "pw")
        var clock = 1_000_000L
        val uploads = UploadService(
            UploadRepository(dataDir),
            service,
            service::requireAuth,
            UploadService.DEFAULT_MAX_UPLOAD_BYTES,
            now = { clock },
        )
        val (record, _) = uploads.issue(UUID.randomUUID().toString(), "a.png", "image", 100)
        clock += 25 * 60 * 60 * 1000L // 越过 24h 租约
        val failure = runCatching { uploads.status(record.id) }.exceptionOrNull()
        assertTrue(failure is UploadFailure)
        assertEquals("UPLOAD_EXPIRED", failure.code)
        // 过期后用同键重新签发 → 新会话（旧会话在签发时被清理重建）
        val (recreated, created) = uploads.issue(record.idempotencyKey, "a.png", "image", 100)
        assertTrue(created)
        assertNotEquals(record.id, recreated.id)
    }
}
