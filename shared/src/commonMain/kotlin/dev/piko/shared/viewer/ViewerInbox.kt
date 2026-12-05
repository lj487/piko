package dev.piko.shared.viewer

import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.imports.BadTorrent
import dev.piko.shared.viewer.imports.findImportLinks
import dev.piko.shared.viewer.imports.importLinkKey
import dev.piko.shared.viewer.imports.torrentToMagnet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 从别的应用送来的下载链接和种子，等人确认才提交。 */
object ViewerInbox {
    private val links = MutableStateFlow<List<String>>(emptyList())
    private val wrong = MutableStateFlow<String?>(null)

    /** 剪贴板里问过的链接，应用开着时不再问第二次。 */
    private val asked = HashSet<String>()

    val waiting: StateFlow<List<String>> = links.asStateFlow()

    /** 读不懂的种子，给人看一眼。 */
    val problem: StateFlow<String?> = wrong.asStateFlow()

    fun offer(text: String) = enqueue(findImportLinks(text))

    /** 剪贴板里问过、交过的链接不再问。返回这次要问几个。 */
    fun offerCopied(text: String, known: Set<String>): Int {
        val fresh = findImportLinks(text).filter { link ->
            val key = importLinkKey(link)
            key !in known && asked.add(key)
        }
        enqueue(fresh)
        return fresh.size
    }

    private fun enqueue(found: List<String>) {
        if (found.isEmpty()) return
        PikoLog.i(TAG, "Offered: ${found.size} links")
        links.update { old -> (old + found).distinctBy(::importLinkKey).take(MOST) }
    }

    fun offerTorrent(data: ByteArray) {
        try {
            offer(torrentToMagnet(data))
        } catch (e: BadTorrent) {
            PikoLog.w(TAG, "Torrent refused: ${e.message}")
            wrong.value = e.message
        }
    }

    /** 送来的东西读不出来：说一声，不要什么都不发生。 */
    fun fail(message: String) {
        PikoLog.w(TAG, "Open failed: $message")
        wrong.value = message
    }

    fun dismissProblem(message: String) {
        wrong.compareAndSet(message, null)
    }

    fun clear() {
        links.value = emptyList()
        wrong.value = null
    }

    private const val MOST = 50
    private const val TAG = "ViewerInbox"
}
