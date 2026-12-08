package dev.piko.shared.network

import dev.piko.shared.data.GatedHttpClients
import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.installViewOnlyGate
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.plugins.HttpTimeout

/**
 * 看片版在桌面和安卓上交给 SDK 的两个客户端，都装只看闸门；读文件的也装，上传走的是它。
 *
 * 引擎由入口给：桌面和安卓都是 OkHttp，这个模块不依赖它。超时与 SDK 自建的一致。
 * AI 字幕的 WebSocket 由 SDK 从 [api] 派生，闸门跟着过去。
 */
fun <T : HttpClientEngineConfig> createJvmGatedClients(
    gate: ViewOnlyGate,
    engine: HttpClientEngineFactory<T>,
    api: HttpClientConfig<T>.() -> Unit = {},
    cdn: HttpClientConfig<T>.() -> Unit = {},
): GatedHttpClients = GatedHttpClients(
    api = HttpClient(engine) {
        api()
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000L
            requestTimeoutMillis = 60_000L
            socketTimeoutMillis = 30_000L
        }
        expectSuccess = false
        installViewOnlyGate(gate)
    },
    cdn = HttpClient(engine) {
        cdn()
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000L
            requestTimeoutMillis = Long.MAX_VALUE
            socketTimeoutMillis = 60_000L
        }
        expectSuccess = false
        installViewOnlyGate(gate)
    },
)
