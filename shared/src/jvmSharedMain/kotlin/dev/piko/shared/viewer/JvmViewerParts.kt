package dev.piko.shared.viewer

import dev.piko.shared.auth.SecretVault
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText

/**
 * 看片版在 Windows 和安卓电视上查资料用的网络，和 iOS 的 IosViewerWeb 做一样的事。
 * 不带网盘的登录；万一请求的是网盘，照样过只看闸门。
 */
class JvmViewerWeb<T : HttpClientEngineConfig>(engine: HttpClientEngineFactory<T>, gate: ViewOnlyGate) : ViewerWeb {
    private val client = HttpClient(engine) {
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000L
            requestTimeoutMillis = 40_000L
        }
        installViewOnlyGate(gate)
    }

    /** 带密钥的不跟着跳转。 */
    private val keyed = HttpClient(engine) {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000L
            requestTimeoutMillis = 40_000L
        }
        installViewOnlyGate(gate)
    }

    private fun check(status: Int, wanted: Int = 200) {
        if (status != wanted) throw IllegalStateException("HTTP $status")
    }

    override suspend fun page(url: String): String {
        val response = client.get(url) { header("User-Agent", AGENT) }
        check(response.status.value)
        return response.bodyAsText()
    }

    override suspend fun part(url: String, start: Long, length: Int): ByteArray {
        val response = client.get(url) { header("Range", "bytes=$start-${start + length - 1}") }
        check(response.status.value, wanted = 206)
        return response.bodyAsBytes().also { if (it.size != length) throw IllegalStateException("short") }
    }

    override suspend fun picture(url: String): ByteArray {
        val response = client.get(url) { header("User-Agent", AGENT) }
        check(response.status.value)
        return response.bodyAsBytes().also { if (it.size > MAX_PICTURE) throw IllegalStateException("too large") }
    }

    override suspend fun ask(url: String, key: String, body: String): String {
        require(url == Tpdb.URL)
        val response = keyed.post(url) {
            header("ApiKey", key)
            header("Content-Type", "application/json")
            header("Accept", "application/json")
            setBody(body)
        }
        check(response.status.value)
        return response.bodyAsText()
    }

    private companion object {
        const val AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
        const val MAX_PICTURE = 8_000_000
    }
}

/** 查资料的密钥放系统的保管处，和 iOS 的钥匙串同一个用法。 */
class VaultViewerSecrets(private val vault: SecretVault) : ViewerSecrets {
    override fun read(name: String): String? = runCatching { vault.read("viewer-$name")?.decodeToString() }.getOrNull()

    override fun write(name: String, value: String) {
        runCatching { if (value.isEmpty()) vault.delete("viewer-$name") else vault.write("viewer-$name", value.encodeToByteArray()) }
    }
}
