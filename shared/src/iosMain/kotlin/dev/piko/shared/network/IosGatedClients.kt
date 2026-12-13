package dev.piko.shared.network

import dev.piko.shared.data.GatedHttpClients
import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.installViewOnlyGate
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout

/**
 * 看片版交给 SDK 的客户端，参数与 SDK 在苹果平台自建的两个一致，多装一道只看闸门。
 *
 * 读文件的也装：上传走的是它。不装 ContentNegotiation 与 HttpRequestRetry，SDK 自己解析、自己重试。
 */
fun createIosGatedClients(gate: ViewOnlyGate): GatedHttpClients = GatedHttpClients(
    api = HttpClient(Darwin) {
        engine {
            configureSession { setHTTPMaximumConnectionsPerHost(64L) }
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000L
            requestTimeoutMillis = 60_000L
            socketTimeoutMillis = 30_000L
        }
        expectSuccess = false
        installViewOnlyGate(gate)
    },
    cdn = HttpClient(Darwin) {
        engine {
            configureSession {
                setHTTPMaximumConnectionsPerHost(32L)
                setHTTPShouldUsePipelining(false)
            }
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000L
            requestTimeoutMillis = Long.MAX_VALUE
            socketTimeoutMillis = 60_000L
        }
        expectSuccess = false
        installViewOnlyGate(gate)
    },
)
