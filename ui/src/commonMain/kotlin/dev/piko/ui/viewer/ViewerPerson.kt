package dev.piko.ui.viewer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.SortByAlpha
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.LoadFailure
import dev.piko.shared.viewer.LoadProblem
import dev.piko.shared.viewer.VideoSort
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.Watched
import dev.piko.shared.viewer.arrangeVideos
import dev.piko.ui.components.FullScreenLoading
import dev.piko.ui.components.PikoEmptyState
import dev.piko.ui.components.PikoScaffold
import dev.piko.ui.components.PikoTopBar
import dev.piko.ui.components.PinnedPriority
import dev.piko.ui.components.iconBarItem
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.CancellationException

internal class PersonVideos(val videos: List<FileStat>?, val problem: LoadProblem?, val retry: () -> Unit)

/** 先给设备上存着的，再换成网盘现在的。 */
@Composable
internal fun rememberPersonVideos(data: ViewerData, personId: String): PersonVideos {
    var attempt by remember(personId) { mutableIntStateOf(0) }
    var videos by remember(personId) { mutableStateOf<List<FileStat>?>(null) }
    var problem by remember(personId) { mutableStateOf<LoadProblem?>(null) }
    LaunchedEffect(personId, attempt) {
        try {
            problem = null
            if (data.people.state.value.index == null) data.refreshPeople()
            val person = data.people.state.value.index?.person(personId)
                ?: throw LoadFailure(data.people.state.value.problem ?: LoadProblem.GONE)
            if (videos == null) videos = data.people.savedVideos(person)
            videos = data.people.freshVideos(person)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = data.failed(e)
        }
    }
    return PersonVideos(videos, problem) { attempt++ }
}

/** 一个人的全部视频，不管文件在哪个文件夹。先显示已存着的，再换成网盘现在的。 */
@Composable
fun ViewerPersonScreen(
    personId: String,
    personName: String,
    onBack: () -> Unit,
    onPlay: (file: FileStat, playlist: List<FileStat>) -> Unit,
) {
    val data = ViewerMode.data ?: return
    val state by data.people.state.collectAsStateWithLifecycle()
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val history by data.history.flow.collectAsStateWithLifecycle()
    val loaded = rememberPersonVideos(data, personId)
    var onlyUnwatched by rememberSaveable(personId) { mutableStateOf(false) }
    var onlySubtitled by rememberSaveable(personId) { mutableStateOf(false) }
    val index = state.index
    val all = loaded.videos
    val retry = loaded.retry
    val starred = personId in choices.favourites
    val star = iconBarItem(
        icon = if (starred) Icons.Filled.Star else Icons.Outlined.StarOutline,
        label = if (starred) tr("取消收藏", "Remove from favourites", "お気に入りから削除", "즐겨찾기 해제", "取消收藏") else tr("收藏", "Add to favourites", "お気に入りに追加", "즐겨찾기 추가", "收藏"),
        onClick = { data.settings.toggleFavourite(personId) },
        priority = PinnedPriority,
        key = "favourite",
    )
    PikoScaffold(topBar = { PikoTopBar(title = personName, onBackClick = onBack, actions = listOf(star)) }) { padding ->
        val failed = loaded.problem
        if (all == null) {
            if (failed != null) ProblemPage(failed, padding, retry) else FullScreenLoading(Modifier.padding(padding))
            return@PikoScaffold
        }
        if (all.isEmpty()) {
            PikoEmptyState(
                title = tr("没有视频", "No videos", "動画がありません", "동영상이 없습니다", "沒有影片"),
                description = failed?.label,
                modifier = Modifier.padding(padding).fillMaxSize(),
            )
            return@PikoScaffold
        }
        // 只按打开这一页时看过没有来筛，免得放着放着列表自己变
        val finished = remember(personId, onlyUnwatched) { history.filter { it.finished }.mapTo(mutableSetOf()) { it.fileId } }
        val shown = remember(all, choices.videoSort, onlyUnwatched, onlySubtitled, index, finished) {
            arrangeVideos(all, choices.videoSort, onlyUnwatched, onlySubtitled, index?.subtitled) { it in finished }
        }
        val play: (FileStat) -> Unit = { file ->
            data.history.playingFrom(personId, shown.map { it.id })
            onPlay(file, shown)
        }
        PosterGrid(padding) {
            item(key = "head", span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChipRow {
                        SortChip(videoSorts(), choices.videoSort) { sort -> data.settings.change { it.copy(videoSort = sort) } }
                        Chip(tr("没看完", "Unwatched", "未視聴", "안 본 것", "沒看完"), onlyUnwatched) { onlyUnwatched = !onlyUnwatched }
                        if (index?.subtitled != null) {
                            Chip(tr("有字幕", "Subtitled", "字幕あり", "자막 있음", "有字幕"), onlySubtitled) { onlySubtitled = !onlySubtitled }
                        }
                    }
                    if (failed != null) ProblemLine(failed, retry)
                    startAt(shown, history)?.let { (file, label) ->
                        FilledTonalButton(onClick = { play(file) }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(label, maxLines = 1)
                        }
                    }
                    Note(tr("${shown.size} 个视频", "${shown.size} videos", "動画 ${shown.size} 件", "동영상 ${shown.size}개", "${shown.size} 個影片"))
                }
            }
            items(shown, key = { it.id }) { file ->
                val card = remember(file, index) { file.withPoster(index) }
                Poster(card, progress = history.progressOf(file.id)) { play(file) }
            }
        }
    }
}

/** 从哪个开始连着放：这里面最近没看完的；没有就第一个没看过的；都看过就从头。 */
internal fun startAt(shown: List<FileStat>, history: List<Watched>): Pair<FileStat, String>? {
    if (shown.isEmpty()) return null
    val byId = shown.associateBy { it.id }
    history.firstOrNull { it.resumable && it.fileId in byId }?.let {
        return byId.getValue(it.fileId) to tr("接着看", "Continue watching", "続きから再生", "이어 보기", "接著看")
    }
    val seen = history.mapTo(mutableSetOf()) { it.fileId }
    return (shown.firstOrNull { it.id !in seen } ?: shown.first()) to tr("连续播放", "Play all", "連続再生", "연속 재생", "連續播放")
}

private fun videoSorts() = listOf(
    Triple(VideoSort.NEW, tr("新的在前", "Newest first", "新しい順", "최신순", "新的在前"), Icons.Outlined.ArrowDownward),
    Triple(VideoSort.OLD, tr("旧的在前", "Oldest first", "古い順", "오래된 순", "舊的在前"), Icons.Outlined.ArrowUpward),
    Triple(VideoSort.NAME, tr("按名字", "By name", "名前順", "이름순", "按名字"), Icons.Outlined.SortByAlpha),
)

/** 这一部接着放时的列表：从哪个人物页看的就用那个人的，不知道就用有这一部的第一个人；都没有就只放这一部。 */
internal suspend fun playlistOf(data: ViewerData, file: FileStat, person: String): Pair<String, List<FileStat>> {
    val index = data.people.state.value.index
    val owner = index?.person(person) ?: index?.withVideo(file.id) ?: return "" to listOf(file)
    val videos = try {
        data.people.savedVideos(owner) ?: data.people.freshVideos(owner)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        data.failed(e)
        emptyList()
    }
    val sorted = arrangeVideos(videos, data.settings.flow.value.videoSort)
    return if (sorted.any { it.id == file.id }) owner.id to sorted else "" to listOf(file)
}
