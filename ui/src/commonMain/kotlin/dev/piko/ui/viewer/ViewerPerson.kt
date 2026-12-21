package dev.piko.ui.viewer

import dev.piko.shared.viewer.plugins.PluginHooks
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.screens.drive.rememberFolderPoster
import dev.piko.ui.theme.LocalAppearance
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.AccountBox
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.HighQuality
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PersonPin
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.SortByAlpha
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.outlined.UnfoldLess
import androidx.compose.material.icons.outlined.UnfoldMore
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.LoadFailure
import dev.piko.shared.viewer.LoadProblem
import dev.piko.shared.viewer.VideoSort
import dev.piko.shared.viewer.marks
import dev.piko.shared.viewer.ViewerWrites
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.Watched
import dev.piko.shared.viewer.arrangeVideos
import dev.piko.shared.viewer.isDraft
import dev.piko.ui.components.FullScreenLoading
import dev.piko.ui.components.PikoEmptyState
import dev.piko.ui.components.PikoScaffold
import dev.piko.ui.components.PikoTopBar
import dev.piko.ui.components.PinnedPriority
import dev.piko.ui.components.iconBarItem
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** 一个人的全部视频，不管文件在哪个文件夹。先显示手机上存着的，再换成网盘现在的。 */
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
    val person = state.index?.person(personId)
    var attempt by remember(personId, state.fileName, person?.videoIds) { mutableIntStateOf(0) }
    var videos by remember(personId) { mutableStateOf<List<FileStat>?>(null) }
    var checking by remember(personId) { mutableStateOf(false) }
    var problem by remember(personId) { mutableStateOf<LoadProblem?>(null) }
    val windows = dev.piko.ui.platform.LocalPikoPlatform.current.windowsInput
    var both by rememberSaveable(personId) { mutableStateOf(false) }
    var onlyUnwatched by rememberSaveable(personId) { mutableStateOf(false) }
    var onlyUncensored by rememberSaveable(personId) { mutableStateOf(false) }
    var onlySubtitled by rememberSaveable(personId) { mutableStateOf(false) }
    var detail by remember(personId) { mutableStateOf<FileStat?>(null) }
    var editing by remember(personId) { mutableStateOf<Editing?>(null) }
    var joined by remember(personId) { mutableStateOf(false) }
    var requestJasna by remember(personId) { mutableStateOf(false) }
    // 正在选视频；null 是没在选
    var picked by remember(personId) { mutableStateOf<Set<String>?>(null) }
    // 并到别人那里以后，这一页就没有了
    LaunchedEffect(joined, person == null) { if (joined && person == null) onBack() }
    LaunchedEffect(personId, attempt, person?.videoIds, state.fileName) {
        if (joined) return@LaunchedEffect
        try {
            problem = null
            if (data.people.state.value.index == null) data.refreshPeople()
            val now = data.people.state.value.index?.person(personId)
                ?: throw LoadFailure(data.people.state.value.problem ?: LoadProblem.GONE)
            if (videos == null || attempt == 0) data.people.knownVideos(now)?.let { videos = it }
            if (attempt > 0 || videos == null || data.people.needsCheck(now)) {
                checking = true
                videos = data.people.freshVideos(now)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failed = data.failed(e)
            // 索引里写着的已经摆出来了，没核对成不打扰；人点了重试才说
            if (videos == null || attempt > 0) problem = failed
        } finally {
            checking = false
        }
    }
    val index = state.index
    // 刚归到别人那里、拿掉的马上不列，不等网盘
    val membership = remember(person) { person?.takeIf { it.folderId == null }?.videoIds?.toHashSet() }
    val all = remember(videos, membership) {
        if (membership == null) videos else videos?.filter { it.id in membership }
    }
    val retry: () -> Unit = { if (!checking) attempt++ }
    val refresh = iconBarItem(
        icon = Icons.Outlined.CloudDownload,
        label = tr("从网盘核对影片", "Check videos on drive", "動画をドライブで確認", "", "從網盤核對影片"),
        onClick = retry,
        priority = 0,
        enabled = !checking,
        key = "check-videos",
    )
    val starred = personId in choices.favourites
    val star = iconBarItem(
        icon = if (starred) Icons.Filled.Star else Icons.Outlined.StarOutline,
        label = if (starred) tr("取消收藏", "Remove from favourites", "お気に入りから削除", "즐겨찾기 해제", "取消收藏") else tr("收藏", "Add to favourites", "お気に入りに追加", "즐겨찾기 추가", "收藏"),
        onClick = { data.settings.toggleFavourite(personId) },
        priority = PinnedPriority,
        key = "favourite",
    )
    val edit = iconBarItem(
        icon = Icons.Outlined.Edit,
        label = tr("改名、归类", "Rename or merge", "名前と分類", "이름과 분류", "改名、歸類"),
        onClick = { person?.let { editing = Editing.Menu(it) } },
        priority = PinnedPriority,
        key = "edit",
    )
    val editable = index?.editable == true && person != null && !person.isDraft
    val portraitLabel = tr("重新获取头像", "Choose a new portrait", "顔写真を選び直す", "프로필 사진 다시 고르기", "重新取得頭像")
    val portrait = iconBarItem(
        icon = Icons.Outlined.AccountBox,
        label = portraitLabel,
        onClick = { person?.let { editing = Editing.Portrait(it) } },
        priority = PinnedPriority,
        key = "portrait",
    )
    if (index != null) {
        EditPanels(data, index, editing, onChange = { editing = it }, onJoined = { joined = true }, onRemoving = { picked = null })
    }
    if (requestJasna) JasnaRequestDialog(data, personId) { requestJasna = false }
    val computer = iconBarItem(
        icon = Icons.Outlined.HighQuality,
        label = tr("交给电脑审核", "Send for PC review", "PC に確認を依頼", "PC 검토 요청", "交給電腦審核"),
        onClick = { requestJasna = true },
        priority = PinnedPriority,
        key = "computer-review",
    )
    val select = iconBarItem(
        icon = Icons.Outlined.Checklist,
        label = tr("选择", "Select", "選択", "선택", "選擇"),
        onClick = { picked = emptySet() },
        priority = PinnedPriority,
        key = "select",
    )
    // 播放过程中保持“没看完”的列表稳定。筛选、连播和批量选择使用同一份作品列表。
    val finished = remember(personId, onlyUnwatched, all != null) { history.filter { windows || it.finished }.mapTo(mutableSetOf()) { it.fileId } }
    val arranged = remember(all, choices.videoSort, onlyUnwatched, onlyUncensored, onlySubtitled, both, index, finished) {
        val matching = if (!both && !onlyUncensored && !onlySubtitled) all.orEmpty() else all.orEmpty().filter { file ->
            val marks = index.marks(file.id, file.name)
            (!both || marks.uncensored && marks.chinese) && (!onlyUncensored || marks.uncensored) && (!onlySubtitled || marks.subtitles)
        }
        arrangeVideos(matching, choices.videoSort, onlyUnwatched) { it in finished }
    }
    val shown = if (arranged.isEmpty()) arranged else key(personId, onlyUnwatched, onlyUncensored, onlySubtitled, both) {
        withPlugins(data, PluginHooks.VIDEOS, arranged) { list -> person?.let { personVideos(it, list) } }
    }
    val chosen = remember(picked, shown) { picked?.intersect(shown.mapTo(mutableSetOf()) { it.id }) }
    // 合演的：还归在别的人物下面的视频
    val shared = remember(index, person) { if (index != null && person != null) index.sharedVideos(person) else emptySet() }
    val bar = when {
        chosen != null -> listOfNotNull(
            iconBarItem(
                icon = Icons.Outlined.SelectAll,
                label = tr("全选", "Select all", "すべて選択", "모두 선택", "全選"),
                onClick = { picked = shown.mapTo(mutableSetOf()) { it.id } },
                priority = PinnedPriority,
                key = "all",
            ),
            iconBarItem(
                icon = Icons.Outlined.PersonPin,
                label = tr("只选独有的", "Only theirs", "本人だけの動画", "본인만 나오는 것", "只選獨有的"),
                onClick = { picked = shown.filter { it.id !in shared }.mapTo(mutableSetOf()) { it.id } },
                priority = PinnedPriority,
                key = "own",
            ).takeIf { shared.isNotEmpty() },
            if (choices.writes == ViewerWrites.VIEW) null else iconBarItem(
                icon = Icons.Outlined.Delete,
                label = tr("移到待删除", "Move to _待删除", "_待删除 に移動", "_待删除로 이동", "移到待刪除"),
                onClick = { editing = Editing.Remove(shown.filter { it.id in chosen }) },
                priority = PinnedPriority,
                destructive = true,
                enabled = chosen.isNotEmpty() && choices.writes != ViewerWrites.VIEW,
                key = "remove",
            ),
        )
        else -> listOfNotNull(star, refresh, select.takeIf { choices.writes != ViewerWrites.VIEW && !all.isNullOrEmpty() }, portrait.takeIf { editable && data.canChangePortrait(index) }, edit.takeIf { editable }, computer.takeIf { person != null && !person.isDraft && person.folderId == null })
    }
    val title = if (chosen != null) tr("已选 ${chosen.size} 个", "${chosen.size} selected", "${chosen.size} 件選択", "${chosen.size}개 선택", "已選 ${chosen.size} 個") else person?.name ?: personName
    PikoScaffold(topBar = { PikoTopBar(title = title, onBackClick = { if (chosen != null) picked = null else onBack() }, actions = bar) }) { padding ->
        val failed = problem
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
        // Avoid waking hundreds of videos on a brief visit. Use the actual display order.
        val firstPage = shown.take(12).map { it.id }
        LaunchedEffect(personId, firstPage) {
            if (firstPage.isEmpty()) return@LaunchedEffect
            delay(800)
            data.work?.let { work -> work.detached { work.warm.soon(firstPage) } }
        }
        val play: (FileStat) -> Unit = { file ->
            data.history.playingFrom(personId, shown.map { it.id })
            onPlay(file, shown)
        }
        if (index != null) detail?.let { video ->
            VideoDetails(data, index, video, { detail = null }, {
                detail = null
                editing = Editing.Video(it, person?.takeIf { editable })
            }, null) { selected ->
                detail = null
                if (shown.any { it.id == selected.id }) play(selected) else {
                    data.history.playingFrom("", emptyList())
                    onPlay(selected, listOf(selected))
                }
            }
        }
        val grid = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
        dev.piko.ui.components.PrefetchPosterPage(grid, shown, shown.size) { i -> shown.getOrNull(i)?.withPoster(index) }
        viewerShortcuts(grid, data, refresh = retry)
        val order = remember(shown) { shown.map { it.id } }
        val actions = movieActions(data, choices.videoFavourites, order, chosen.orEmpty(), { picked = it }) {
            if (index != null) detail = it else editing = Editing.Video(it, person?.takeIf { editable })
        }
        PosterGrid(padding, grid, if (windows) choices.details.columns else 0, onColumns = if (!windows) null else { n ->
            data.settings.change { it.copy(details = it.details.copy(columns = n)) }
        }, actions = actions) {
            item(key = "head", span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (chosen != null && windows) SelectionBar(chosen, actions, { id -> shown.firstOrNull { it.id == id } }) { picked = null }
                    if (choices.unifiedUi && chosen == null && person != null && index != null) {
                        val ios = LocalAppearance.current.iosUnified
                        shown.firstOrNull()?.let { first ->
                            ViewerBanner(first.withPoster(index), Modifier.widthIn(max = 420.dp).fillMaxWidth(),
                                title = if (ios) null else person.name, fullFrame = ios) { play(first) }
                        }
                        val covers by data.people.coverLinks.collectAsStateWithLifecycle()
                        val localHeads = data.work?.pictures?.localHeads?.collectAsStateWithLifecycle()?.value.orEmpty()
                        val card = remember(person, index, covers, localHeads) { personCard(person, index, covers, localHeads) }
                        val canEdit = editable && data.canChangePortrait(index)
                        val changePortrait = { editing = Editing.Portrait(person) }
                        val hint = if (canEdit) tr("点击头像查看候选", "Tap the portrait to review candidates", "画像をタップして候補を確認", "", "點擊頭像查看候選") else null
                        val summary: @Composable () -> Unit = {
                            SectionTitle(person.name)
                            if (person.also.isNotEmpty()) Note("别名 · ${person.also.joinToString("、")}")
                            Note("作品 ${person.videoIds.size} · 共同出演 ${shared.size} · ${person.kinds.joinToString { it.label }}")
                        }
                        if (ios) {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                val prefs = LocalPikoServices.current.preferences
                                val hidden by prefs.spoilerBlurFlow.collectAsStateWithLifecycle(initialValue = prefs.currentSnapshot.spoilerBlurEnabled)
                                PersonAvatar(
                                    person,
                                    if (!hidden && person.folderId != null && card.thumbnailLink.isBlank()) rememberFolderPoster(card) else card,
                                    hidden,
                                    Modifier.size(78.dp).clip(CircleShape).then(
                                        if (canEdit) Modifier.clickable(onClickLabel = portraitLabel, onClick = changePortrait) else Modifier
                                    ),
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    summary()
                                    if (hint != null) Note(hint)
                                }
                            }
                        } else summary()
                        Note("索引 ${index.updatedText.ifBlank { "时间未知" }} · " + when {
                            state.refreshing -> "同步中"
                            state.problem != null -> "刷新失败，显示本地资料"
                            state.checkedAt > 0 -> "已检查"
                            else -> "本地缓存"
                        })
                        if (index.people.any { it.id != person.id && it.name.equals(person.name, true) }) Note("存在同名人物，请在索引管理中核对。")
                        if (!ios) {
                            Poster(card, modifier = Modifier.width(78.dp)) { if (canEdit) changePortrait() }
                            if (hint != null) Note(hint)
                        }
                    }
                    ChipRow {
                        SortChip(videoSorts(), choices.videoSort) { sort -> data.settings.change { it.copy(videoSort = sort) } }
                        Chip(tr("无码", "Uncensored", "無修正", "", "無碼"), onlyUncensored) { onlyUncensored = !onlyUncensored }
                        if (windows) Chip("无码中字", both) { both = !both }
                        Chip(if (windows) "未观看" else tr("没看完", "Unwatched", "未視聴", "안 본 것", "沒看完"), onlyUnwatched) { onlyUnwatched = !onlyUnwatched }
                        if (index != null) {
                            Chip(tr("有字幕", "Subtitled", "字幕あり", "자막 있음", "有字幕"), onlySubtitled) { onlySubtitled = !onlySubtitled }
                        }
                    }
                    if (checking) Note(tr("正在核对网盘影片…", "Checking videos on drive…", "動画を確認中…", "", "正在核對網盤影片…"))
                    if (failed != null) ProblemLine(failed, onRetry = retry)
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
                Box {
                    Poster(
                        card, source = file,
                        progress = history.progressOf(file.id),
                        badge = if (choices.details.badges) index.marks(file.id, file.name).badge else null,
                        selected = chosen?.let { file.id in it },
                        onLongClick = { if (chosen == null && (choices.writes != ViewerWrites.VIEW || index?.editable == true)) editing = Editing.Video(file, person?.takeIf { editable }) },
                    ) {
                        if (chosen == null) play(file)
                        else picked = if (file.id in chosen) chosen - file.id else chosen + file.id
                    }
                    if (!windows && chosen == null && choices.unifiedUi && index != null) {
                        FilledTonalIconButton(onClick = { detail = file }, modifier = Modifier.align(Alignment.TopEnd)) {
                            Icon(Icons.Outlined.Info, contentDescription = tr("影片详情", "Video details", "動画の詳細", "동영상 상세", "影片詳情"))
                        }
                    }
                }
            }
        }
    }
}

/** 从哪个开始连着放：这里面最近没看完的；没有就第一个没看过的；都看过就从头。 */
private fun startAt(shown: List<FileStat>, history: List<Watched>): Pair<FileStat, String>? {
    if (shown.isEmpty()) return null
    val byId = shown.associateBy { it.id }
    history.firstOrNull { it.resumable && it.fileId in byId }?.let {
        return byId.getValue(it.fileId) to tr("接着看", "Continue watching", "続きから再生", "이어 보기", "接著看")
    }
    val seen = history.mapTo(mutableSetOf()) { it.fileId }
    return (shown.firstOrNull { it.id !in seen } ?: shown.first()) to tr("连续播放", "Play all", "連続再生", "연속 재생", "連續播放")
}

internal fun videoSorts() = listOf(
    Triple(VideoSort.NEW, tr("新的在前", "Newest first", "新しい順", "최신순", "新的在前"), Icons.Outlined.ArrowDownward),
    Triple(VideoSort.OLD, tr("旧的在前", "Oldest first", "古い順", "오래된 순", "舊的在前"), Icons.Outlined.ArrowUpward),
    Triple(VideoSort.LARGE, tr("大的在前", "Largest first", "大きい順", "큰 순", "大的在前"), Icons.Outlined.UnfoldMore),
    Triple(VideoSort.SMALL, tr("小的在前", "Smallest first", "小さい順", "작은 순", "小的在前"), Icons.Outlined.UnfoldLess),
    Triple(VideoSort.NAME, tr("按名字", "By name", "名前順", "이름순", "按名字"), Icons.Outlined.SortByAlpha),
)

/** 这一部接着放时的列表：从哪个人物页看的就用那个人的，不知道就用有这一部的第一个人；都没有就只放这一部。 */
internal suspend fun playlistOf(data: ViewerData, file: FileStat, person: String): Pair<String, List<FileStat>> {
    val index = data.people.state.value.index
    val owner = index?.person(person) ?: index?.withVideo(file.id) ?: return "" to listOf(file)
    val videos = try {
        data.people.knownVideos(owner) ?: data.people.freshVideos(owner)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        data.failed(e)
        emptyList()
    }
    val arranged = arrangeVideos(videos, data.settings.flow.value.videoSort)
    val sorted = data.work?.plugins?.takeIf { it.has(PluginHooks.VIDEOS) }?.personVideos(owner, arranged) ?: arranged
    return if (sorted.any { it.id == file.id }) owner.id to sorted else "" to listOf(file)
}
