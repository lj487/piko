package dev.piko.ui.ios

import platform.AVFoundation.AVPlayer
import kotlin.concurrent.Volatile

/** 系统播放器的锁屏队列控制和两个播放器共用的 AirPlay 路由回调。 */
interface IosPlaybackSessionHost {
    val hasNext: Boolean
    val hasPrevious: Boolean
    fun playNext()
    fun playPrevious()

    /** 声音或画面投到了 AirPlay 设备，或收了回来。 */
    fun externalPlayback(active: Boolean)
}

class IosAirPlayNetwork(val address: String, val mask: String)

interface IosPlaybackSessionDelegate {
    fun airPlayNetwork(): IosAirPlayNetwork?
    fun attach(player: AVPlayer, host: IosPlaybackSessionHost, systemPlayer: Boolean, title: String, artworkUrl: String?)
    fun queueChanged(artworkUrl: String?)
    fun detach()
}

/** 在 `PikoApp.swift` 启动时注册；没注册时播放器用系统自带的“正在播放”。 */
object IosPlaybackSessionBridge {
    @Volatile
    private var delegate: IosPlaybackSessionDelegate? = null

    fun register(delegate: IosPlaybackSessionDelegate) {
        this.delegate = delegate
    }

    internal fun current(): IosPlaybackSessionDelegate? = delegate
}
