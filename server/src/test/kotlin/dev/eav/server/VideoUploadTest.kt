package dev.eav.server

import dev.eav.core.EavConstants
import dev.eav.core.crypto.Hpke
import dev.eav.core.format.EavCover
import dev.eav.core.format.EavPreviewPack
import dev.eav.core.format.EavReader
import dev.eav.core.format.SampleFraming
import dev.eav.core.mp4.Mp4Parser
import io.ktor.client.call.body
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
import org.junit.Assume.assumeTrue
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.Test

/**
 * M1c 服务端视频链路：ffmpeg 生成样例 → 会话上传 → complete remux 入库 →
 * 头/密钥/数据全链路解密 → 样本数与关键帧边界对账。
 */
class VideoUploadTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    private fun ffmpegAvailable(): Boolean = try {
        ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start().waitFor() == 0
    } catch (e: Exception) {
        false
    }

    private fun tokenOf(text: String): String =
        json.parseToJsonElement(text).jsonObject.getValue("token").jsonPrimitive.content

    private fun field(text: String, name: String): String =
        json.parseToJsonElement(text).jsonObject.getValue(name).jsonPrimitive.content

    private fun longField(text: String, name: String): Long =
        json.parseToJsonElement(text).jsonObject.getValue(name).jsonPrimitive.content.toLong()

    @Test
    fun uploadVideoRemuxAndVerify() = testApplication {
        assumeTrue("ffmpeg 不可用，跳过", ffmpegAvailable())
        val dir = kotlin.io.path.createTempDirectory("eav-video-test").toFile()
        val mp4 = File(dir, "v.mp4")
        ProcessBuilder(
            "ffmpeg", "-y", "-loglevel", "error",
            "-f", "lavfi", "-i", "testsrc2=duration=4:size=320x240:rate=24",
            "-f", "lavfi", "-i", "sine=frequency=440:duration=4",
            "-c:v", "libx264", "-preset", "ultrafast",
            "-g", "12", "-keyint_min", "12", "-sc_threshold", "0",
            "-c:a", "aac", "-ar", "48000", "-ac", "2",
            "-shortest", mp4.absolutePath,
        ).redirectErrorStream(true).let { p ->
            val proc = p.start()
            val out = proc.inputStream.readBytes().decodeToString()
            check(proc.waitFor() == 0) { "ffmpeg failed: $out" }
        }

        val doc = Mp4Parser.parse(mp4)
        val videoKeyframes = doc.video!!.samples.count { it.keyframe }

        val service = MediaService(File(dir, "data"), "pw123")
        application { apiModule(service) }

        // 登录 + 公钥
        var resp = client.post("/api/auth/login") {
            setBody(TextContent("""{"password":"pw123"}""", ContentType.Application.Json))
        }
        val auth = "Bearer " + tokenOf(resp.bodyAsText())
        val (sk, pk) = Hpke.generateX25519KeyPair()
        resp = client.put("/api/me/pubkey") {
            header(HttpHeaders.Authorization, auth)
            setBody(TextContent("""{"publicKey":"${Base64.getEncoder().encodeToString(pk)}"}""", ContentType.Application.Json))
        }
        assertEquals(HttpStatusCode.OK, resp.status)

        // 签发视频上传会话
        val payload = mp4.readBytes()
        resp = client.post("/api/uploads") {
            header(HttpHeaders.Authorization, auth)
            header("Idempotency-Key", UUID.randomUUID().toString())
            setBody(TextContent("""{"filename":"v.mp4","size":${payload.size},"kind":"video"}""", ContentType.Application.Json))
        }
        assertEquals(HttpStatusCode.Created, resp.status)
        val uploadId = field(resp.bodyAsText(), "uploadId")

        // 单块上传（样例 < 4MiB）
        resp = client.put("/api/uploads/$uploadId/chunks/0") {
            header(HttpHeaders.Authorization, auth)
            setBody(payload)
        }
        assertEquals(HttpStatusCode.OK, resp.status)

        // complete → remux 入库
        resp = client.post("/api/uploads/$uploadId/complete") { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals("video", field(resp.bodyAsText(), "kind"))
        assertEquals(payload.size.toLong(), longField(resp.bodyAsText(), "payloadSize"))
        val mediaId = field(resp.bodyAsText(), "id")

        // 头 + 密钥 + 数据全链路
        val headerBytes = client.get("/api/files/$mediaId/header") { header(HttpHeaders.Authorization, auth) }.body<ByteArray>()
        val envelope = Base64.getDecoder().decode(
            field(client.get("/api/files/$mediaId/key") { header(HttpHeaders.Authorization, auth) }.bodyAsText(), "envelope"),
        )
        val info = EavConstants.hpkeInfo(EavReader.parsePrefix(headerBytes).fileUuid)
        val contentKey = Hpke.openEnvelope(envelope, info, aad = info, decap = { enc -> Hpke.decapSoftware(sk, enc) })
        val ciphertext = client.get("/api/files/$mediaId/data") { header(HttpHeaders.Authorization, auth) }.body<ByteArray>()
        val header = EavReader.parseAndVerify(headerBytes, contentKey)

        // 结构对账
        assertEquals(2, header.tracks.size)
        val hVideo = header.tracks.first { it.trackId == 0 }
        assertEquals(dev.eav.core.format.Codec.H264, hVideo.codec)
        assertEquals(320, hVideo.width)
        assertEquals(240, hVideo.height)
        assertTrue(hVideo.csd.isNotEmpty() && hVideo.csd[0].toInt() == 0)
        assertEquals(videoKeyframes, header.chunks.size, "chunk 数应等于视频关键帧数")

        // 解密全部 chunk，样本总数与 MP4 解析一致；块 1..n 以视频关键帧起始
        val decrypted = EavReader.decryptAll(header, contentKey, ciphertext)
        var videoSamples = 0
        var audioSamples = 0
        for ((index, chunk) in decrypted.withIndex()) {
            val reader = SampleFraming.Reader(chunk)
            var first = true
            while (reader.hasNext()) {
                val s = reader.next()
                if (index > 0 && first) {
                    assertEquals(0, s.trackId)
                    assertTrue(s.keyframe, "chunk $index 首样本必须是视频关键帧")
                }
                first = false
                if (s.trackId == 0) videoSamples++ else audioSamples++
            }
        }
        assertEquals(doc.video!!.samples.size, videoSamples)
        assertEquals(doc.audio!!.samples.size, audioSamples)

        // M4：验证内嵌封面与独立进度预览图包
        assertTrue(header.hasCover, "视频入库应自动内嵌封面图")
        val coverResp = client.get("/api/files/$mediaId/cover") { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.OK, coverResp.status)
        val encCover = coverResp.body<ByteArray>()
        val coverEntry = header.cover!!
        assertEquals(coverEntry.size, encCover.size)
        val plainCover = EavCover.decrypt(contentKey, header.fileUuid, encCover)
        assertTrue(plainCover.size > 100 && plainCover[0] == 0xFF.toByte() && plainCover[1] == 0xD8.toByte(), "解密封面应为有效 JPEG")

        val previewResp = client.get("/api/files/$mediaId/preview") { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.OK, previewResp.status)
        val encPreview = previewResp.body<ByteArray>()
        val previewPack = EavPreviewPack.decrypt(contentKey, header.fileUuid, encPreview)
        assertTrue(previewPack.frames.size >= 2, "4 秒视频应至少生成 2 帧进度预览图，实际 ${previewPack.frames.size}")
        val midFrame = previewPack.findNearestFrameBytes(2_000_000L)!!
        assertTrue(midFrame.size > 100 && midFrame[0] == 0xFF.toByte() && midFrame[1] == 0xD8.toByte(), "预览帧应为有效 JPEG")
    }
}
