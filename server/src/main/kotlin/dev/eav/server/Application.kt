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
import io.ktor.server.response.respondText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import org.slf4j.event.Level

fun main() {
    val port = System.getenv("EAV_PORT")?.toIntOrNull() ?: 8080
    val dataDir = System.getenv("EAV_DATA_DIR") ?: "data"
    val password = System.getenv("EAV_PASSWORD") ?: "changeme"

    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        apiModule(MediaService(java.io.File(dataDir), password))
    }.start(wait = true)
}

/**
 * API 模块。测试里用 [apiModule] 的 service 参数注入临时目录。
 */
fun Application.apiModule(service: MediaService) {
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; prettyPrint = false })
    }
    install(CORS) { anyHost() } // 自用局域网服务，开发阶段放开
    install(CallLogging) { level = Level.INFO }
    install(StatusPages) {
        exception<ApiException> { call, cause ->
            call.respondText(cause.message ?: "error", status = cause.status)
        }
        exception<Throwable> { call, cause ->
            call.respondText("internal error: ${cause.message}", status = HttpStatusCode.InternalServerError)
        }
    }
    apiRouting(service)
}

open class ApiException(val status: HttpStatusCode, message: String) : Exception(message)
class UnauthorizedException(message: String = "unauthorized") : ApiException(HttpStatusCode.Unauthorized, message)
class NotFoundException(message: String) : ApiException(HttpStatusCode.NotFound, message)
class BadRequestException(message: String) : ApiException(HttpStatusCode.BadRequest, message)
