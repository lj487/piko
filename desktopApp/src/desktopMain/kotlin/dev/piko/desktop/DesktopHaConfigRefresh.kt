package dev.piko.desktop

import dev.piko.shared.log.PikoLog
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.fetchHighAvailabilityConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Optional config refresh is independent of normal API requests and root probes.
 * The SDK retains its existing fallback table on failure. No forced DNS, alternate
 * addresses, or immediate retries when the config service is unavailable.
 */
internal class DesktopHaConfigRefresh(
    private val gate: DesktopHaRefreshGate = DesktopHaRefreshGate(),
    private val isCurrent: (PikPakClient) -> Boolean,
) {
    suspend fun refresh(client: PikPakClient) {
        if (!isCurrent(client) || !gate.begin()) return
        try {
            val config = withTimeoutOrNull(25_000L) { client.fetchHighAvailabilityConfig() }
            if (config == null || config.dns.isEmpty()) {
                PikoLog.i("Domain", "Optional high-availability DNS table unavailable; normal DNS and existing SDK fallback retained; next eligible refresh after cooldown")
            } else {
                PikoLog.d("Domain", "High-availability DNS config refreshed: entries=${config.dns.size}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PikoLog.i("Domain", "Optional high-availability config refresh failed (${e::class.simpleName}); existing DNS fallback retained")
        } finally {
            gate.finish()
        }
    }
}

/** Single-flight, monotonic 10-minute cooldown. No timer schedules additional requests. */
internal class DesktopHaRefreshGate(
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var inFlight = false
    private var lastStarted: Long? = null

    @Synchronized fun begin(): Boolean {
        val now = nowMillis()
        if (inFlight || lastStarted?.let { now - it < 600_000L } == true) return false
        inFlight = true
        lastStarted = now
        return true
    }

    @Synchronized fun finish() {
        inFlight = false
    }
}
