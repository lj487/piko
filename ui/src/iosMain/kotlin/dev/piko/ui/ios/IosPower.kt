package dev.piko.ui.ios

import kotlin.concurrent.Volatile

/** 手机现在闲不闲，由 `PowerState.swift` 实现。 */
interface IosPowerDelegate {
    /** 在充电、不烫、没开省电模式。任何线程都可以问。 */
    fun isResting(): Boolean
}

/** 在 `PikoApp.swift` 启动时注册。 */
object IosPowerBridge {
    @Volatile
    private var delegate: IosPowerDelegate? = null

    fun register(delegate: IosPowerDelegate) {
        this.delegate = delegate
    }

    internal fun isResting(): Boolean = delegate?.isResting() == true
}
