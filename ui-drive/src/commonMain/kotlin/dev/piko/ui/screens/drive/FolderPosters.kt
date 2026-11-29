package dev.piko.ui.screens.drive

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import dev.piko.data.repository.DriveRepository
import dev.piko.data.repository.isPlayableVideo
import dev.piko.shared.data.PikoFileSortOrder
import dev.piko.shared.data.isDriveFolderId
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.isSubtitleFolder
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.fileVisual
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** 看片版的网格用竖版海报。 */
internal val viewerPosters: Boolean get() = ViewerMode.active

/**
 * 文件夹的海报：用里面最大的视频的画面；没有视频就看第一个子文件夹，最多往下两层。
 *
 * 网盘不给文件夹封面，要列一次目录才知道。只有滚到眼前的文件夹才列，同时最多两个，列过的记在内存里，
 * 换账号或重开应用后重来。
 */
internal object FolderPosters {
    private const val MAX_DEPTH = 2
    private const val MAX_REMEMBERED = 2_000
    private val lock = Mutex()
    private val permits = Semaphore(2)
    private val found = LinkedHashMap<String, String>()

    private fun key(account: String, folderId: String) = "$account/$folderId"

    suspend fun find(repository: DriveRepository, folderId: String): String? {
        val account = repository.currentAccount ?: return null
        lock.withLock { found[key(account, folderId)] }?.let { return it.ifEmpty { null } }
        val (link, complete) = permits.withPermit { search(repository, folderId, MAX_DEPTH) }
        if (complete && repository.currentAccount == account) {
            lock.withLock {
                found[key(account, folderId)] = link.orEmpty()
                while (found.size > MAX_REMEMBERED) found.remove(found.keys.first())
            }
        }
        return link
    }

    /** 封面与这次有没有列成。没列成的不记，下次再试。 */
    private suspend fun search(repository: DriveRepository, folderId: String, depth: Int): Pair<String?, Boolean> {
        val files = repository.cachedBrowsable(folderId, PikoFileSortOrder.NAME_ASC)
            ?: repository.listBrowsable(folderId, PikoFileSortOrder.NAME_ASC).getOrNull()
            ?: return null to false
        posterVideo(files)?.let { return posterLink(it) to true }
        if (depth <= 0) return null to true
        var complete = true
        for (child in posterFolders(files)) {
            val (link, ok) = search(repository, child.id, depth - 1)
            if (link != null) return link to true
            complete = complete && ok
        }
        return null to complete
    }
}

/** 一个文件夹里拿哪个视频当海报：有画面的里面最大的，一样大取名字在前的。 */
internal fun posterVideo(files: List<FileStat>): FileStat? = files
    .filter { it.isPlayableVideo() && !it.trashed && posterLink(it) != null }
    .sortedBy { it.name }
    .maxByOrNull { it.sizeBytes }

/** 没有视频时看哪几个子文件夹，只看前三个。 */
internal fun posterFolders(files: List<FileStat>): List<FileStat> = files
    .filter { it.isFolder && !it.trashed && !isSubtitleFolder(it) }
    .sortedBy { it.name }
    .take(3)

internal fun posterLink(file: FileStat): String? = (file.fileVisual().thumbnail as? String)?.takeIf { it.isNotBlank() }

/** [file] 是没有封面的文件夹时，带上找到的海报；其余原样。 */
@Composable
internal fun rememberFolderPoster(file: FileStat): FileStat {
    val repository = LocalPikoServices.current.driveRepository
    val wanted = viewerPosters && file.isFolder && file.thumbnailLink.isEmpty() && isDriveFolderId(file.id)
    val link by produceState<String?>(null, file.id, wanted) {
        value = if (wanted) FolderPosters.find(repository, file.id) else null
    }
    return remember(file, link) { link?.let { file.copy(thumbnailLink = it) } ?: file }
}
