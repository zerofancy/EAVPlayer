package dev.eav.server

import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.routing
import dev.eav.server.upload.UploadFailure
import dev.eav.server.upload.UploadRepository
import dev.eav.server.upload.uploadRoutes
import dev.eav.server.upload.UploadService
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.Json
import org.slf4j.event.Level

fun main() {
    val port = System.getenv("EAV_PORT")?.toIntOrNull() ?: 8080
    val dataDir = System.getenv("EAV_DATA_DIR") ?: "data"
    val password = System.getenv("EAV_PASSWORD") ?: "changeme"
    val maxUpload = System.getenv("EAV_MAX_UPLOAD_BYTES")?.toLongOrNull()
        ?: UploadService.DEFAULT_MAX_UPLOAD_BYTES

    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        apiModule(MediaService(java.io.File(dataDir), password), maxUpload)
    }.start(wait = true)
}

/**
 * API 模块。测试里用 [apiModule] 的 service 参数注入临时目录。
 */
fun Application.apiModule(service: MediaService, maxUploadBytes: Long = UploadService.DEFAULT_MAX_UPLOAD_BYTES) {
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; prettyPrint = false })
    }
    install(CORS) { anyHost() } // 自用局域网服务，开发阶段放开
    install(CallLogging) { level = Level.INFO }
    install(StatusPages) {
        exception<UploadFailure> { call, cause ->
            cause.retryAfter?.let { call.response.header(HttpHeaders.RetryAfter, it.toString()) }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val json = buildJsonObject {
                putJsonObject("error") {
                    put("code", cause.code)
                    put("message", cause.message ?: "")
                    put("retryable", cause.retryable)
                }
            }
            call.respondText(json.toString(), ContentType.Application.Json, HttpStatusCode.fromValue(cause.status))
        }
        exception<ApiException> { call, cause ->
            call.respondText(cause.message ?: "error", status = cause.status)
        }
        exception<Throwable> { call, cause ->
            call.respondText("internal error: ${cause.message}", status = HttpStatusCode.InternalServerError)
        }
    }
    val uploads = UploadService(
        UploadRepository(service.dataDir),
        service,
        service::requireAuth,
        maxUploadBytes,
    )
    routing {
        apiRouting(service)
        uploadRoutes(uploads)
    }
}

open class ApiException(val status: HttpStatusCode, message: String) : Exception(message)
class UnauthorizedException(message: String = "unauthorized") : ApiException(HttpStatusCode.Unauthorized, message)
class NotFoundException(message: String) : ApiException(HttpStatusCode.NotFound, message)
class BadRequestException(message: String) : ApiException(HttpStatusCode.BadRequest, message)
