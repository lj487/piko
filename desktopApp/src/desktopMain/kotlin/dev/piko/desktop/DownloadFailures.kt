package dev.piko.desktop

import io.github.nihildigit.pikpak.PikPakException

/** Only fixed diagnostic codes cross the local bridge; never include raw URLs, paths or credentials. */
internal object DownloadFailures {
    data class Info(val category: String, val code: String)

    private val known = mapOf(
        "captcha_invalid" to "auth", "unauthenticated" to "auth",
        "forbidden" to "auth", "not_signed_in" to "auth",
        "quota_exceeded" to "quota", "rate_limited" to "rate_limit",
        "server_unavailable" to "server_busy", "body_stall" to "transport_stall",
        "disk_full" to "disk", "access_denied" to "disk",
        "dns_resolution" to "network", "network_unreachable" to "network",
        "timeout" to "network", "connection" to "network",
        "invalid_range" to "verification", "checksum" to "verification",
        "unknown" to "failed",
    )

    fun fromCode(code: String?): Info? = code?.let { key -> known[key]?.let { Info(it, key) } }

    fun fromThrowable(error: Throwable): Info {
        val chain = generateSequence(error) { it.cause }.take(8).toList()
        val description = chain.joinToString("\n") { cause ->
            val api = cause as? PikPakException
            listOfNotNull(cause::class.simpleName, cause.message,
                api?.errorMessage, api?.httpStatus?.let { "HTTP $it" }).joinToString(" ")
        }
        return classify(description)
    }

    fun classify(message: String?): Info {
        val value = message.orEmpty().lowercase()
        fun has(pattern: String) = Regex(pattern).containsMatchIn(value)
        fun http(code: Int) = has("""(?:\bhttp(?:status)?\s*[=: ]\s*|\bstatus(?: code)?\s*[=: ]\s*|\bhttp/[0-9](?:\.[0-9])?\s+)$code\b""") || value.trim() == code.toString()
        val code = when {
            has("captcha_invalid|captcha.*(invalid|required)|验证码|人机验证") -> "captcha_invalid"
            has("unauthenticated|unauthori[sz]ed|登录过期|登录失效|授权失败|re-login") || http(401) -> "unauthenticated"
            has("not signed in|未登录") -> "not_signed_in"
            has("quota|traffic limit|流量.*(不足|耗尽|限制)|配额|space_not_enough") -> "quota_exceeded"
            has("too many requests|rate.limit|请求过于频繁") || http(429) -> "rate_limited"
            has("forbidden") || http(403) -> "forbidden"
            http(503) || has("service unavailable|server_unavailable") -> "server_unavailable"
            has("body[ _-]?stall|response body stalled|body read stall") -> "body_stall"
            has("no space|disk full|enospc|磁盘空间") -> "disk_full"
            has("accessdeniedexception|access is denied|permission denied|eacces|拒绝访问") -> "access_denied"
            has("invalid range|range not satisfiable") || http(416) -> "invalid_range"
            has("checksum|crc mismatch|gcid mismatch|hash mismatch|指纹不一致") -> "checksum"
            has("unable to resolve host|unknownhostexception|name or service not known|temporary failure in name resolution|no such host") -> "dns_resolution"
            has("network is unreachable|no route to host|network unreachable") -> "network_unreachable"
            has("timeout|timed out|超时") -> "timeout"
            has("connection reset|connection refused|connection closed|broken pipe|unknownhostexception|connectexception|socketexception|network|网络") -> "connection"
            else -> "unknown"
        }
        return checkNotNull(fromCode(code))
    }
}
