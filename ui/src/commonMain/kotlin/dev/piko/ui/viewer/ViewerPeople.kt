package dev.piko.ui.viewer

import dev.piko.shared.viewer.*
import dev.piko.shared.viewer.plugins.PluginHooks
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.outlined.FormatListNumbered
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.SortByAlpha
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.LoadProblem
import dev.piko.shared.viewer.PeopleIndex
import dev.piko.shared.viewer.PeopleSort
import dev.piko.shared.viewer.PeopleState
import dev.piko.shared.viewer.Person
import dev.piko.shared.viewer.PersonKind
import dev.piko.shared.viewer.SearchTerms
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.arrangePeople
import dev.piko.shared.viewer.matchingPeople
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.FullScreenLoading
import dev.piko.ui.components.PikoEmptyState
import dev.piko.ui.components.PikoScaffold
import dev.piko.ui.components.PikoTopBar
import dev.piko.ui.components.RefreshBox
import dev.piko.ui.components.SearchHistoryRow
import dev.piko.ui.screens.drive.rememberFolderPoster
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import dev.piko.shared.viewer.libraryVideoIds
import dev.piko.shared.viewer.isDraft
import dev.piko.ui.navigation.MainTab
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.nihildigit.pikpak.imageThumbnailUrlOf
import io.github.nihildigit.pikpak.videoThumbnailUrlOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

/** 人物和片库共用搜索词，各自保留筛选和阅读位置。 */
@Composable
internal fun PeopleTab(data: ViewerData, scrollToTop: Int, onOpenPerson: (Person) -> Unit, onPlay: (FileStat, List<FileStat>) -> Unit, library: Boolean = false, openFiles: (() -> Unit)? = null) {
    val client by LocalPikoServices.current.clientManager.currentClient.collectAsStateWithLifecycle()
    val state by data.people.state.collectAsStateWithLifecycle()
    val covers by data.people.coverLinks.collectAsStateWithLifecycle()
    // 刚换的大头照，网盘还没生成缩略图时用手机上存的那份
    val localHeadsFlow = remember(data) { data.work?.pictures?.localHeads ?: kotlinx.coroutines.flow.MutableStateFlow<Map<String, String>>(emptyMap()) }
    val localHeads by localHeadsFlow.collectAsStateWithLifecycle()
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    var section by rememberSaveable(library) { mutableStateOf(if (library) "videos" else "people") }
    var missing by rememberSaveable { mutableStateOf(false) }
    var peopleMark by rememberSaveable { mutableStateOf(VideoFilter.ALL) }
    var unseen by rememberSaveable { mutableStateOf(false) }
    var frequent by rememberSaveable { mutableStateOf(false) }
    var editing by remember(client?.account) { mutableStateOf<Editing?>(null) }
    var detail by remember(client?.account) { mutableStateOf<FileStat?>(null) }
    val ios = dev.piko.ui.theme.LocalAppearance.current.iosUnified
    var more by rememberSaveable(library) { mutableStateOf(false) }
    val filters = choices.details.library
    fun update(next: LibraryFilters) = data.settings.change { it.copy(details = it.details.copy(library = next)) }
    val mode = when {
        library -> if (filters.saved) "saved" else "videos"
        MainTab.unified -> section
        else -> "people"
    }
    val history by data.history.flow.collectAsStateWithLifecycle()
    val query by data.libraryQuery.collectAsStateWithLifecycle()
    var kind by rememberSaveable { mutableStateOf<PersonKind?>(null) }
    val scope = rememberCoroutineScope()
    val grid = rememberLazyGridState()
    val search = remember { FocusRequester() }
    val windows = dev.piko.ui.platform.LocalPikoPlatform.current.windowsInput
    val activeFilters = if (library) filters.copy(saved = false, unseen = false, sort = VideoSort.NEW) != LibraryFilters()
        else missing || unseen || kind != null || peopleMark != VideoFilter.ALL
    var selection by remember(client?.account, filters, query) { mutableStateOf(emptySet<String>()) }
    val focus = LocalFocusManager.current
    var typing by remember { mutableStateOf(false) }
    // 点那一排时输入框可能先失去焦点：晚一点再收，免得点不着
    var recalling by remember { mutableStateOf(false) }
    LaunchedEffect(typing) {
        if (!typing) delay(400)
        recalling = typing
    }
    LaunchedEffect(client?.account) {
        val owner = client?.account ?: return@LaunchedEffect
        data.refreshPeople()
        // Ignore the temporary clearing of problem while a request is running.
        // Only one delayed recheck per failure streak, never a polling loop.
        data.people.state.filter { !it.refreshing }
            .map { it.problem?.retryIndexRead == true }
            .distinctUntilChanged()
            .collect { retryable ->
                if (!retryable) return@collect
                delay(5_000)
                val current = data.people.state.value
                if (client?.account == owner && !current.refreshing && current.problem?.retryIndexRead == true) {
                    data.refreshPeople()
                }
            }
    }
    ScrollToTop(scrollToTop, grid)
    val refresh: () -> Unit = { scope.launch { data.refreshPeople(force = true) } }

    viewerShortcuts(grid, data, search.takeIf { state.index != null }, typing, refresh)
    PikoScaffold(topBar = {
        val title = if (library) MainTab.LIBRARY.title else MainTab.PEOPLE.title
        if (ios) IosHeader(title) {
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                if (openFiles != null) IconButton(onClick = openFiles) { Icon(IosLines.drive, "浏览网盘") }
                if (library) SortChip(videoSorts(), filters.sort) { update(filters.copy(sort = it)) }
                else SortChip(peopleSorts(), choices.peopleSort) { sort ->
                    frequent = false
                    data.settings.change { it.copy(peopleSort = sort) }
                }
                IconButton(onClick = {
                    more = !more
                    scope.launch { grid.scrollToItem(0) }
                }) { Icon(IosLines.settings, if (more) "收起筛选" else "筛选") }
            }
        } else PikoTopBar(title = title)
    }) { padding ->
        val index = state.index
        val problem = state.problem
        when {
            index == null && problem != null && !state.refreshing -> ProblemPage(problem, padding, refresh)
            index == null -> FullScreenLoading(Modifier.padding(padding))
            index.people.isEmpty() && index.files.isEmpty() -> PikoEmptyState(
                title = tr("还没有人物", "No people yet", "人物がありません", "인물이 없습니다", "還沒有人物"),
                description = (problem ?: LoadProblem.NO_INDEX).label,
                actionText = tr("重试", "Retry", "再試行", "다시 시도", "重試"),
                onActionClick = refresh,
                modifier = Modifier.padding(padding).fillMaxSize(),
            )
            else -> RefreshBox(isRefreshing = state.refreshing, onRefresh = refresh, modifier = Modifier.padding(padding)) {
                val kinds = remember(index) { PersonKind.entries.filter { it in index.kinds } }
                val shownKind = if (library) kinds.firstOrNull { it.wire == filters.kind } else kind?.takeIf { it in kinds }
                fun selectKind(next: PersonKind?) {
                    if (library) update(filters.copy(kind = next?.wire.orEmpty())) else kind = next
                }
                val counts = remember(history, index) { history.groupingBy { index.withVideo(it.fileId)?.id ?: it.person }.eachCount() }
                // 返回人物页时，只有页头的空网格会把已恢复的行号和行内偏移压回顶部。
                // 无搜索词时直接使用索引，有搜索词时等首批结果再布局，空结果仍正常显示筛选栏。
                val initialPeople = when {
                    library -> emptyList()
                    query.isBlank() -> index.people
                    else -> null
                }
                val candidates = produceState<List<Person>?>(initialPeople, index, query, library) {
                    value = initialPeople ?: withContext(Dispatchers.Default) { index.matchingPeople(query) }
                }.value ?: return@RefreshBox
                val eligible by produceState<Set<String>?>(null, peopleMark, unseen, index, history) {
                    value = if (peopleMark == VideoFilter.ALL && !unseen) null else withContext(Dispatchers.Default) {
                        val seen = history.mapTo(hashSetOf()) { it.fileId }
                        index.people.filter { person ->
                            person.videoIds.any { id ->
                                (!unseen || id !in seen) && index.marks(id, index.files[id]?.name.orEmpty()).matches(peopleMark)
                            }
                        }.mapTo(hashSetOf()) { it.id }
                    }
                }
                val arranged = remember(eligible, candidates, shownKind, choices.peopleSort, choices.favourites, mode, missing, frequent, counts, library) {
                    if (library) emptyList() else {
                        val filtered = arrangePeople(candidates, "", shownKind, choices.peopleSort, choices.favourites)
                            .filter { (eligible?.contains(it.id) != false) && (mode != "saved" || it.id in choices.favourites) && (!missing || it.avatarHash.isBlank()) }
                        if (frequent && ios) filtered.filter { (counts[it.id] ?: 0) > 0 }.sortedByDescending { counts[it.id] }
                        else if (frequent) filtered.sortedByDescending { counts[it.id] ?: 0 } else filtered
                    }
                }
                // 插件可以再筛、再排（见 plugins/Plugins.kt）
                val shown = withPlugins(data, PluginHooks.PEOPLE, arranged) { sortPeople(it, choices.favourites) }
                val progress = remember(history) { history.associateBy { it.fileId } }
                val saved = choices.videoFavourites.takeIf { mode == "saved" }
                val watched = progress.keys.takeIf { filters.unseen }
                val folder = filters.folder
                val folders by produceState<Map<String, String>>(emptyMap(), index, library) {
                    if (library) value = withContext(Dispatchers.Default) {
                        data.work?.localCatalog()?.videos?.associate { (row, path) -> row.id to path }.orEmpty()
                    }
                }
                val activeFolder = remember(folder, folders) { folder?.takeIf { it in folders.values } }
                val videos = produceState<List<String>?>(if (ios && library) null else emptyList(),
                    index, mode, query, saved, filters, watched, shownKind, activeFolder, folders) {
                    if (library) value = withContext(Dispatchers.Default) {
                        val allowed = shownKind?.let { k -> index.people.filter { k in it.kinds }.flatMap { it.videoIds }.toHashSet() }
                        index.libraryVideoIds(query, saved, watched = watched, unseenOnly = filters.unseen, filters = filters).filter { (allowed == null || it in allowed) && (activeFolder == null || folders[it] == activeFolder) }
                    }
                }.value ?: return@RefreshBox
                EditPanels(data, index, editing, onChange = { editing = it })
                fun playVideo(selected: FileStat) {
                    data.history.playingFrom("", emptyList())
                    scope.launch {
                        val queue = withContext(Dispatchers.Default) { videos.mapNotNull(index::file) }
                        onPlay(selected, if (queue.any { it.id == selected.id }) queue else listOf(selected))
                    }
                }
                detail?.let { video ->
                    VideoDetails(data, index, video, { detail = null }, { detail = null; editing = Editing.Video(it, index.withVideo(it.id)) },
                        { detail = null; onOpenPerson(it) }) { selected ->
                        detail = null
                        playVideo(selected)
                    }
                }
                if (library) {
                    dev.piko.ui.components.PrefetchPosterPage(grid, videos, videos.size) { i ->
                        videos.getOrNull(i)?.let(index::file)?.withPoster(index)
                    }
                } else {
                    dev.piko.ui.components.PrefetchPosterPage(grid, shown, shown.size) { i ->
                        shown.getOrNull(i)?.let { personCard(it, index, covers, localHeads, portraitOnly = ios) }
                    }
                }
                val actions = if (!library) null else movieActions(data, choices.videoFavourites, videos, selection,
                    { selection = it.orEmpty() }) { detail = it }
                val names = remember(shown, windows) { if (windows) shown.map { it.name } else emptyList() }
                PosterGrid(PaddingValues(), grid, if (ios && !library && choices.details.columns == 0) 3 else choices.details.columns, onColumns = { n ->
                    data.settings.change { it.copy(details = it.details.copy(columns = n)) }
                }, actions = actions, letters = names) {
                    item(key = "head", span = { GridItemSpan(maxLineSpan) }) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (selection.isNotEmpty()) SelectionBar(selection, actions, index::file) { selection = emptySet() }
                            @Composable fun quickFilters() = ChipRow {
                                fun choose(next: String) {
                                    if (ios) {
                                        if (library) update(filters.copy(saved = next == "saved", unseen = next == "unseen"))
                                        else {
                                            section = if (next == "saved") next else "people"
                                            frequent = next == "frequent"
                                        }
                                    } else if (library) update(filters.copy(saved = next == "saved")) else section = next
                                    scope.launch { grid.scrollToItem(0) }
                                }
                                if (!library) Chip(if (ios) "全部" else tr("人物", "People", "人物", "", "人物"), mode == "people" && (!ios || !frequent)) { choose("people") }
                                if (library) Chip(tr("全部影片", "All videos", "すべての動画", "", "全部影片"), mode == "videos" && (!ios || !filters.unseen)) { choose("videos") }
                                Chip(tr("收藏", "Favourites", "お気に入り", "", "收藏"), mode == "saved") { choose("saved") }
                                if (ios) {
                                    if (library) Chip("未观看", filters.unseen) { choose("unseen") }
                                    else Chip("常看", frequent) { choose("frequent") }
                                    if (activeFilters && !more) Chip("筛选已启用", true) { more = true }
                                }
                            }
                            if (MainTab.unified && !ios) quickFilters()
                            val hint = if (!library) tr("人物、别名、影片或标签", "Person or alias", "人物・別名", "", "人物或別名")
                                else tr("影片、编号或人物", "Title, code or person", "動画・番号・人物", "", "影片、編號或人物")
                            OutlinedTextField(
                                value = query,
                                onValueChange = { data.libraryQuery.value = it },
                                singleLine = true,
                                label = if (ios) null else ({ Text(hint) }),
                                placeholder = if (ios) ({ Text(hint) }) else null,
                                leadingIcon = if (ios) ({ Icon(Icons.Outlined.Search, "搜索") }) else null,
                                shape = if (ios) RoundedCornerShape(24.dp) else OutlinedTextFieldDefaults.shape,
                                colors = if (ios) OutlinedTextFieldDefaults.colors(
                                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                                    unfocusedBorderColor = Color.Transparent,
                                ) else OutlinedTextFieldDefaults.colors(),
                                trailingIcon = if (query.isEmpty()) {
                                    null
                                } else {
                                    {
                                        IconButton(onClick = {
                                            SearchTerms.people.add(query)
                                            data.libraryQuery.value = ""
                                        }) { Icon(Icons.Outlined.Close, contentDescription = tr("清除", "Clear", "消去", "지우기", "清除")) }
                                    }
                                },
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                                modifier = Modifier.fillMaxWidth().focusRequester(search).onFocusChanged {
                                    if (typing && !it.isFocused) SearchTerms.people.add(query)
                                    typing = it.isFocused
                                },
                            )
                            if ((typing || recalling) && query.isEmpty()) SearchHistoryRow(SearchTerms.people) { data.libraryQuery.value = it }
                            if (ios) quickFilters()
                            if (!library && (!ios || more)) ChipRow {
                                Chip("缺头像", missing) { missing = !missing }
                                if (!ios) Chip("常看优先", frequent) { frequent = !frequent }
                                if (!ios) SortChip(peopleSorts(), choices.peopleSort) { sort -> frequent = false; data.settings.change { it.copy(peopleSort = sort) } }
                            }
                            if (!library && (windows || (ios && more))) ChipRow {
                                VideoFilter.entries.take(4).forEach { mark ->
                                    Chip(mark.label, mark == peopleMark) { peopleMark = mark }
                                }
                                Chip("未观看", unseen) { unseen = !unseen }
                            }
                            if (!library && !windows && (!ios || more) && choices.peopleSort == PeopleSort.NAME && !frequent) ChipRow {
                                val letters = remember(shown) { shown.map { it.name.firstOrNull()?.uppercaseChar()?.takeIf { c -> c in 'A'..'Z' } ?: '#' } }
                                letters.distinct().sorted().forEach { c ->
                                    Chip(c.toString(), false) { scope.launch { grid.scrollToItem(letters.indexOf(c) + 1) } }
                                }
                            }
                            if (!ios || more) ChipRow {
                                if (kinds.isNotEmpty()) {
                                    Chip(tr("全部", "All", "すべて", "전체", "全部"), shownKind == null) { selectKind(null) }
                                    kinds.forEach { each -> Chip(each.label, shownKind == each) { selectKind(if (shownKind == each) null else each) } }
                                }
                            }
                            if (problem != null) {
                                val cached = tr("云端索引刷新失败，正在显示本地副本", "Showing a saved copy because the index refresh failed",
                                    "索引を更新できないため保存済みの内容を表示しています", "", "雲端索引重新整理失敗，正在顯示本機副本")
                                ProblemLine(problem, if (index.fromFolders) problem.label else if (ios) "$cached，${problem.label}" else "$cached · ${problem.label}", refresh)
                            }
                            if (library) {
                                if (!ios || more) {
                                    if (folders.isNotEmpty()) {
                                        val paths = remember(folders) { folders.values.distinct().sorted() }
                                        var choosing by remember { mutableStateOf(false) }
                                        ChipRow { Chip(activeFolder ?: "所有文件夹", activeFolder != null) { choosing = true } }
                                        if (choosing) LibraryFolders(paths, { choosing = false }) { update(filters.copy(folder = it)); choosing = false }
                                    }
                                    ChipRow {
                                        if (!ios) Chip("未观看", filters.unseen) { update(filters.copy(unseen = !filters.unseen)) }
                                        if (!ios) SortChip(videoSorts(), filters.sort) { update(filters.copy(sort = it)) }
                                        androidx.compose.material3.TextButton(onClick = {
                                            update(LibraryFilters())
                                            data.libraryQuery.value = ""
                                        }) { Text("清空筛选") }
                                    }
                                    LibraryChips(index, filters, ::update)
                                }
                                Note(when {
                                    index.files.isEmpty() -> "请先生成影片索引"
                                    videos.isEmpty() -> "没有匹配的影片，可清空筛选"
                                    ios -> "${videos.size} 部影片"
                                    else -> "${videos.size} 部影片 · 长按或右键查看操作"
                                })
                            } else if (ios) Note(if (shown.isEmpty()) "没有匹配的人物" else "${shown.size} 人")
                            else Note(statusText(state, index, shown.size))
                        }
                    }
                    items(videos, key = { "video/$it" }) { id ->
                        val video = remember(index, id) { index.file(id) } ?: return@items
                        val entry = progress[video.id]
                        Poster(video.withPoster(index), source = video, starred = video.id in choices.videoFavourites,
                            progress = entry?.let { if (it.finished) 1f else it.progress },
                            badge = if (choices.details.badges) index.marks(id, video.name).badge else null,
                            onLongClick = { detail = video }) {
                            if (windows) playVideo(video) else detail = video
                        }
                    }
                    items(shown, key = { "person/${it.id}" }) { person ->
                        val card = remember(person, covers, index, localHeads, ios) { personCard(person, index, covers, localHeads, portraitOnly = ios) }
                        Poster(
                            file = if (!ios && person.folderId != null && card.thumbnailLink.isBlank()) rememberFolderPoster(card) else card,
                            person = person, starred = person.id in choices.favourites,
                            onLongClick = { if (index.editable && !person.isDraft) editing = Editing.Menu(person) else data.settings.toggleFavourite(person.id) },
                        ) {
                            SearchTerms.people.add(query)
                            onOpenPerson(person)
                        }
                    }
                }
            }
        }
    }
}

/** iOS 头像独立加载，禁止把作品封面或视频缩略图当作人物照片。 */
internal fun personCard(person: Person, index: PeopleIndex, covers: Map<String, String>, localHeads: Map<String, String> = emptyMap(), portraitOnly: Boolean = false): FileStat {
    val latest = person.videoIds.firstOrNull()
    val picture = if (portraitOnly) person.avatarHash else person.avatarHash.ifBlank {
        person.videoIds.firstNotNullOfOrNull { index.posters[it]?.takeIf(String::isNotBlank) }.orEmpty()
    }
    return FileStat(
        kind = FileKind.FOLDER,
        id = person.folderId ?: person.id,
        name = if (person.videoIds.isEmpty()) person.name else "${person.name}（${person.videoIds.size}）",
        thumbnailLink = when {
            person.avatarHash.isNotBlank() && localHeads[person.avatarHash.uppercase()] != null -> localHeads.getValue(person.avatarHash.uppercase())
            picture.isNotBlank() -> imageThumbnailUrlOf(picture, large = true)
            portraitOnly -> ""
            else -> index.files[latest]?.hash?.takeIf { it.isNotBlank() }?.let { videoThumbnailUrlOf(it, large = true) } ?: covers[latest].orEmpty()
        },
    )
}

private fun peopleSorts() = listOf(
    Triple(PeopleSort.LATEST, tr("最近更新", "Recently updated", "更新順", "최근 업데이트", "最近更新"), Icons.Outlined.Schedule),
    Triple(PeopleSort.COUNT, tr("视频最多", "Most videos", "動画の多い順", "동영상 많은 순", "影片最多"), Icons.Outlined.FormatListNumbered),
    Triple(PeopleSort.NAME, tr("按名字", "By name", "名前順", "이름순", "按名字"), Icons.Outlined.SortByAlpha),
)

internal val PersonKind.label: String
    get() = when (this) {
        PersonKind.PERSON -> tr("人物", "People", "人物", "인물", "人物")
        PersonKind.CODE -> tr("番号主演", "Coded titles", "品番の出演者", "품번 출연자", "番號主演")
        PersonKind.WESTERN -> tr("欧美", "Western", "欧米", "서양", "歐美")
        PersonKind.UNNAMED -> tr("未命名", "Unnamed", "名前なし", "이름 없음", "未命名")
        PersonKind.OTHER -> tr("其他", "Other", "その他", "기타", "其他")
    }

private fun statusText(state: PeopleState, index: PeopleIndex, shown: Int): String = when {
    index.fromFolders -> tr("先按“按人物”文件夹列出 · $shown 人", "Showing folders · $shown", "フォルダーを表示 · $shown", "폴더로 표시 · $shown", "先按「按人物」資料夾列出 · $shown 人")
    state.checkedAt == 0L -> tr("本地缓存 · 索引 ${index.updatedText} · $shown 人", "Saved copy · ${index.updatedText} · $shown", "保存済み · ${index.updatedText} · $shown", "저장된 사본 · ${index.updatedText} · $shown", "本機快取 · 索引 ${index.updatedText} · $shown 人")
    else -> tr("索引 ${index.updatedText} · $shown 人", "Index ${index.updatedText} · $shown", "索引 ${index.updatedText} · $shown", "색인 ${index.updatedText} · $shown", "索引 ${index.updatedText} · $shown 人")
}

@Composable
internal fun FilterMarks(current: VideoFilter, quick: Boolean, choose: (VideoFilter) -> Unit) {
    ChipRow {
        VideoFilter.entries.take(if (quick) 4 else VideoFilter.entries.size).forEach { filter ->
            Chip(filter.label, filter == current) { choose(filter) }
        }
    }
}

@Composable
private fun LibraryChips(index: PeopleIndex, filters: LibraryFilters, change: (LibraryFilters) -> Unit) {
    FilterMarks(filters.mark, false) { change(filters.copy(mark = it)) }
    var dimension by remember { mutableStateOf("") }
    val selected = index.person(filters.person)
    ChipRow {
        Chip(selected?.name ?: "人物", filters.person.isNotEmpty()) { dimension = "人物" }
        Chip(filters.year.ifEmpty { "入库年份" }, filters.year.isNotEmpty()) { dimension = "入库年份" }
        Chip(filters.resolution.takeIf { it > 0 }?.let { if (it == 480) "低于 720p" else "${it}p" } ?: "分辨率",
            filters.resolution > 0) { dimension = "分辨率" }
    }
    if (dimension.isEmpty()) return
    val options = remember(index, dimension) {
        when (dimension) {
            "人物" -> index.people.groupBy { it.name }.flatMap { (name, people) ->
                people.map { (if (people.size == 1) name else "$name · ${it.id}") to it.id }
            }.sortedBy { it.first }.toMap()
            "入库年份" -> index.files.values.map { it.created.take(4) }.filter { it.length == 4 && it.all(Char::isDigit) }
                .distinct().sortedDescending().associateWith { it }
            else -> index.files.values.map { it.resolution }.filter { it > 0 }.distinct().sortedDescending()
                .associate { (if (it == 480) "低于 720p" else "${it}p") to it.toString() }
        }
    }
    LibraryFolders(options.keys.toList(), { dimension = "" }, dimension) { label ->
        val value = options[label].orEmpty()
        change(when (dimension) {
            "人物" -> filters.copy(person = value)
            "入库年份" -> filters.copy(year = value)
            else -> filters.copy(resolution = value.toIntOrNull() ?: 0)
        })
        dimension = ""
    }
}
