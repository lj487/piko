package dev.piko.ui.ios

interface IosActivityDelegate {
    fun showPlaybackSettings()
}

object IosActivityBridge {
    private var host: IosActivityDelegate? = null
    fun register(delegate: IosActivityDelegate) { host = delegate }
    internal fun showPlayback() { host?.showPlaybackSettings() }
}
