package dev.piko.shared.viewer.imports

import kotlinx.coroutines.CancellationException
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

/** 挑的文件里读出来的磁力链接（同一个只留一次），和读不出来的文件名（带原因）。 */
class PickedLinks(val magnets: List<String>, val bad: List<String>)

private const val MAX_PICKED = 20_000_000L

/**
 * 种子文件读成磁力链接；别的文件当文字，找里面的磁力链接（一个 txt 放好多条也行）。
 * 一个读不出来不耽误别的。
 */
fun readPickedLinks(paths: List<String>): PickedLinks {
    val magnets = LinkedHashMap<String, String>()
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
            // 种子是 bencode 的字典，第一个字节是 d
            val found = if (bytes.firstOrNull() == 'd'.code.toByte() || name.endsWith(".torrent", ignoreCase = true)) {
                listOf(torrentToMagnet(bytes))
            } else {
                findMagnets(bytes.decodeToString())
            }
            if (found.isEmpty()) bad += "$name（没有磁力链接）"
            for (link in found) magnets.getOrPut(magnetHash(link).ifEmpty { link }) { link }
        } catch (e: CancellationException) {
            throw e
        } catch (e: BadTorrent) {
            bad += "$name（${e.message}）"
        } catch (_: Exception) {
            bad += "$name（读不出来）"
        }
    }
    return PickedLinks(magnets.values.toList(), bad)
}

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
