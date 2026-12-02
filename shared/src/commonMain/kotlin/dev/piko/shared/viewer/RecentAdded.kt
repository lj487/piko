package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.IMPORT_ROOT
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.videoThumbnailUrlOf
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/*
 * 最近添加里还没整理进片库的视频（用户 2026-12-03：没通过 Piko 加进来的不显示，要加上还在下载、没整理的）。
 * 别的路子加进网盘的落在这几处：PikPak 离线下载默认的 My Pack、PikPak 的 Telegram 机器人存的 My Telegram、根目录，
 * 还有电脑和 Telegram 导入时下好了等着整理的 /_导入中。整理进片库以后还是同一个文件，就成了片库里的一项。
 * 自己另建的文件夹不算（用户没选“全盘都列”）。
 */

/** 没整理的新视频会在这几处（含子文件夹）；根目录是空串，只算直接放在根目录的。 */
private val INBOXES = listOf("", IMPORT_ROOT, "/My Pack", "/My Telegram")

/** 最近添加里列多少天以内的没整理视频。 */
const val UNSORTED_DAYS = 30

/** 没整理的视频：在 [INBOXES] 里、[from]（`2026-11-03`）那天以后加的；片库里已经有同名的不算（重复下的、换高清的中转）。新的在前。 */
fun CatalogView.unsorted(from: String): List<CatalogRow> {
    val sorted = videos.mapTo(HashSet()) { it.first.name.lowercase() }
    return rows.values.filter { row ->
        if (!row.isVideo || row.name.startsWith("_") || row.created.take(10) < from || row.name.lowercase() in sorted) return@filter false
        val path = pathOf(row.parent) ?: return@filter false
        INBOXES.any { box -> if (box.isEmpty()) path.isEmpty() else path == box || path.startsWith("$box/") }
    }.sortedByDescending { it.created.take(19) }
}

/** 照目录里的一行摆出视频，缩略图地址按指纹拼，不用问网盘。 */
fun CatalogRow.toFile(): FileStat = FileStat(
    kind = FileKind.FILE,
    id = id,
    parentId = parent,
    name = name,
    size = size.toString(),
    mimeType = "video/mp4",
    createdTime = created,
    modifiedTime = created,
    thumbnailLink = if (hash.isNotBlank()) videoThumbnailUrlOf(hash, large = true) else "",
    hash = hash,
    phase = "PHASE_TYPE_COMPLETE",
)

/** [days] 天以前那天，`2026-11-03`。 */
fun daysAgo(now: Long, days: Int, zone: TimeZone = TimeZone.currentSystemDefault()): String {
    val today = Instant.fromEpochMilliseconds(now).toLocalDateTime(zone).date
    return LocalDate.fromEpochDays(today.toEpochDays() - days).toString()
}

/**
 * 最近添加：片库里的（照索引的顺序）和没整理的按加进来的时间排在一起，新的在前，最多 [limit] 个。
 * 两边本来都按时间排，像归并一样挨个比；片库里的不知道时间就当它新。
 */
fun recentAdded(index: PeopleIndex?, unsorted: List<CatalogRow>, limit: Int): List<String> {
    val library = index?.recent.orEmpty()
    if (unsorted.isEmpty()) return library.take(limit)
    val out = LinkedHashSet<String>()
    var i = 0
    var j = 0
    while (out.size < limit && (i < library.size || j < unsorted.size)) {
        val mine = if (i < library.size) index?.files?.get(library[i])?.created.orEmpty().take(19) else null
        val takeLibrary = j >= unsorted.size || (mine != null && (mine.isEmpty() || mine >= unsorted[j].created.take(19)))
        out += if (takeLibrary) library[i++] else unsorted[j++].id
    }
    return out.toList()
}
