package dev.piko.ui.ios

interface IosActivityDelegate {
    fun showSettings()
    fun accountChanged(account: String)
}

object IosActivityBridge {
    private var host: IosActivityDelegate? = null
    fun register(delegate: IosActivityDelegate) { host = delegate }
    internal fun show() { host?.showSettings() }
    internal fun changed(account: String) { host?.accountChanged(account) }
}
