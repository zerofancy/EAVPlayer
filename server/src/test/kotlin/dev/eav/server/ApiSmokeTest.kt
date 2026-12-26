package dev.eav.server

import dev.eav.core.EavConstants
import dev.eav.core.toHex
import dev.eav.core.crypto.Hpke
import dev.eav.core.format.EavReader
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.call.body
import io.ktor.client.request.forms.append
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.Test

/**
 * 端到端冒烟测试：登录 → 注册公钥 → 入库 → 取头/取密钥/取数据 →
 * HPKE 解封 content key → 校验头 MAC → 解密 chunk → 与原文比对 → Range 校验。
 * 这条链路覆盖了方案里全部密码学组件的协同。
 */
class ApiSmokeTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    private fun tokenOf(text: String): String =
        json.parseToJsonElement(text).jsonObject.getValue("token").jsonPrimitive.content

    @Test
    fun fullCryptoFlow() = testApplication {
        val dataDir = kotlin.io.path.createTempDirectory("eav-test").toFile()
        val service = MediaService(dataDir, "pw123")
        application { apiModule(service) }

        // ---- 1. 登录 ----
        var resp = client.post("/api/auth/login") {
            setBody(TextContent("""{"password":"pw123"}""", ContentType.Application.Json))
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val token = tokenOf(resp.bodyAsText())

        // 错误口令 → 401
        resp = client.post("/api/auth/login") {
            setBody(TextContent("""{"password":"wrong"}""", ContentType.Application.Json))
        }
        assertEquals(HttpStatusCode.Unauthorized, resp.status)

        // ---- 2. 生成设备密钥并注册公钥 ----
        val (sk, pk) = Hpke.generateX25519KeyPair()
        resp = client.put("/api/me/pubkey") {
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(TextContent("""{"publicKey":"${Base64.getEncoder().encodeToString(pk)}"}""", ContentType.Application.Json))
        }
        assertEquals(HttpStatusCode.OK, resp.status)

        // ---- 3. 入库一张“图片”（200 KiB，跨过服务端 64 KiB 流式写出缓冲）----
        val payload = ByteArray(200_000).also { random.nextBytes(it) }
        resp = client.post("/api/ingest") {
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("title", "测试图片")
                        append("kind", "image")
                        append("file", "test.png", ContentType.Image.PNG, payload.size.toLong()) {
                            write(payload)
                        }
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.Created, resp.status)
        val ingestText = resp.bodyAsText()
        assertEquals(false, ingestText.contains("wrappedKey"), "ingest 响应不应暴露 wrappedKey")
        val id = json.parseToJsonElement(ingestText).jsonObject.getValue("id").jsonPrimitive.content

        // ---- 4. 未带 token → 401 ----
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/library").status)

        // ---- 5. 媒体库 ----
        resp = client.get("/api/library") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, resp.status)
        val libraryText = resp.bodyAsText()
        assertEquals(false, libraryText.contains("wrappedKey"), "library 响应不应暴露 wrappedKey")
        val items = json.parseToJsonElement(libraryText).jsonObject.getValue("items")
        assertEquals(1, items.toString().split("\"id\"").size - 1)

        // ---- 6. 明文头 ----
        resp = client.get("/api/files/$id/header") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, resp.status)
        val headerBytes = resp.body<ByteArray>()
        val prefix = EavReader.parsePrefix(headerBytes)
        assertEquals(EavConstants.PREFIX_SIZE + 20 + EavConstants.MAC_SIZE, prefix.headerSize) // prefix + 1 chunk entry + MAC
        assertEquals(id, prefix.fileUuid.toHex())

        // ---- 7. HPKE 密钥信封 ----
        resp = client.get("/api/files/$id/key") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, resp.status)
        val envelope = Base64.getDecoder().decode(
            json.parseToJsonElement(resp.bodyAsText()).jsonObject.getValue("envelope").jsonPrimitive.content,
        )
        assertEquals(32 + 32 + 16, envelope.size)
        val info = EavConstants.hpkeInfo(prefix.fileUuid)
        val contentKey = Hpke.openEnvelope(envelope, info, aad = info, decap = { enc -> Hpke.decapSoftware(sk, enc) })
        assertEquals(32, contentKey.size)

        // 用错误私钥解同一个信封必须失败（HPKE 只认注册公钥对应的私钥）
        val (otherSk, otherPk) = Hpke.generateX25519KeyPair()
        assertNotEquals(pk.toList(), otherPk.toList())
        kotlin.test.assertFailsWith<javax.crypto.AEADBadTagException> {
            Hpke.openEnvelope(envelope, info, aad = info, decap = { enc -> Hpke.decapSoftware(otherSk, enc) })
        }

        // ---- 8. 密文数据 + 解密比对 ----
        resp = client.get("/api/files/$id/data") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals("bytes", resp.headers[HttpHeaders.AcceptRanges])
        val ciphertext = resp.body<ByteArray>()
        assertEquals(ciphertext.size.toString(), resp.headers[HttpHeaders.ContentLength])
        val header = EavReader.parseAndVerify(headerBytes, contentKey) // 头 MAC 校验
        val plaintexts = EavReader.decryptAll(header, contentKey, ciphertext)
        assertEquals(1, plaintexts.size)
        assertContentEquals(payload, plaintexts[0])

        // ---- 9. Range 请求（含跨 64 KiB 缓冲区间 + 开放尾部区间）----
        resp = client.get("/api/files/$id/data") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Range, "bytes=100-150099")
        }
        assertEquals(HttpStatusCode.PartialContent, resp.status)
        assertEquals("bytes 100-150099/${ciphertext.size}", resp.headers[HttpHeaders.ContentRange])
        assertEquals("150000", resp.headers[HttpHeaders.ContentLength])
        val slice = resp.body<ByteArray>()
        assertContentEquals(ciphertext.copyOfRange(100, 150_100), slice)

        // 开放尾部 Range
        val tailStart = ciphertext.size - 1024
        resp = client.get("/api/files/$id/data") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Range, "bytes=$tailStart-")
        }
        assertEquals(HttpStatusCode.PartialContent, resp.status)
        assertEquals("bytes $tailStart-${ciphertext.size - 1}/${ciphertext.size}", resp.headers[HttpHeaders.ContentRange])
        assertContentEquals(ciphertext.copyOfRange(tailStart, ciphertext.size), resp.body<ByteArray>())

        // 越界 Range → 416
        resp = client.get("/api/files/$id/data") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Range, "bytes=999999999-")
        }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, resp.status)

        // 非法 Range → 400
        resp = client.get("/api/files/$id/data") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Range, "bytes=99999999999999999999999999-")
        }
        assertEquals(HttpStatusCode.BadRequest, resp.status)
    }
}

/** 便于在 formData 中引用（ktor Headers 构建器）。 */
private typealias Headers = io.ktor.http.Headers
