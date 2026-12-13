package dev.piko.shared.viewer.imports

import dev.piko.shared.data.ed2kResource
import kotlinx.coroutines.CancellationException
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

/** 挑的文件里读出来的下载链接，以及读不出来的文件名和原因。 */
class PickedLinks(val links: List<String>, val bad: List<String>)

private const val MAX_PICKED = 20_000_000L

/**
 * 种子文件转成磁力链接，文本文件里找磁力和 ED2K。
 * 一个读不出来不耽误别的。
 */
fun readPickedLinks(paths: List<String>): PickedLinks {
    val links = LinkedHashMap<String, String>()
    val bad = mutableListOf<String>()
    for (path in paths) {
        val file = Path(path)
        val name = file.name
        try {
            val size = SystemFileSystem.metadataOrNull(file)?.size ?: -1L
            if (size !in 1..MAX_PICKED) {
                bad += "$name（${if (size > MAX_PICKED) "太大" else "是空的"}）"
                continue
            }
            val bytes = SystemFileSystem.source(file).buffered().use { it.readByteArray() }
            val torrent = name.endsWith(".torrent", ignoreCase = true) ||
                (!name.endsWith(".txt", ignoreCase = true) && bytes.firstOrNull() == 'd'.code.toByte() &&
                    bytes.getOrNull(1)?.toInt()?.let { it in '0'.code..'9'.code } == true)
            val found = if (torrent) {
                listOf(torrentToMagnet(bytes))
            } else {
                findImportLinks(bytes.decodeToString())
            }
            if (found.isEmpty()) bad += "$name（没有磁力或 ED2K 链接）"
            for (link in found) links.getOrPut(importLinkKey(link)) { link }
        } catch (e: CancellationException) {
            throw e
        } catch (e: BadTorrent) {
            bad += "$name（${e.message}）"
        } catch (_: Exception) {
            bad += "$name（读不出来）"
        }
    }
    return PickedLinks(links.values.toList(), bad)
}

/** 下载确认框用，本地从链接提取文件名。 */
fun importLinkName(link: String): String =
    if (link.startsWith("ed2k://", ignoreCase = true)) ed2kResource(link)?.resource?.name.orEmpty() else magnetName(link)

private val DN = Regex("[?&]dn=([^&]*)")

/** 磁力链接里带的名字（dn）；没有为空串。 */
fun magnetName(link: String): String {
    val raw = DN.find(link)?.groupValues?.get(1) ?: return ""
    val bytes = ArrayList<Byte>(raw.length)
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        val hex = if (c == '%' && i + 2 < raw.length) raw.substring(i + 1, i + 3).toIntOrNull(16) else null
        when {
            hex != null -> {
                bytes += hex.toByte()
                i += 3
            }
            c == '+' -> {
                bytes += ' '.code.toByte()
                i++
            }
            else -> {
                c.toString().encodeToByteArray().forEach { bytes += it }
                i++
            }
        }
    }
    return bytes.toByteArray().decodeToString().trim()
}
