package dev.piko.shared.state

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException

/** Explicit local link-list import. No network requests or task submission. */
data class LinkFileBatch(val links: List<PastedLink>, val failed: Int, val skipped: Int)

object LinkFileReader {
    private const val MAX_FILES = 64
    private const val MAX_TEXT_BYTES = 1024 * 1024
    private const val MAX_LINKS = 2000

    fun read(files: List<File>): LinkFileBatch {
        val links = linkedMapOf<String, PastedLink>()
        var failed = 0
        var skipped = (files.size - MAX_FILES).coerceAtLeast(0)
        for (file in files.take(MAX_FILES)) {
            val parsed = try {
                when {
                    !file.isFile -> emptyList()
                    file.extension.equals("torrent", ignoreCase = true) ->
                        TorrentMagnet.fromFile(file)?.let(::extractLinks).orEmpty()
                    file.extension.equals("txt", ignoreCase = true) -> {
                        val bytes = file.inputStream().use { TorrentMagnet.readBoundedBytes(it, MAX_TEXT_BYTES) }
                        bytes?.let { extractLinks(it.decodeToString(throwOnInvalidSequence = true)) }.orEmpty()
                    }
                    else -> emptyList()
                }.filter { it.isMagnet || it.uri.startsWith("ed2k://", ignoreCase = true) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                emptyList()
            } catch (_: IllegalArgumentException) {
                emptyList()
            } catch (_: SecurityException) {
                emptyList()
            }
            if (parsed.isEmpty()) failed++
            for (link in parsed) {
                if (link.key in links) continue
                if (links.size >= MAX_LINKS) {
                    skipped++
                    break
                }
                links[link.key] = link
            }
        }
        return LinkFileBatch(links.values.toList(), failed, skipped)
    }
}
