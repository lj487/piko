package dev.piko.shared.viewer

import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.imports.BadTorrent
import dev.piko.shared.viewer.imports.findMagnets
import dev.piko.shared.viewer.imports.magnetHash
import dev.piko.shared.viewer.imports.torrentToMagnet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 从别的应用送来的、复制在剪贴板里的磁力链接和种子，等人点了才提交。 */
object ViewerInbox {
    private val links = MutableStateFlow<List<String>>(emptyList())
    private val wrong = MutableStateFlow<String?>(null)

    /** 剪贴板里问过的（info hash）：应用开着时不再问第二次。 */
    private val asked = HashSet<String>()

    val waiting: StateFlow<List<String>> = links.asStateFlow()

    /** 读不懂的种子，给人看一眼。 */
    val problem: StateFlow<String?> = wrong.asStateFlow()

    fun offer(text: String) {
        val found = findMagnets(text)
        PikoLog.i(TAG, "Offered: ${found.size} magnets")
        if (found.isNotEmpty()) links.update { old -> (old + found).distinctBy { magnetHash(it).ifEmpty { it } }.take(MOST) }
    }

    /** 剪贴板里的磁力：问过的、交过的（[known] 是交过的 info hash）不再问。返回这次要问几个。 */
    fun offerCopied(text: String, known: Set<String>): Int {
        val fresh = findMagnets(text).filter { link ->
            val hash = magnetHash(link).ifEmpty { link }
            hash !in known && asked.add(hash)
        }
        if (fresh.isNotEmpty()) offer(fresh.joinToString("\n"))
        return fresh.size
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

    fun clear() {
        links.value = emptyList()
        wrong.value = null
    }

    private const val MOST = 50
    private const val TAG = "ViewerInbox"
}
