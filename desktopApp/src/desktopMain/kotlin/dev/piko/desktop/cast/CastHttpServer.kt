package dev.piko.desktop.cast

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.CharacterCodingException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

internal interface CastPlayer {
    suspend fun open(fileId: String, positionMillis: Long, checkSession: () -> Unit): JsonObject
    suspend fun status(checkSession: () -> Unit): JsonObject
    suspend fun control(action: String, playbackId: String, positionMillis: Long?, checkSession: () -> Unit): JsonObject
}

internal fun castJson(block: JsonObjectBuilder.() -> Unit) = buildJsonObject(block)

internal class CastHttpServer(
    private val deviceName: String,
    private val deviceId: String,
    private val pairing: CastPairing,
    private val player: CastPlayer,
    private val signedIn: () -> Boolean,
    address: InetAddress = InetAddress.getByName("0.0.0.0"),
) : AutoCloseable {
    private val commands = Mutex()
    private val workers = ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, ArrayBlockingQueue(16), { task ->
        Thread(task, "Piko-Cast-HTTP").apply { isDaemon = true }
    }, ThreadPoolExecutor.AbortPolicy())
    private val server: HttpServer
    val port: Int get() = server.address.port

    init {
        // JDK HTTP server otherwise allows a partial request to hold a worker indefinitely.
        System.setProperty("sun.net.httpserver.maxReqTime", "10")
        System.setProperty("sun.net.httpserver.maxRspTime", "25")
        server = HttpServer.create(InetSocketAddress(address, 0), 16)
        server.executor = workers
        server.createContext("/", ::handle)
        server.start()
    }

    private fun handle(exchange: HttpExchange) = exchange.use { request ->
        try {
            if (!isLanAddress(request.remoteAddress.address)) throw CastFailure(403, "lan_only")
            // Browser pages cannot pair or control a receiver, including via DNS rebinding.
            if (request.requestHeaders.containsKey("Origin") || request.requestHeaders.containsKey("Sec-Fetch-Site")) {
                throw CastFailure(403, "browser_not_allowed")
            }
            if (request.requestURI.rawQuery != null) throw CastFailure(400, "invalid_request")
            val path = request.requestURI.rawPath
            val method = when (path) {
                "/v1/info", "/v1/status" -> "GET"
                "/v1/pairing/request", "/v1/pair", "/v1/play", "/v1/pause", "/v1/resume", "/v1/seek", "/v1/disconnect" -> "POST"
                else -> throw CastFailure(404, "not_found")
            }
            if (request.requestMethod != method) {
                request.responseHeaders.set("Allow", method)
                throw CastFailure(405, "method_not_allowed")
            }
            val public = path in setOf("/v1/info", "/v1/pairing/request", "/v1/pair")
            val grant = if (public) null else pairing.authorize(request.requestHeaders.getFirst("Authorization"))
            val body = if (method == "POST") readBody(request) else JsonObject(emptyMap())
            var responseStatus = 200
            val result = runBlocking {
                withTimeout(20_000) {
                    commands.withLock {
                        grant?.let(pairing::check)
                        when (path) {
                            "/v1/info" -> castJson {
                                put("protocolVersion", 1); put("deviceId", deviceId); put("name", deviceName)
                                put("signedIn", signedIn()); put("pairing", "one-time-code")
                            }
                            "/v1/pairing/request" -> {
                                val pending = pairing.request()
                                responseStatus = 202
                                castJson { put("expiresAt", pending.expiresAt) }
                            }
                            "/v1/pair" -> {
                                val code = body.string("code")
                                if (!Regex("[0-9]{6}").matches(code)) throw CastFailure(400, "invalid_code_format")
                                val paired = pairing.pair(code)
                                castJson { put("token", paired.token); put("expiresAt", paired.expiresAt) }
                            }
                            "/v1/play" -> {
                                val id = body.string("fileId")
                                if (!Regex("[A-Za-z0-9_-]{1,128}").matches(id)) throw CastFailure(400, "invalid_file_id")
                                val position = body.position("positionMillis")
                                responseStatus = 202
                                player.open(id, position) { pairing.check(grant!!) }
                            }
                            "/v1/status" -> player.status { pairing.check(grant!!) }
                            "/v1/disconnect" -> {
                                pairing.reset()
                                castJson { put("disconnected", true) }
                            }
                            else -> player.control(path.substringAfterLast('/'), body.string("playbackId"),
                                if (path == "/v1/seek") body.position("positionMillis") else null) { pairing.check(grant!!) }
                        }
                    }
                }
            }
            respond(request, responseStatus, result)
        } catch (failure: CastFailure) {
            respond(request, failure.status, castJson { put("error", failure.code) })
        } catch (_: TimeoutCancellationException) {
            respond(request, 504, castJson { put("error", "receiver_timeout") })
        } catch (_: Exception) {
            // Cloud errors can contain signed URLs or tokens. Never return exception messages.
            respond(request, 500, castJson { put("error", "receiver_error") })
        }
    }

    private fun readBody(request: HttpExchange): JsonObject {
        if (request.requestHeaders.getFirst("Content-Type")?.substringBefore(';')?.trim()?.lowercase() != "application/json") {
            throw CastFailure(415, "json_required")
        }
        val length = request.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
        if (length != null && length > 4096) throw CastFailure(413, "body_too_large")
        val bytes = request.requestBody.readNBytes(4097)
        if (bytes.size > 4096) throw CastFailure(413, "body_too_large")
        return try {
            Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
                ?: throw CastFailure(400, "invalid_json")
        } catch (_: IllegalArgumentException) {
            throw CastFailure(400, "invalid_json")
        } catch (_: CharacterCodingException) {
            throw CastFailure(400, "invalid_json")
        }
    }

    private fun respond(request: HttpExchange, status: Int, body: JsonObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        request.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        request.responseHeaders.set("Cache-Control", "no-store")
        request.responseHeaders.set("Connection", "close")
        try {
            request.sendResponseHeaders(status, bytes.size.toLong())
            request.responseBody.write(bytes)
        } catch (_: java.io.IOException) {
            // The peer may close while a command is being processed.
        }
    }

    override fun close() {
        pairing.reset()
        server.stop(0)
        workers.shutdownNow()
    }
}

internal fun isLanAddress(address: InetAddress) = address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress

private fun JsonObject.string(key: String): String = (get(key) as? JsonPrimitive)
    ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it.length <= 128 }
    ?: throw CastFailure(400, "invalid_$key")

private fun JsonObject.position(key: String): Long = (get(key) as? JsonPrimitive)
    ?.takeUnless { it.isString }?.longOrNull?.takeIf { it in 0..604_800_000L }
    ?: throw CastFailure(400, "invalid_position")
