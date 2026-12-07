package dev.piko.ui.ios

import platform.AVFoundation.AVPlayer
import platform.UIKit.UIView
import kotlin.concurrent.Volatile

/** 播放会话给 `CarPlayback.swift` 用的那一面。只在主线程调用。 */
interface IosCarPlaybackHost {
    val hasNext: Boolean
    val hasPrevious: Boolean
    fun playNext()
    fun playPrevious()

    /** 这一刻该显示的外挂字幕，没有为 null。 */
    fun subtitleText(): String?

    /** 收到一次定位，见 [dev.piko.shared.viewer.ParkingLock]。 */
    fun location(now: Double, precise: Boolean, ageSeconds: Double, speed: Double, speedAccuracy: Double)

    /** 这一秒手机的晃动（重力加速度的倍数，读不到为负数）和允许了精确定位没有。 */
    fun shake(now: Double, amount: Double, allowed: Boolean)
    fun parked(now: Double): Boolean

    /** 还要停多少秒；正在走或定位不行时为 -1。 */
    fun secondsUntilParked(now: Double): Int

    /** 声音或画面投到了 AirPlay 设备，或收了回来。 */
    fun externalPlayback(active: Boolean)
}

/** 车载与锁屏的“正在播放”、方向盘按键、停车小画面，由 `CarPlayback.swift` 实现。 */
class IosAirPlayNetwork(val address: String, val mask: String)

interface IosCarPlaybackDelegate {
    fun airPlayNetwork(): IosAirPlayNetwork?
    /** [view] 上放「车屏」按钮。 */
    fun attach(view: UIView, player: AVPlayer, host: IosCarPlaybackHost, title: String, artworkUrl: String?)
    fun queueChanged(artworkUrl: String?)
    fun detach()
}

/** 在 `PikoApp.swift` 启动时注册；没注册时播放器用系统自带的“正在播放”。 */
object IosCarPlaybackBridge {
    @Volatile
    private var delegate: IosCarPlaybackDelegate? = null

    fun register(delegate: IosCarPlaybackDelegate) {
        this.delegate = delegate
    }

    internal fun current(): IosCarPlaybackDelegate? = delegate
}
