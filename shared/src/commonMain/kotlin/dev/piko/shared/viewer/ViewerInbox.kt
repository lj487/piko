package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.BadTorrent
import dev.piko.shared.viewer.imports.findMagnets
import dev.piko.shared.viewer.imports.magnetHash
import dev.piko.shared.viewer.imports.torrentToMagnet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 从别的应用送来的磁力链接和种子，等人点了才提交。 */
object ViewerInbox {
    private val links = MutableStateFlow<List<String>>(emptyList())
    private val wrong = MutableStateFlow<String?>(null)

    val waiting: StateFlow<List<String>> = links.asStateFlow()

    /** 读不懂的种子，给人看一眼。 */
    val problem: StateFlow<String?> = wrong.asStateFlow()

    fun offer(text: String) {
        val found = findMagnets(text)
        if (found.isNotEmpty()) links.update { old -> (old + found).distinctBy { magnetHash(it).ifEmpty { it } }.take(MOST) }
    }

    fun offerTorrent(data: ByteArray) {
        try {
            offer(torrentToMagnet(data))
        } catch (e: BadTorrent) {
            wrong.value = e.message
        }
    }

    fun clear() {
        links.value = emptyList()
        wrong.value = null
    }

    private const val MOST = 50
}
