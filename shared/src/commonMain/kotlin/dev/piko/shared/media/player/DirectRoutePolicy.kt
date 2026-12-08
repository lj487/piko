package dev.piko.shared.media.player

/** Prototype policy only; the existing player owns stream eligibility and route switches.
 * Use a monotonic clock; records are process-local and separated by network category.
 */
internal class DirectRoutePolicy(private val nowMillis: () -> Long) {
    enum class Network { WIFI, OTHER }
    private data class Failure(val count: Int, val timestamp: Long)
    private val failures = mutableMapOf<Network, Failure>()

    fun allowsDirect(network: Network): Boolean {
        val record = failures[network] ?: return true
        val elapsed = nowMillis() - record.timestamp
        if (elapsed < 0) {
            failures.remove(network)
            return true
        }
        if (record.count < 2) {
            if (elapsed >= COOL_DOWN) failures.remove(network)
            return true
        }
        return elapsed >= COOL_DOWN
    }

    fun stalled(network: Network) {
        val now = nowMillis()
        val old = failures[network]
        val recent = old != null && now - old.timestamp in 0 until COOL_DOWN
        failures[network] = Failure(if (recent) (old!!.count + 1).coerceAtMost(2) else 1, now)
    }

    fun worked(network: Network) {
        failures.remove(network)
    }

    private companion object {
        const val COOL_DOWN = 2L * 60 * 60 * 1000
    }
}
