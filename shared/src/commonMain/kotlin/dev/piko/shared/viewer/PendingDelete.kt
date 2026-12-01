package dev.piko.shared.viewer

import dev.piko.data.repository.isPlayableVideo
import dev.piko.shared.media.player.isPlayerSubtitleName
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.batchGetFiles
import io.github.nihildigit.pikpak.batchMove
import io.github.nihildigit.pikpak.listFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** 网盘根目录里收“删除”的文件夹。看片版不建它，没有就拒绝。 */
const val PENDING_DELETE_FOLDER = "_待删除"

private val SUBTITLE_FOLDERS = setOf("字幕", "subs", "subtitles")

/** 视频文件夹里放字幕的子文件夹。 */
fun isSubtitleFolder(file: FileStat): Boolean =
    file.isFolder && !file.trashed && file.name.trim().lowercase() in SUBTITLE_FOLDERS

/** 一次“删除”实际移走的东西。 */
class PendingDeleteMove(
    val folderId: String,
    /** 一起移走的字幕，不含用户选的那些。 */
    val companions: List<String>,
    /** 随行字幕原来所在的文件夹。 */
    val companionFolders: Set<String>,
)

/**
 * 把 [ids] 移到根目录的“_待删除”，视频的外挂字幕一起移。
 *
 * 先查清楚再动手：文件夹不存在或有重名、选中了根目录的文件夹、有文件查不到，都整批拒绝，什么也不移。
 */
suspend fun PikPakClient.moveToPendingDelete(gate: ViewOnlyGate, ids: List<String>): PendingDeleteMove {
    val wanted = ids.distinct()
    val root = listFiles("")
    val target = root.filter { it.isFolder && !it.trashed && it.name == PENDING_DELETE_FOLDER }.singleOrNull()
        ?: throw ViewOnlyException("没有删除：网盘根目录要有且只有一个“$PENDING_DELETE_FOLDER”文件夹")
    val rootFolders = root.filter { it.isFolder }.mapTo(HashSet()) { it.id }
    if (wanted.any { it in rootFolders }) throw ViewOnlyException("没有删除：根目录的文件夹不能删")
    val files = batchGetFiles(wanted)
    if (files.size != wanted.size || files.any { it.trashed }) {
        throw ViewOnlyException("没有删除：有文件已经不在原处，请刷新后再试")
    }

    val companions = ArrayList<FileStat>()
    val videos = files.filter { it.isPlayableVideo() }
    for ((parentId, _) in videos.groupBy { it.parentId }) {
        val siblings = if (parentId.isEmpty()) root else listFiles(parentId)
        val subtitles = siblings + siblings.filter(::isSubtitleFolder).flatMap { listFiles(it.id) }
        companions += companionSubtitles(wanted.toSet(), siblings, subtitles)
    }
    val extra = companions.distinctBy { it.id }.filter { it.id !in wanted }
    val all = wanted + extra.map { it.id }
    gate.permittingMove(all.toSet(), target.id) { moveSurely(all, target.id) }
    return PendingDeleteMove(target.id, extra.map { it.id }, extra.mapTo(HashSet()) { it.parentId })
}

/**
 * 移过去。网盘忙的时候会等到超时，再发又说“已经在那里”，其实移成了：出错时自己去看到了没有，都到了就算成。
 */
internal suspend fun PikPakClient.moveSurely(ids: List<String>, folderId: String, waits: List<Long> = ARRIVAL_WAITS) {
    try {
        batchMove(ids, folderId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: ViewOnlyException) {
        throw e
    } catch (e: Exception) {
        for (wait in waits) {
            delay(wait)
            val there = runCatching { batchGetFiles(ids) }.getOrNull() ?: continue
            if (there.size == ids.size && there.all { it.parentId == folderId && !it.trashed }) return
        }
        throw e
    }
}

private val ARRIVAL_WAITS = listOf(0L, 3_000L, 6_000L)

/** [deleted] 里的视频带走哪些字幕。别的视频也用得上的字幕留下。 */
internal fun companionSubtitles(
    deleted: Set<String>,
    siblings: List<FileStat>,
    subtitles: List<FileStat>,
): List<FileStat> {
    val videos = siblings.filter { it.isPlayableVideo() && !it.trashed }
    return subtitles.filter { subtitle ->
        if (subtitle.isFolder || subtitle.trashed || !isPlayerSubtitleName(subtitle.name)) return@filter false
        val owners = subtitleOwners(subtitle.name, videos) { it.name }
        owners.isNotEmpty() && owners.all { it.id in deleted }
    }
}

/**
 * 字幕“视频名.任意后缀.srt”属于哪个视频。几个视频名都对得上时取最长的：
 * “片名.第二段.zh.srt”属于“片名.第二段.mp4”，不属于“片名.mp4”。只有扩展名不同的视频共用字幕。
 */
fun <T> subtitleOwners(subtitleName: String, videos: List<T>, nameOf: (T) -> String): List<T> {
    val text = subtitleName.substringBeforeLast('.')
    val matches = videos.mapNotNull { video ->
        val stem = nameOf(video).substringBeforeLast('.')
        val mine = stem.isNotEmpty() && (text.equals(stem, ignoreCase = true) || text.startsWith("$stem.", ignoreCase = true))
        if (mine) video to stem.length else null
    }
    val longest = matches.maxOfOrNull { it.second } ?: return emptyList()
    return matches.filter { it.second == longest }.map { it.first }
}
