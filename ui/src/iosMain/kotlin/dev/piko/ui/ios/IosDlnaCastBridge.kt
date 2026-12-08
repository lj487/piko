package dev.piko.ui.ios

interface IosDlnaCastResult {
    fun started()
    fun failed()
}

interface IosDlnaCastDelegate {
    fun present(url: String, title: String, startSeconds: Int, result: IosDlnaCastResult)
}

object IosDlnaCastBridge {
    private var delegate: IosDlnaCastDelegate? = null
    fun register(delegate: IosDlnaCastDelegate) { this.delegate = delegate }
    val isAvailable: Boolean get() = delegate != null

    internal fun open(url: String, title: String, startSeconds: Int, result: IosDlnaCastResult) {
        delegate?.present(url, title, startSeconds, result) ?: result.failed()
    }
}
