package dev.piko.desktop.cast

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class CastFailure(val status: Int, val code: String) : Exception(code)

// These values are local UI state only. Never serialize or log the challenge.
internal class CastChallenge(val code: String, val expiresAt: Long, val owner: Any)
internal class CastGrant(val token: String, val expiresAt: Long, val owner: Any)

internal class CastPairing(
    private val currentOwner: () -> Any?,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val random = SecureRandom()
    private val mutableChallenge = MutableStateFlow<CastChallenge?>(null)
    val challenge = mutableChallenge.asStateFlow()
    private var grant: CastGrant? = null
    private var failures = 0
    private var nextRequestAt = 0L

    @Synchronized
    fun request(local: Boolean = false): CastChallenge {
        val owner = currentOwner() ?: throw CastFailure(409, "login_required")
        mutableChallenge.value?.takeIf { it.owner === owner && it.expiresAt > now() }?.let { return it }
        if (!local && now() < nextRequestAt) throw CastFailure(429, "pairing_rate_limited")
        nextRequestAt = now() + 30_000
        failures = 0
        return CastChallenge(random.nextInt(1_000_000).toString().padStart(6, '0'), now() + 120_000, owner)
            .also { mutableChallenge.value = it }
    }

    @Synchronized
    fun pair(code: String): CastGrant {
        val pending = mutableChallenge.value ?: throw CastFailure(409, "pairing_required")
        if (pending.owner !== currentOwner()) {
            reset()
            throw CastFailure(409, "account_changed")
        }
        if (pending.expiresAt <= now()) {
            mutableChallenge.value = null
            throw CastFailure(410, "pairing_expired")
        }
        if (failures >= 5) throw CastFailure(429, "pairing_locked")
        if (!MessageDigest.isEqual(pending.code.toByteArray(), code.toByteArray())) {
            failures++
            throw CastFailure(if (failures >= 5) 429 else 401, if (failures >= 5) "pairing_locked" else "invalid_code")
        }
        val bytes = ByteArray(32).also(random::nextBytes)
        return CastGrant(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), now() + 8 * 60 * 60_000, pending.owner)
            .also {
                grant = it
                mutableChallenge.value = null
            }
    }

    @Synchronized
    fun authorize(header: String?): CastGrant {
        val active = grant ?: throw CastFailure(401, "unauthorized")
        if (active.owner !== currentOwner() || active.expiresAt <= now()) {
            reset()
            throw CastFailure(401, "session_expired")
        }
        if (header == null || !MessageDigest.isEqual("Bearer ${active.token}".toByteArray(), header.toByteArray())) {
            throw CastFailure(401, "unauthorized")
        }
        return active
    }

    @Synchronized
    fun check(active: CastGrant) {
        if (grant !== active || active.owner !== currentOwner() || active.expiresAt <= now()) {
            throw CastFailure(401, "session_expired")
        }
    }

    @Synchronized
    fun cancelChallenge() { mutableChallenge.value = null }

    @Synchronized
    fun reset() {
        mutableChallenge.value = null
        grant = null
        failures = 0
    }
}
