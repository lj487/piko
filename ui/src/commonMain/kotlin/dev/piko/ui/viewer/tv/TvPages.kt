package dev.piko.ui.viewer.tv

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.data.repository.isPlayableVideo
import dev.piko.shared.data.PikoFileSortOrder
import dev.piko.shared.data.isPikoInternalFolderName
import dev.piko.shared.viewer.LoadProblem
import dev.piko.shared.viewer.PeopleSort
import dev.piko.shared.viewer.PersonKind
import dev.piko.shared.viewer.VideoSort
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.Watched
import dev.piko.shared.viewer.arrangePeople
import dev.piko.shared.viewer.arrangeVideos
import dev.piko.shared.viewer.recentAdded
import dev.piko.shared.viewer.toFile
import dev.piko.shared.viewer.plugins.PluginHooks
import dev.piko.shared.viewer.plugins.PluginKind
import dev.piko.shared.viewer.plugins.RecentItem
import dev.piko.shared.viewer.plugins.ViewerTuning
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.FullScreenLoading
import dev.piko.ui.components.PosterSpoilerBlur
import dev.piko.ui.components.SpoilerThumbnail
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.screens.drive.rememberFolderPoster
import dev.piko.ui.components.fileVisual
import dev.piko.ui.viewer.label
import dev.piko.ui.viewer.personCard
import dev.piko.ui.viewer.playlistOf
import dev.piko.ui.viewer.progressOf
import dev.piko.ui.viewer.rememberPersonVideos
import dev.piko.ui.viewer.startAt
import dev.piko.ui.viewer.statusText
import dev.piko.ui.viewer.withPoster
import dev.piko.ui.viewer.withPlugins
import dev.piko.ui.viewer.NO_ROWS
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val FOCUS_SHAPE = RoundedCornerShape(14.dp)
private const val COLUMNS = 6

/** 一张海报在网格里的样子。[key] 在一页里不重复。 */
internal class TvCard(
    val key: String,
    val file: FileStat,
    val title: String,
    val progress: Float? = null,
    val starred: Boolean = false,
    val onLongClick: (() -> Unit)? = null,
    val onClick: () -> Unit,
)

@Composable
internal fun TvAction(label: String, modifier: Modifier = Modifier, selected: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    Text(
        label,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.titleMedium,
        color = when {
            focused -> colors.onPrimary
            !enabled -> colors.onSurface.copy(alpha = 0.4f)
            selected -> colors.onSecondaryContainer
            else -> colors.onSurface
        },
        modifier = modifier
            .clip(FOCUS_SHAPE)
            .background(if (focused) colors.primary else if (selected) colors.secondaryContainer else Color.Transparent)
            .combinedClickable(source, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 10.dp),
    )
}

@Composable
private fun TvPoster(card: TvCard, modifier: Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    val file = rememberFolderPoster(card.file)
    val picture = remember(file) { file.fileVisual().thumbnail }
    var broken by remember(picture) { mutableStateOf(false) }
    Column(
        modifier
            .scale(if (focused) 1.06f else 1f)
            .combinedClickable(source, indication = null, onLongClick = card.onLongClick, onClick = card.onClick)
            .padding(6.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .border(4.dp, if (focused) colors.primary else Color.Transparent, FOCUS_SHAPE)
                .padding(4.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.surfaceContainerHighest),
        ) {
            Icon(
                if (file.isFolder) Icons.Outlined.Folder else Icons.Outlined.Movie,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Center).size(48.dp),
            )
            val shown = picture
            if (shown != null && shown != "" && !broken) {
                SpoilerThumbnail(
                    model = shown,
                    isBlurred = false,
                    blur = PosterSpoilerBlur,
                    modifier = Modifier.fillMaxSize(),
                    stableId = file.hash.ifBlank { file.id },
                    onError = { broken = true },
                )
            }
            if (card.starred) {
                Icon(Icons.Filled.Star, contentDescription = null, tint = colors.primary, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).size(24.dp))
            }
            card.progress?.takeIf { it > 0f }?.let { value ->
                LinearProgressIndicator(progress = { value }, modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(5.dp))
            }
        }
        Text(card.title, maxLines = if (focused) 2 else 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 6.dp))
    }
}

/** 海报网格。[focus] 为真时焦点落到上次停的那张，没有就第一张。[sections] 的每一段一个标题。 */
@Composable
internal fun TvGrid(
    page: String,
    memory: TvFocusMemory,
    focus: Boolean,
    sections: List<Pair<String?, List<TvCard>>>,
    state: LazyGridState = rememberLazyGridState(),
    head: LazyGridScope.() -> Unit = {},
) {
    val requester = remember(page) { FocusRequester() }
    val cards = sections.flatMap { it.second }
    val target = remember(page, cards.isNotEmpty()) { memory[page]?.takeIf { last -> cards.any { it.key == last } } ?: cards.firstOrNull()?.key }
    LaunchedEffect(page, focus, target) {
        if (!focus || target == null) return@LaunchedEffect
        // 等那一张摆出来；海报多的时候第一帧还没有
        repeat(10) {
            delay(50)
            if (runCatching { requester.requestFocus() }.isSuccess) return@LaunchedEffect
        }
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(COLUMNS),
        state = state,
        contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 40.dp, bottom = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        head()
        sections.forEach { (title, list) ->
            if (title != null && list.isNotEmpty()) {
                item(key = "title-$title", span = { GridItemSpan(maxLineSpan) }) { Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 8.dp, top = 8.dp)) }
            }
            items(list, key = { it.key }) { card ->
                TvPoster(
                    card,
                    (if (card.key == target) Modifier.focusRequester(requester) else Modifier).onFocusChanged { if (it.hasFocus) memory[page] = card.key },
                )
            }
        }
    }
}

private fun LazyGridScope.full(key: String, content: @Composable () -> Unit) = item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }

@Composable
internal fun TvMessage(text: String, retry: (() -> Unit)? = null) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text, style = MaterialTheme.typography.titleLarge)
        if (retry != null) {
            Spacer(Modifier.height(16.dp))
            TvAction(tv("重试", "Retry"), onClick = retry)
        }
    }
}

@Composable
internal fun TvPeople(data: ViewerData, memory: TvFocusMemory, focus: Boolean, open: (TvPage) -> Unit) {
    val client by LocalPikoServices.current.clientManager.currentClient.collectAsStateWithLifecycle()
    val state by data.people.state.collectAsStateWithLifecycle()
    val covers by data.people.coverLinks.collectAsStateWithLifecycle()
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    var kind by rememberSaveable { mutableStateOf<PersonKind?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(client?.account) { data.refreshPeople() }
    val retry: () -> Unit = { scope.launch { data.refreshPeople(force = true) } }
    val index = state.index
    val problem = state.problem
    when {
        index == null && problem != null && !state.refreshing -> TvMessage(problem.label, retry)
        index == null -> FullScreenLoading()
        index.people.isEmpty() -> TvMessage((problem ?: LoadProblem.NO_INDEX).label, retry)
        else -> {
            val kinds = remember(index) { PersonKind.entries.filter { it in index.kinds } }
            val arranged = remember(index, kind, choices.peopleSort, choices.favourites) {
                arrangePeople(index.people, "", kind?.takeIf { it in kinds }, choices.peopleSort, choices.favourites)
            }
            // 插件可以再筛、再排，和手机一样
            val shown = withPlugins(data, PluginHooks.PEOPLE, arranged) { sortPeople(it, choices.favourites) }
            val cards = remember(shown, covers, choices.favourites) {
                shown.map { person ->
                    val card = personCard(person, index, covers)
                    TvCard(
                        key = person.id,
                        file = card,
                        title = card.name,
                        starred = person.id in choices.favourites,
                        onLongClick = { data.settings.toggleFavourite(person.id) },
                    ) { open(TvPage.Person(person.id, person.name)) }
                }
            }
            TvGrid("people", memory, focus, listOf(null to cards)) {
                full("head") {
                    Column(Modifier.padding(start = 8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PeopleSort.entries.forEach { sort ->
                                val label = when (sort) {
                                    PeopleSort.LATEST -> tv("最近更新", "Recent")
                                    PeopleSort.COUNT -> tv("视频最多", "Most videos")
                                    PeopleSort.NAME -> tv("按名字", "Name")
                                }
                                TvAction(label, selected = sort == choices.peopleSort) { data.settings.change { it.copy(peopleSort = sort) } }
                            }
                            kinds.forEach { each -> TvAction(each.label, selected = kind == each) { kind = if (kind == each) null else each } }
                        }
                        Text(
                            listOfNotNull(problem?.label, statusText(state, index, shown.size)).joinToString("，"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun TvPerson(data: ViewerData, page: TvPage.Person, memory: TvFocusMemory, play: (FileStat, List<FileStat>) -> Unit) {
    val loaded = rememberPersonVideos(data, page.id)
    val state by data.people.state.collectAsStateWithLifecycle()
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val history by data.history.flow.collectAsStateWithLifecycle()
    val index = state.index
    val all = loaded.videos
    val problem = loaded.problem
    if (all == null) {
        if (problem != null) TvMessage(problem.label, loaded.retry) else FullScreenLoading()
        return
    }
    if (all.isEmpty()) {
        TvMessage(problem?.label ?: tv("没有视频", "No videos"), loaded.retry)
        return
    }
    val arranged = remember(all, choices.videoSort) { arrangeVideos(all, choices.videoSort) }
    val shown = withPlugins(data, PluginHooks.VIDEOS, arranged) { list -> index?.person(page.id)?.let { personVideos(it, list) } }
    val start: (FileStat) -> Unit = { file ->
        data.history.playingFrom(page.id, shown.map { it.id })
        play(file, shown)
    }
    val cards = remember(shown, index, history) {
        shown.map { file -> TvCard(file.id, file.withPoster(index), file.name.substringBeforeLast('.'), history.progressOf(file.id)) { start(file) } }
    }
    Box(Modifier.fillMaxSize().padding(horizontal = 40.dp)) {
        TvGrid("person-${page.id}", memory, focus = true, listOf(null to cards)) {
            full("head") {
                Column(Modifier.padding(start = 8.dp)) {
                    Text("${page.name}  ${tv("${shown.size} 个视频", "${shown.size} videos")}", style = MaterialTheme.typography.headlineSmall)
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        startAt(shown, history)?.let { (file, label) -> TvAction("▶ $label") { start(file) } }
                        VideoSort.entries.forEach { sort ->
                            val label = when (sort) {
                                VideoSort.NEW -> tv("新的在前", "Newest")
                                VideoSort.OLD -> tv("旧的在前", "Oldest")
                                VideoSort.LARGE -> tv("大的在前", "Largest")
                                VideoSort.SMALL -> tv("小的在前", "Smallest")
                                VideoSort.NAME -> tv("按名字", "Name")
                            }
                            TvAction(label, selected = sort == choices.videoSort) { data.settings.change { it.copy(videoSort = sort) } }
                        }
                    }
                    if (problem != null) Text(problem.label, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
    }
}

@Composable
internal fun TvRecent(data: ViewerData, memory: TvFocusMemory, focus: Boolean, play: (FileStat, List<FileStat>) -> Unit) {
    val state by data.people.state.collectAsStateWithLifecycle()
    val history by data.history.flow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf<Map<String, FileStat?>>(emptyMap()) }
    LaunchedEffect(Unit) { data.refreshPeople() }
    val index = state.index
    val resume = remember(history) { history.filter { it.resumable }.take(18) }
    val seen = remember(history, resume) { history.filter { it !in resume }.take(18) }
    val unsorted by (data.work?.unsorted ?: NO_ROWS).collectAsStateWithLifecycle()
    // 没整理的照目录摆，不用问网盘
    val loose = remember(unsorted) { unsorted.associate { it.id to it.toFile() } }
    val listed = remember(index, unsorted) { recentAdded(index, unsorted, ViewerTuning.config.recentItems) }
    val added = withPlugins(data, PluginHooks.RECENT, listed) { ids ->
        recentAdded(
            ids.map { id ->
                val file = loose[id] ?: index?.file(id)
                RecentItem(id, file?.name.orEmpty(), data.work?.unsortedPath(id).orEmpty(), file?.createdTime.orEmpty(), file?.sizeBytes ?: 0L, id in loose)
            },
        )?.map { it.id }
    }
    val wanted = remember(resume, seen, added, loose) { (resume.map { it.fileId } + seen.map { it.fileId } + added).distinct().filter { it !in loose } }
    LaunchedEffect(wanted) {
        val missing = wanted.filter { it !in files }
        if (missing.isEmpty()) return@LaunchedEffect
        try {
            val found = data.videosById(missing).associateBy { it.id }
            files = files + missing.associateWith { found[it] }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            data.failed(e)
        }
    }
    if (wanted.isEmpty() && added.isEmpty()) {
        TvMessage(tv("还没有看过的", "Nothing watched yet"))
        return
    }
    fun start(file: FileStat, person: String) {
        scope.launch {
            val (owner, queue) = playlistOf(data, file, person)
            data.history.playingFrom(owner, if (owner.isEmpty()) emptyList() else queue.map { it.id })
            play(file, queue)
        }
    }
    fun cards(prefix: String, entries: List<Watched>) = entries.mapNotNull { entry ->
        val file = if (entry.fileId in files) files[entry.fileId] else FileStat(kind = FileKind.FILE, id = entry.fileId, name = entry.name)
        file?.let { TvCard("$prefix-${it.id}", it.withPoster(index), it.name.substringBeforeLast('.'), if (entry.finished) 1f else entry.progress) { start(it, entry.person) } }
    }
    TvGrid(
        "recent", memory, focus,
        listOf(
            tv("接着看", "Continue watching") to cards("resume", resume),
            tv("看过的", "Watched") to cards("seen", seen),
            tv("最近添加", "Recently added") to added.mapNotNull { loose[it] ?: files[it] }.map { file ->
                TvCard("added-${file.id}", file.withPoster(index), file.name.substringBeforeLast('.'), history.progressOf(file.id)) { start(file, "") }
            },
        ),
    )
}

@Composable
internal fun TvFolder(
    folderId: String,
    name: String,
    memory: TvFocusMemory,
    focus: Boolean,
    open: (TvPage) -> Unit,
    play: (FileStat, List<FileStat>) -> Unit,
) {
    val data = dev.piko.shared.viewer.ViewerMode.data ?: return
    val repository = LocalPikoServices.current.driveRepository
    val history by data.history.flow.collectAsStateWithLifecycle()
    val state by data.people.state.collectAsStateWithLifecycle()
    var attempt by remember { mutableIntStateOf(0) }
    var listed by remember(folderId) { mutableStateOf<List<FileStat>?>(null) }
    var failed by remember(folderId) { mutableStateOf<LoadProblem?>(null) }
    LaunchedEffect(folderId, attempt) {
        failed = null
        repository.listBrowsable(folderId, PikoFileSortOrder.NAME_ASC)
            .onSuccess { files -> listed = files.filter { !it.trashed && !isPikoInternalFolderName(it.name) } }
            .onFailure { if (it is CancellationException) throw it else failed = data.failed(it) }
    }
    val all = listed
    val problem = failed
    when {
        all == null && problem != null -> TvMessage(problem.label) { attempt++ }
        all == null -> FullScreenLoading()
        else -> {
            val videos = remember(all) { all.filter { it.isPlayableVideo() } }
            val cards = remember(all, history, state.index) {
                all.filter { it.isFolder }.map { folder -> TvCard(folder.id, folder, folder.name) { open(TvPage.Folder(folder.id, folder.name)) } } +
                    videos.map { file -> TvCard(file.id, file.withPoster(state.index), file.name.substringBeforeLast('.'), history.progressOf(file.id)) { play(file, videos) } }
            }
            if (cards.isEmpty()) {
                TvMessage(tv("这里没有视频", "No videos here"))
            } else {
                TvGrid("folder-$folderId", memory, focus, listOf(null to cards)) {
                    full("head") { Text(name, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(start = 8.dp)) }
                }
            }
        }
    }
}

@Composable
internal fun TvMe(data: ViewerData) {
    val services = LocalPikoServices.current
    val platform = LocalPikoPlatform.current
    val scope = rememberCoroutineScope()
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val history by data.history.flow.collectAsStateWithLifecycle()
    val people by data.people.state.collectAsStateWithLifecycle()
    var confirming by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize().padding(top = 40.dp, start = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(TvTab.ME.title, style = MaterialTheme.typography.headlineSmall)
        TvAction(tv("连续播放：${if (choices.playNext) "开" else "关"}", "Play next: ${if (choices.playNext) "on" else "off"}")) {
            data.settings.change { it.copy(playNext = !it.playNext) }
        }
        TvAction(
            tv("人物索引：", "People index: ") + (people.problem?.label ?: people.index?.let { tv("${it.people.size} 人，按确认核对", "${it.people.size}, OK to check") } ?: tv("按确认核对", "OK to check")),
        ) { scope.launch { data.refreshPeople(force = true) } }
        // 第一次按变成“再按一次”，免得遥控器误触
        TvAction(
            if (confirming == "clear") tv("再按一次清空", "Press again to clear") else tv("清空观看记录（${history.size} 条）", "Clear watch history (${history.size})"),
            enabled = history.isNotEmpty(),
        ) {
            if (confirming == "clear") {
                data.history.clear()
                confirming = ""
            } else {
                confirming = "clear"
            }
        }
        TvPlugins(data)
        TvAction(if (confirming == "logout") tv("再按一次退出登录", "Press again to sign out") else tv("退出登录", "Sign out")) {
            if (confirming == "logout") services.clientManager.logout() else confirming = "logout"
        }
        Text(
            tv(
                "Piko 看片版 ${platform.appVersion}，修改自 NihilDigit/piko，AGPL-3.0。只看，不改网盘。",
                "Piko viewer ${platform.appVersion}, modified from NihilDigit/piko, AGPL-3.0. Read only.",
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 12.dp),
        )
        Text("https://github.com/lj487/piko", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 网盘 /_片库/插件 里的：设置放进去就生效，脚本在这里按确认开关。插件的按钮会改网盘，电视上不给。 */
@Composable
private fun TvPlugins(data: ViewerData) {
    val work = data.work ?: return
    val state by work.plugins.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    TvAction(tv("插件：${state.plugins.size} 个，按确认重新读取", "Plugins: ${state.plugins.size}, OK to read again")) {
        work.detached { work.plugins.refresh(force = true) }
    }
    state.problem?.let { Text(tv("网盘里的没读成：$it", "Could not read the drive: $it"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    state.plugins.forEach { plugin ->
        val label = when {
            plugin.kind == PluginKind.SETTINGS -> plugin.name + tv(if (plugin.problem == null) "：设置，已生效" else "：${plugin.problem}", if (plugin.problem == null) ": settings, applied" else ": ${plugin.problem}")
            plugin.problem != null -> plugin.name + "：" + plugin.problem
            else -> plugin.name + tv(if (plugin.enabled) "：脚本，开着" else "：脚本，关着", if (plugin.enabled) ": script, on" else ": script, off")
        }
        if (plugin.kind == PluginKind.SCRIPT) {
            TvAction(label, selected = plugin.enabled) { scope.launch { work.plugins.enable(plugin.name, !plugin.enabled) } }
        } else {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
