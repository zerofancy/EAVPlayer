package dev.eav.server

import dev.eav.core.format.CoverInput
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.PartData
import io.ktor.server.application.Application
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.toByteArray
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import java.io.RandomAccessFile
import java.util.Base64

@Serializable data class LoginRequest(val password: String)
@Serializable data class LoginResponse(val token: String)
@Serializable data class PubkeyRequest(val publicKey: String) // base64(X25519 raw 32B)
@Serializable data class PubkeyResponse(val publicKey: String)
@Serializable data class KeyResponse(val envelope: String)    // base64(enc(32) || ct(48))
@Serializable data class LibraryResponse(val items: List<MediaItemDto>)

private val HOME_HTML = """
<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>EAVPlayer · 技术验证 demo</title>
<style>
  body { font-family: system-ui, "PingFang SC", "Microsoft YaHei", sans-serif;
         max-width: 40rem; margin: 4rem auto; padding: 0 1.5rem; color: #222; line-height: 1.7; }
  h1 { font-size: 1.5rem; }
  .tag { display: inline-block; background: #fff3cd; border: 1px solid #ffecb5; color: #8a6d3b;
         border-radius: 999px; padding: .15rem .7rem; font-size: .85rem; }
  code { background: #f4f4f4; padding: .1rem .35rem; border-radius: 4px; font-size: .9em; }
  a { color: #0969da; }
  footer { margin-top: 2.5rem; font-size: .85rem; color: #777; border-top: 1px solid #eee; padding-top: 1rem; }
</style>
</head>
<body>
  <h1>EAVPlayer <span class="tag">技术验证 demo</span></h1>
  <p>私有云加密媒体播放器（CS 架构学习项目）：私有 EAV 容器 + AES-256-GCM 分块加密
     + HPKE/X25519 密钥分发。</p>
  <p>API 入口：<code>/api</code>（登录、媒体库、header / key / data），
     接口说明见仓库中的 <code>docs/EAV-SPEC-v0.md</code>。</p>
  <p>源码：<a href="https://github.com/zerofancy/EAVPlayer" target="_blank" rel="noopener">
     github.com/zerofancy/EAVPlayer</a></p>
  <footer>本服务仅用于技术验证，请勿存放敏感内容。</footer>
</body>
</html>
""".trimIndent()

fun Application.apiRouting(service: MediaService) = routing {
    get("/") {
        call.respondText(HOME_HTML, ContentType.Text.Html)
    }

    route("/api") {
        post("/auth/login") {
            val req = call.receive<LoginRequest>()
            call.respond(LoginResponse(service.login(req.password)))
        }

        put("/me/pubkey") {
            service.requireAuth(call.request.headers["Authorization"])
            val req = call.receive<PubkeyRequest>()
            val raw = try {
                Base64.getDecoder().decode(req.publicKey)
            } catch (e: IllegalArgumentException) {
                throw BadRequestException("publicKey must be base64")
            }
            service.putPubkey(raw)
            call.respond(PubkeyResponse(req.publicKey))
        }

        get("/me/pubkey") {
            service.requireAuth(call.request.headers["Authorization"])
            call.respond(PubkeyResponse(Base64.getEncoder().encodeToString(service.getPubkey())))
        }

        get("/library") {
            service.requireAuth(call.request.headers["Authorization"])
            call.respond(LibraryResponse(service.library().map { it.toPublicDto() }))
        }

        post("/ingest") {
            service.requireAuth(call.request.headers["Authorization"])
            var title = ""
            var kind = "image"
            var payload: ByteArray? = null
            var coverBytes: ByteArray? = null
            val multipart = call.receiveMultipart()
            while (true) {
                val part = multipart.readPart() ?: break
                when (part) {
                    is PartData.FormItem -> when (part.name) {
                        "title" -> title = part.value
                        "kind" -> kind = part.value
                        else -> Unit
                    }
                    is PartData.FileItem -> {
                        val bytes = part.provider().toByteArray()
                        if (part.name == "cover") coverBytes = bytes else payload = bytes
                    }
                    is PartData.BinaryItem -> {
                        val bytes = part.provider().readByteArray()
                        if (part.name == "cover") coverBytes = bytes else payload = bytes
                    }
                    is PartData.BinaryChannelItem -> {
                        val bytes = part.provider().toByteArray()
                        if (part.name == "cover") coverBytes = bytes else payload = bytes
                    }
                }
                part.release()
            }
            val bytes = payload ?: throw BadRequestException("missing file part")
            val cover = coverBytes?.takeIf { it.isNotEmpty() }?.let { CoverInput(it) }
            call.respond(HttpStatusCode.Created, service.ingestBlob(title, kind, bytes, cover).toPublicDto())
        }

        get("/files/{id}/header") {
            service.requireAuth(call.request.headers["Authorization"])
            val id = call.parameters["id"] ?: throw BadRequestException("missing id")
            call.respondBytes(
                service.headerBytes(id),
                ContentType.parse("application/octet-stream"),
                HttpStatusCode.OK,
            )
        }

        get("/files/{id}/key") {
            service.requireAuth(call.request.headers["Authorization"])
            val id = call.parameters["id"] ?: throw BadRequestException("missing id")
            call.respond(KeyResponse(Base64.getEncoder().encodeToString(service.keyEnvelope(id))))
        }

        get("/files/{id}/data") {
            service.requireAuth(call.request.headers["Authorization"])
            val id = call.parameters["id"] ?: throw BadRequestException("missing id")
            val slice = service.readData(id, call.request.headers["Range"])
            call.response.header("Accept-Ranges", "bytes")
            slice.contentRange?.let { call.response.header("Content-Range", it) }
            call.respond(FileSliceContent(slice))
        }

        get("/files/{id}/cover") {
            service.requireAuth(call.request.headers["Authorization"])
            val id = call.parameters["id"] ?: throw BadRequestException("missing id")
            val (bytes, mime) = service.coverBytes(id)
            call.response.header("X-Eav-Cover-Mime", mime.mimeType)
            call.respondBytes(
                bytes,
                ContentType.Application.OctetStream,
                HttpStatusCode.OK,
            )
        }

        get("/files/{id}/preview") {
            service.requireAuth(call.request.headers["Authorization"])
            val id = call.parameters["id"] ?: throw BadRequestException("missing id")
            val file = service.previewFile(id)
            call.respond(
                FileSliceContent(
                    MediaService.DataSlice(file, 0L, file.length(), HttpStatusCode.OK, null),
                ),
            )
        }
    }
}

private const val STREAM_BUFFER_SIZE = 64 * 1024

/** 按固定 64 KiB 缓冲流式写出文件片段，避免大文件或大 Range 导致服务端内存暴涨。 */
private class FileSliceContent(private val slice: MediaService.DataSlice) : OutgoingContent.WriteChannelContent() {
    override val contentType: ContentType = ContentType.Application.OctetStream
    override val status: HttpStatusCode = slice.status
    override val contentLength: Long = slice.length

    override suspend fun writeTo(channel: ByteWriteChannel) {
        if (slice.length <= 0L) return
        withContext(Dispatchers.IO) {
            RandomAccessFile(slice.file, "r").use { raf ->
                raf.seek(slice.start)
                val buf = ByteArray(STREAM_BUFFER_SIZE)
                var remaining = slice.length
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = raf.read(buf, 0, toRead)
                    if (n <= 0) break
                    channel.writeFully(buf, 0, n)
                    remaining -= n
                }
            }
        }
    }
}
