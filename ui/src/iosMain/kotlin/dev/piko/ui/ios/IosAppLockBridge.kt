package dev.piko.ui.ios

import dev.piko.ui.platform.AppSecurityController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

interface IosAppLockResult {
    fun completed(enabled: Boolean)
}

interface IosAppLockDelegate {
    fun isEnabled(): Boolean
    fun canAuthenticate(): Boolean
    fun changeEnabled(enabled: Boolean, result: IosAppLockResult)
}

/** Settings reuse the upstream app-security section; native scene lifecycle owns the privacy cover. */
object IosAppLockBridge : AppSecurityController {
    private var delegate: IosAppLockDelegate? = null
    private val enabled = MutableStateFlow(false)
    override val appLockEnabled = enabled.asStateFlow()
    override val lockOnScreenOffOnly = MutableStateFlow(false).asStateFlow()
    override val hideInRecents = MutableStateFlow(false).asStateFlow()
    override val supportsScreenOffOnly = false
    override val supportsHideInRecents = false

    fun register(delegate: IosAppLockDelegate) {
        this.delegate = delegate
        enabled.value = delegate.isEnabled()
    }

    override fun canUseDeviceLock(): Boolean = delegate?.canAuthenticate() == true
    override fun setAppLockEnabled(enabled: Boolean): Boolean = false
    override fun setLockOnScreenOffOnly(enabled: Boolean) = Unit
    override fun setHideInRecents(enabled: Boolean) = Unit

    override suspend fun changeAppLockEnabled(enabled: Boolean): Boolean {
        val native = delegate ?: return false
        return suspendCancellableCoroutine { continuation ->
            native.changeEnabled(enabled, object : IosAppLockResult {
                override fun completed(enabled: Boolean) {
                    this@IosAppLockBridge.enabled.value = enabled
                    if (continuation.isActive) continuation.resume(enabled == thisRequested)
                }
                private val thisRequested = enabled
            })
        }
    }
}
