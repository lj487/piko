package dev.piko.ui.screens.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.piko.data.repository.DriveRepository
import dev.piko.shared.media.player.PlayerScreenState
import dev.piko.shared.media.player.PlaylistEntry
import dev.piko.shared.media.player.SubtitleRef
import dev.piko.shared.media.player.attachSubtitlesByName
import dev.piko.shared.media.player.distinctLabels
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 看片版的播放列表：从哪一页开始放就按那一页的顺序，不按片名重排；列表里的视频可以在不同文件夹，
 * 字幕换到哪一部就到它自己的文件夹里找。
 */
@Composable
fun ViewerPlaylistEffect(state: PlayerScreenState, repository: DriveRepository, queue: List<FileStat>) {
    LaunchedEffect(state, state.fileId, queue) {
        val fileId = state.fileId
        val siblings = repository.siblingMedia(fileId)
        val videos = queue.takeIf { list -> list.any { it.id == fileId } } ?: siblings.videos
        val entries = withContext(Dispatchers.Default) { viewerEntries(videos, siblings, fileId) }
        if (state.fileId == fileId) state.playlist = entries
    }
}

internal fun viewerEntries(videos: List<FileStat>, siblings: SiblingMedia, fileId: String): List<PlaylistEntry> {
    val labels = distinctLabels(videos.map { it.name })
    val entries = videos.mapIndexed { i, it ->
        PlaylistEntry(fileId = it.id, name = it.name, label = labels[i], thumbnailUrl = it.thumbnailLink, size = it.sizeBytes)
    }
    val refs = siblings.subtitles.map { SubtitleRef(fileId = it.id, name = it.name, language = null) }
    // 配字幕要对着它那个文件夹里的全部视频，免得把“片名.第二段”的字幕配给“片名”
    val around = siblings.videos.map { PlaylistEntry(fileId = it.id, name = it.name, label = "") }
    val mine = attachSubtitlesByName(around, refs).firstOrNull { it.fileId == fileId }?.subtitles.orEmpty()
    return entries.map { if (it.fileId == fileId) it.copy(subtitles = mine) else it }
}
