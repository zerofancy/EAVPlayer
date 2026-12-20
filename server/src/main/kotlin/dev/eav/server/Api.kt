package dev.eav.server

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.http.content.PartData
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.toByteArray
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import java.util.Base64

@Serializable data class LoginRequest(val password: String)
@Serializable data class LoginResponse(val token: String)
@Serializable data class PubkeyRequest(val publicKey: String) // base64(X25519 raw 32B)
@Serializable data class PubkeyResponse(val publicKey: String)
@Serializable data class KeyResponse(val envelope: String)    // base64(enc(32) || ct(48))
@Serializable data class LibraryResponse(val items: List<MediaEntry>)

fun Application.apiRouting(service: MediaService) = routing {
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
            call.respond(LibraryResponse(service.library()))
        }

        post("/ingest") {
            service.requireAuth(call.request.headers["Authorization"])
            var title = ""
            var kind = "image"
            var payload: ByteArray? = null
            val multipart = call.receiveMultipart()
            while (true) {
                val part = multipart.readPart() ?: break
                when (part) {
                    is PartData.FormItem -> when (part.name) {
                        "title" -> title = part.value
                        "kind" -> kind = part.value
                        else -> Unit
                    }
                    is PartData.FileItem -> payload = part.provider().toByteArray()
                    is PartData.BinaryItem -> payload = part.provider().readByteArray()
                    is PartData.BinaryChannelItem -> payload = part.provider().toByteArray()
                    else -> Unit
                }
                part.dispose()
            }
            val bytes = payload ?: throw BadRequestException("missing file part")
            call.respond(HttpStatusCode.Created, service.ingestBlob(title, kind, bytes))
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
            call.respondBytes(slice.bytes, ContentType.parse("application/octet-stream"), slice.status)
        }
    }
}
