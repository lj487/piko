package dev.piko.desktop

import dev.piko.shared.download.DownloadPressurePolicy

/** Account-local monotonic cooldown. No automatic retry or alternate transport. */
internal class DesktopDownloadPressurePolicy(
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : DownloadPressurePolicy {
    private data class Hold(val until: Long, val strikes: Int, val last: Long, val code: String)
    private val lock = Any()
    private val holds = mutableMapOf<String, Hold>()

    override fun recordFailure(account: String, code: String?): String? {
        if (account.isBlank() || code !in setOf("server_unavailable", "rate_limited", "body_stall")) return null
        val reason = checkNotNull(code)
        return synchronized(lock) {
            val now = nowMillis()
            val old = holds[account]
            val strikes = if (old != null && now - old.last < 600_000L) (old.strikes + 1).coerceAtMost(4) else 1
            val delay = (60_000L * (1L shl (strikes - 1))).coerceAtMost(300_000L)
            holds[account] = Hold(maxOf(old?.until ?: now, now + delay), strikes, now, reason)
            reason
        }
    }

    override fun holdReason(account: String): String? = synchronized(lock) {
        holds[account]?.takeIf { nowMillis() < it.until }?.code
    }
}
