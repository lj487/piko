package dev.piko.desktop

import dev.piko.shared.download.DownloadPressurePolicy

/** Account-local monotonic cooldown. No automatic retry or alternate transport. */
internal class DesktopDownloadPressurePolicy(
    override val automaticBridgeRecovery: Boolean = System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true),
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : DownloadPressurePolicy {
    private data class Hold(val until: Long, val strikes: Int, val last: Long, val code: String)
    private val lock = Any()
    private val holds = mutableMapOf<String, Hold>()
    private data class Probe(val key: String, val expires: Long)
    private val probes = mutableMapOf<String, Probe>()

    override fun recordFailure(account: String, code: String?): String? {
        if (account.isBlank() || code !in setOf("server_unavailable", "rate_limited", "body_stall")) return null
        val reason = checkNotNull(code)
        return synchronized(lock) {
            val now = nowMillis()
            val old = holds[account]
            val strikes = if (old != null && now - old.last < 600_000L) (old.strikes + 1).coerceAtMost(4) else 1
            val delay = (60_000L * (1L shl (strikes - 1))).coerceAtMost(300_000L)
            probes.remove(account)
            holds[account] = Hold(maxOf(old?.until ?: now, now + delay), strikes, now, reason)
            reason
        }
    }

    override fun recoveryDelaySeconds(account: String): Long = synchronized(lock) {
        val now = nowMillis()
        ((maxOf(holds[account]?.until ?: now, probes[account]?.expires ?: now) - now).coerceAtLeast(0) + 999) / 1000
    }

    override fun claimBridgeProbe(account: String, key: String): Boolean = synchronized(lock) {
        if (!automaticBridgeRecovery || account.isBlank()) return@synchronized false
        val now = nowMillis()
        val hold = holds[account] ?: return@synchronized true
        if (now < hold.until) return@synchronized false
        val probe = probes[account]
        if (probe != null && now < probe.expires) return@synchronized probe.key == key
        probes[account] = Probe(key, now + 120_000L)
        true
    }

    override fun finishBridgeProbe(account: String, key: String, success: Boolean) {
        synchronized(lock) {
            if (probes[account]?.key == key) {
                probes.remove(account)
                if (success) holds.remove(account)
            }
        }
    }

    override fun holdReason(account: String): String? = synchronized(lock) {
        holds[account]?.takeIf { nowMillis() < it.until }?.code
    }
}
