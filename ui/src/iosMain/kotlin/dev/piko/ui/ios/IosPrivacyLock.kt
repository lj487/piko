package dev.piko.ui.ios

import dev.piko.shared.viewer.ViewerLock
import kotlin.concurrent.Volatile

/** 改完开关以后告诉 Kotlin 一声。只在主线程调用。 */
interface IosPrivacyLockResult {
    fun done(enabled: Boolean)
}

/** 打开应用时的验证和离开时的遮罩，由 `PrivacyLock.swift` 实现。 */
interface IosPrivacyLockDelayResult {
    fun done(seconds: Int)
}

interface IosPrivacyLockDelegate {
    fun delaySeconds(): Int
    fun changeDelay(seconds: Int, result: IosPrivacyLockDelayResult)
    fun lockNow()
    fun isEnabled(): Boolean

    /** 改之前先验证一次；没验证过就不改。 */
    fun change(enabled: Boolean, result: IosPrivacyLockResult)
}

/** 在 `PikoApp.swift` 启动时注册。 */
object IosPrivacyLockBridge {
    @Volatile
    private var delegate: IosPrivacyLockDelegate? = null

    fun register(delegate: IosPrivacyLockDelegate) {
        this.delegate = delegate
    }

    internal fun current(): IosPrivacyLockDelegate? = delegate
}

internal object IosViewerLock : ViewerLock {
    override val enabled: Boolean get() = IosPrivacyLockBridge.current()?.isEnabled() == true
    override val supportsAccessOptions: Boolean get() = IosPrivacyLockBridge.current() != null
    override val delaySeconds: Int get() = IosPrivacyLockBridge.current()?.delaySeconds() ?: 15
    override fun changeDelay(seconds: Int, done: (Int) -> Unit) {
        val delegate = IosPrivacyLockBridge.current() ?: return done(delaySeconds)
        delegate.changeDelay(seconds, object : IosPrivacyLockDelayResult {
            override fun done(seconds: Int) = done(seconds)
        })
    }
    override fun lockNow() { IosPrivacyLockBridge.current()?.lockNow() }

    override fun change(enabled: Boolean, done: (Boolean) -> Unit) {
        val delegate = IosPrivacyLockBridge.current()
        if (delegate == null) {
            done(false)
            return
        }
        delegate.change(
            enabled,
            object : IosPrivacyLockResult {
                override fun done(enabled: Boolean) = report(enabled, done)
            },
        )
    }

    private fun report(enabled: Boolean, done: (Boolean) -> Unit) = done(enabled)
}
