package dev.piko.ui.viewer

import androidx.compose.material.icons.outlined.Search

import dev.piko.shared.viewer.*
import dev.piko.ui.navigation.MainTab
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.clickable
import androidx.compose.runtime.saveable.rememberSaveable
import dev.piko.shared.viewer.plugins.PluginHooks
import dev.piko.shared.viewer.plugins.RecentItem
import dev.piko.shared.viewer.plugins.ViewerTuning
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.CatalogRow
import dev.piko.shared.viewer.Person
import dev.piko.shared.viewer.libraryVideoIds
import dev.piko.shared.viewer.matchingPeople
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.piko.shared.viewer.LoadProblem
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.Watched
import dev.piko.shared.viewer.recentAdded
import dev.piko.shared.viewer.toFile
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDialogConfirm
import dev.piko.ui.components.PikoEmptyState
import dev.piko.ui.components.PikoScaffold
import dev.piko.ui.components.PikoTopBar
import dev.piko.ui.components.RefreshBox
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val ROW_ITEMS = 30
private val NO_ROWS = kotlinx.coroutines.flow.MutableStateFlow<List<CatalogRow>>(emptyList())

/** 最近：接着看、看过的（这台手机上的记录）、最近添加（索引里的）。 */
@Composable
internal fun RecentTab(data: ViewerData, scrollToTop: Int, onPlay: (FileStat, List<FileStat>) -> Unit, onPerson: (Person) -> Unit, onSelectTab: (MainTab) -> Unit) {
    val manager = LocalPikoServices.current.clientManager
    val client by manager.currentClient.collectAsStateWithLifecycle()
    val accounts by manager.accounts.collectAsStateWithLifecycle()
    val state by data.people.state.collectAsStateWithLifecycle()
    val history by data.history.flow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val grid = rememberLazyGridState()
    val search = remember { FocusRequester() }
    var typing by remember { mutableStateOf(false) }
    var details by remember(client?.account) { mutableStateOf<FileStat?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var problem by remember { mutableStateOf<LoadProblem?>(null) }
    // null 是还没问到；问到了却没有的，是已经删掉的
    var files by remember(client?.account) { mutableStateOf<Map<String, FileStat?>>(emptyMap()) }
    var forgetting by remember { mutableStateOf<Watched?>(null) }
    var editing by remember { mutableStateOf<Editing?>(null) }
    ScrollToTop(scrollToTop, grid)
    LaunchedEffect(client?.account) { data.refreshPeople() }

    val index = state.index
    val unsorted by (data.work?.unsorted ?: NO_ROWS).collectAsStateWithLifecycle()
    val tuning by ViewerTuning.state.collectAsStateWithLifecycle()
    // 没整理的照目录摆，不用问网盘
    val loose = remember(unsorted) { unsorted.associate { it.id to it.toFile() } }
    var section by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("all") }
    val unified = dev.piko.ui.navigation.MainTab.unified
    val ios = dev.piko.ui.theme.LocalAppearance.current.iosUnified
    var searching by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var filtering by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val prefs = choices.details
    val filter = prefs.homeFilter
    var batch by rememberSaveable(client?.account) { mutableIntStateOf(kotlin.random.Random.nextInt()) }
    val covers by data.people.coverLinks.collectAsStateWithLifecycle()
    val localHeads = if (ios) data.work?.pictures?.localHeads?.collectAsStateWithLifecycle()?.value.orEmpty() else emptyMap()
    val query by data.libraryQuery.collectAsStateWithLifecycle()
    val mode = if (unified && query.isNotBlank()) "search" else if (unified) section else "all"
    val results by produceState(emptyList<String>() to emptyList<Person>(), index, query, mode) {
        value = if (mode == "search" && index != null) withContext(Dispatchers.Default) {
            index.libraryVideoIds(query) to index.matchingPeople(query)
        } else emptyList<String>() to emptyList<Person>()
    }
    val common = remember(index, history) {
        val visits = history.groupingBy { index?.withVideo(it.fileId)?.id ?: it.person }.eachCount()
        visits.entries.sortedByDescending { it.value }.mapNotNull { index?.person(it.key) }.take(ROW_ITEMS)
    }
    val resume = remember(history, mode) { history.filter { it.resumable }.take(if (mode == "resume") history.size else ROW_ITEMS) }
    val seen = remember(history, resume, mode) { if (mode == "history") history else history.filter { it !in resume }.take(ROW_ITEMS) }
    val pool by produceState<List<String>>(emptyList(), index, filter, unified) {
        value = if (unified && index != null) withContext(Dispatchers.Default) {
            index.libraryVideoIds("", filters = LibraryFilters(mark = filter))
        } else emptyList()
    }
    val listed = remember(index, unsorted, tuning.recentItems, pool, filter, unified) {
        if (!unified || index?.files.isNullOrEmpty()) recentAdded(index, unsorted, tuning.recentItems)
        else (pool.take(tuning.recentItems) + unsorted.asSequence().filter { videoMarks(it.name).matches(filter) }
            .take(tuning.recentItems).map { it.id }).distinct()
            .sortedByDescending { loose[it]?.createdTime ?: index.files[it]?.created.orEmpty() }.take(tuning.recentItems)
    }
    // 插件可以再筛、再排（见 plugins/Plugins.kt）
    val added = withPlugins(data, PluginHooks.RECENT, listed) { ids ->
        recentAdded(
            ids.map { id ->
                val file = loose[id] ?: index?.file(id)
                RecentItem(id, file?.name.orEmpty(), data.work?.unsortedPath(id).orEmpty(), file?.createdTime.orEmpty(), file?.sizeBytes ?: 0L, id in loose)
            },
        )?.map { it.id }
    }
    val featured = remember(pool, added, prefs.hiddenPicks, filter, index, loose) {
        (added.asSequence() + pool.asSequence()).distinct()
            .filterNot { it in prefs.hiddenPicks }.mapNotNull { loose[it] ?: index?.file(it) }
            .filter { index.marks(it.id, it.name).matches(filter) }.take(5).toList()
    }
    val discovery by produceState<List<FileStat>>(emptyList(), pool, batch, featured, added, index, filter) {
        value = withContext(Dispatchers.Default) {
            val picks = featured.mapTo(hashSetOf()) { it.id }
            val recent = added.toHashSet()
            val random = kotlin.random.Random(batch)
            val eligible = pool.filterNot { it in picks }
            val (fresh, overlap) = eligible.partition { it !in recent }
            (fresh.shuffled(random).asSequence() + overlap.shuffled(random).asSequence())
                .mapNotNull { index?.file(it) }.filter { index.marks(it.id, it.name).matches(filter) }.take(12).toList()
        }
    }
    val latest = remember(index) { index?.people.orEmpty().filter { it.latest.isNotBlank() }.sortedByDescending { it.latest }.take(ROW_ITEMS) }
    val wanted = remember(resume, seen, added, loose) { (resume.map { it.fileId } + seen.map { it.fileId } + added).distinct().filter { it !in loose } }
    LaunchedEffect(client?.account, wanted, attempt) {
        // 索引里写着的直接摆，不用问
        val missing = wanted.filter { it !in files && index?.files?.containsKey(it) != true }
        if (missing.isEmpty()) return@LaunchedEffect
        try {
            problem = null
            val found = data.videosById(missing).associateBy { it.id }
            files = files + missing.associateWith { found[it] }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = data.failed(e)
        }
    }
    // 还没问到时先按记录里的名字摆出来，没网也看得到；已经删掉的不摆
    fun card(entry: Watched): FileStat? = when {
        entry.fileId in files -> files[entry.fileId]
        else -> index?.file(entry.fileId) ?: FileStat(kind = FileKind.FILE, id = entry.fileId, name = entry.name)
    }
    fun play(file: FileStat, person: String) {
        scope.launch {
            val (owner, playlist) = playlistOf(data, file, person)
            data.history.playingFrom(owner, if (owner.isEmpty()) emptyList() else playlist.map { it.id })
            onPlay(file, playlist)
        }
    }

    viewerShortcuts(grid, data, search.takeIf { unified }, typing) {
        attempt++
        scope.launch { data.refreshPeople(force = true) }
    }
    if (index != null) details?.let { file ->
        VideoDetails(data, index, file, { details = null }, {
            details = null; editing = Editing.Video(it, index.withVideo(it.id))
        }, { details = null; onPerson(it) }) { details = null; play(it, "") }
    }
    var selection by remember(client?.account, mode, query) { mutableStateOf(emptySet<String>()) }
    val actions = movieActions(data, choices.videoFavourites, results.first, selection, { selection = it.orEmpty() }) {
        if (index != null) details = it else editing = Editing.Video(it, null)
    }
    PikoScaffold(topBar = {
        if (ios) IosHeader("Piko") {
            Row {
                androidx.compose.material3.IconButton(onClick = { filtering = !filtering; scope.launch { grid.scrollToItem(0) } }) {
                    androidx.compose.material3.Icon(IosLines.settings, "筛选首页")
                }
                androidx.compose.material3.IconButton(onClick = { searching = !searching; scope.launch { grid.scrollToItem(0) } }) {
                    androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Outlined.Search, "搜索影片与人物")
                }
            }
        } else PikoTopBar(title = if (unified) "Piko" else MainTab.RECENT.title)
    }) { padding ->
        val failed = problem
        if (!unified && resume.isEmpty() && seen.isEmpty() && added.isEmpty() && loose.isEmpty()) {
            PikoEmptyState(
                title = tr("还没有看过的", "Nothing watched yet", "まだ視聴履歴がありません", "아직 본 것이 없습니다", "還沒有看過的"),
                description = tr("观看记录只保存在当前设备", "What you watch is kept on this device only", "視聴履歴はこの端末にだけ保存されます", "시청 기록은 이 기기에만 저장됩니다", "觀看記錄只儲存在目前裝置"),
                modifier = Modifier.padding(padding).fillMaxSize(),
            )
            return@PikoScaffold
        }
        RefreshBox(isRefreshing = state.refreshing, onRefresh = { scope.launch { data.refreshPeople(force = true) } }, modifier = Modifier.padding(padding)) {
        PosterGrid(PaddingValues(), grid, if (actions != null) prefs.columns else 0, onColumns = if (actions == null) null else { n ->
            data.settings.change { it.copy(details = it.details.copy(columns = n)) }
        }, actions = actions) {
            if (selection.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                SelectionBar(selection, actions, { loose[it] ?: files[it] ?: index?.file(it) }) { selection = emptySet() }
            }
            if (unified && (!ios || searching || filtering || mode != "all")) item(key = "filters", span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    if (!ios || searching || query.isNotBlank()) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        OutlinedTextField(query, { data.libraryQuery.value = it }, Modifier.weight(1f).focusRequester(search).onFocusChanged { typing = it.isFocused },
                            label = { Text("搜索人物、别名、番号、文件名或分类") }, singleLine = true,
                            trailingIcon = { if (query.isNotEmpty()) TextButton(onClick = { data.libraryQuery.value = "" }) { Text("清除") } })
                        val account = client?.account?.let { accounts.find(it) }
                        if (!ios) androidx.compose.foundation.layout.Box(Modifier.clickable(onClickLabel = "我的") { onSelectTab(MainTab.SETTINGS) }.padding(8.dp)) {
                            dev.piko.ui.screens.settings.Avatar(account?.account, account?.avatarUrl, 36.dp)
                        }
                    }
                    if (mode != "search" && (!ios || filtering || mode != "all")) ChipRow {
                        Chip(tr("全部", "All", "すべて", "", "全部"), mode == "all") { section = "all" }
                        Chip(tr("续播", "Continue", "続き", "", "續播"), mode == "resume") { section = "resume" }
                        Chip(tr("最近添加", "Added", "最近追加", "", "最近新增"), mode == "added") { section = "added" }
                        Chip(tr("观看历史", "History", "履歴", "", "觀看歷史"), mode == "history") { section = "history" }
                        Chip(tr("未整理", "Unsorted", "未整理", "", "未整理"), mode == "loose") { section = "loose" }
                    }
                }
            }
            if (unified) state.problem?.let { issue ->
                item(span = { GridItemSpan(maxLineSpan) }) {
                    ProblemLine(issue) { scope.launch { data.refreshPeople(force = true) } }
                }
            }
            fun peopleRow(title: String, people: List<Person>) {
                if (index == null || people.isEmpty()) return
                item(key = "people-$title", span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        SectionTitle(title)
                        MovieRow() {
                            items(people, key = { it.id }) { person ->
                                Poster(personCard(person, index, covers, localHeads, portraitOnly = ios), Modifier.width(116.dp), person = person,
                                    badge = if (title == "最近更新人物") person.latest.take(10) else null,
                                    starred = person.id in choices.favourites,
                                    onLongClick = { data.settings.toggleFavourite(person.id) }) { onPerson(person) }
                            }
                        }
                    }
                }
            }
            if (mode == "search") {
                peopleRow("人物", results.second)
                item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("影片 · ${results.first.size}") }
                items(results.first, key = { "result-$it" }) { id ->
                    index?.file(id)?.let { file ->
                        Poster(file.withPoster(index), source = file, progress = history.progressOf(id),
                            badge = if (prefs.badges) index.marks(id, file.name).badge else null,
                            onLongClick = { editing = Editing.Video(file, index.withVideo(id)) }) { play(file, "") }
                    }
                }
            }
            if (unified && mode == "all") {
                val fav = choices.videoFavourites.mapNotNull { index?.file(it) }
                val recent = added.distinct().mapNotNull { loose[it] ?: files[it] ?: index?.file(it) }
                    .filter { index.marks(it.id, it.name).matches(filter) }
                val continuing = resume.mapNotNull { card(it) }
                fun quickFilters() {
                    if (ios && !filtering && filter == VideoFilter.ALL) return
                    item(key = "quick", span = { GridItemSpan(maxLineSpan) }) {
                        Column {
                            FilterMarks(filter, true) { next ->
                                data.settings.change { it.copy(details = it.details.copy(homeFilter = next)) }
                            }
                            if (filter != VideoFilter.ALL && recent.isEmpty() && pool.isEmpty()) {
                                TextButton(onClick = { data.settings.change { it.copy(details = it.details.copy(homeFilter = VideoFilter.ALL)) } }) {
                                    Text("没有匹配的影片 · 清空筛选")
                                }
                            }
                        }
                    }
                }
                if (index == null && recent.isEmpty() && continuing.isEmpty() && !state.refreshing)
                    item(span = { GridItemSpan(maxLineSpan) }) { Note("暂无片库记录，下拉刷新或在「我的」中查看索引。") }
                val modules = prefs.modules.filterNot { it in prefs.hidden }
                if ("精选" !in modules) quickFilters()
                modules.forEach { title ->
                    if (title == "精选") {
                        if (featured.isNotEmpty()) item(key = "featured", span = { GridItemSpan(maxLineSpan) }) {
                            FeaturedCarousel(featured, index, choices, data, history,
                                details = if (ios && index != null) ({ details = it }) else null) {
                                play(it, history.firstOrNull { h -> h.fileId == it.id }?.person.orEmpty())
                            }
                        }
                        quickFilters()
                    }
                    if (title == "最近更新人物") peopleRow(title, latest)
                    if (title == "常看人物") peopleRow(title, common)
                    if (title == "收藏") peopleRow("收藏人物", choices.favourites.mapNotNull { index?.person(it) })
                    val row = when (title) {
                        "继续观看" -> continuing
                        "最近入库" -> recent
                        "随机发现" -> discovery
                        "收藏" -> fav
                        else -> emptyList()
                    }
                    if (row.isNotEmpty()) item(key = "module-$title", span = { GridItemSpan(maxLineSpan) }) {
                        Column {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Text(title, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
                                if (title == "随机发现") TextButton(onClick = { batch++ }) { Text("换一批") }
                                if (title == "最近入库") TextButton(onClick = {
                                    data.settings.change { it.copy(details = it.details.copy(library = LibraryFilters(mark = filter))) }
                                    onSelectTab(MainTab.LIBRARY)
                                }) { Text("更多") }
                            }
                            val rowOrder = remember(row) { row.map { it.id } }
                            MovieRow(adaptive = title == "最近入库") {
                                items(row, key = { it.id }) { file ->
                                    val entry = history.firstOrNull { it.fileId == file.id }
                                    val left = if (ios && title == "继续观看") entry?.remainingLabel() else null
                                    if (ios && title == "继续观看" && entry != null) {
                                        Column(Modifier.width(192.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            ViewerBanner(file.withPoster(index), Modifier.fillMaxWidth(), title = file.name,
                                                onLongClick = { forgetting = entry }) { play(file, entry.person) }
                                            androidx.compose.material3.LinearProgressIndicator(
                                                progress = { entry.progress }, modifier = Modifier.fillMaxWidth())
                                            if (left != null) Note(left)
                                        }
                                    } else Poster(file.withPoster(index), Modifier.width(LocalMovieWidth.current), source = file, order = rowOrder,
                                        badge = if (prefs.badges) index.marks(file.id, file.name).badge else null,
                                        progress = history.progressOf(file.id), starred = file.id in choices.videoFavourites,
                                        onLongClick = {
                                            if (title == "继续观看") forgetting = entry
                                            else data.toggleMovie(file.id)
                                        }) {
                                            if (ios && index != null && file.id in index.files) details = file
                                            else play(file, entry?.person.orEmpty())
                                        }
                                }
                            }
                        }
                    }
                }
            }
            if (failed != null) {
                item(key = "problem", span = { GridItemSpan(maxLineSpan) }) { ProblemLine(failed) { attempt++ } }
            }
            listOf(
                Triple("resume", tr("接着看", "Continue watching", "続きから再生", "이어 보기", "接著看"), resume),
                Triple("seen", tr("看过的", "Watched", "視聴済み", "본 것", "看過的"), seen),
            ).forEach { (key, title, entries) ->
                if (!unified && mode == "all" && entries.isNotEmpty()) {
                    item(key = "$key-title", span = { GridItemSpan(maxLineSpan) }) { SectionTitle(title) }
                    item(key = key, span = { GridItemSpan(maxLineSpan) }) {
                        val ids = remember(entries) { entries.map { it.fileId } }
                        MovieRow() {
                            items(entries.mapNotNull { entry -> card(entry)?.let { entry to it } }, key = { it.first.fileId }) { (entry, file) ->
                                Poster(
                                    file = file.withPoster(index), source = file, order = ids,
                                    modifier = Modifier.width(116.dp),
                                    progress = if (entry.finished) 1f else entry.progress,
                                    onLongClick = { forgetting = entry },
                                ) { play(file, entry.person) }
                            }
                        }
                    }
                }
            }
            if (mode == "history" || mode == "resume") {
                val entries = if (mode == "history") seen else resume
                val ids = entries.map { it.fileId }
                items(entries, key = { "history-${it.fileId}" }) { entry ->
                    card(entry)?.let { file ->
                        Poster(file.withPoster(index), source = file, order = ids, progress = if (entry.finished) 1f else entry.progress,
                            onLongClick = { forgetting = entry }) { play(file, entry.person) }
                    }
                }
            }
            val fresh = if (mode == "loose") loose.values.toList() else if ((!unified && mode == "all") || mode == "added") added.mapNotNull { loose[it] ?: if (it in files) files[it] else index?.file(it) } else emptyList()
            if (fresh.isNotEmpty()) {
                item(key = "added-title", span = { GridItemSpan(maxLineSpan) }) { SectionTitle(if (mode == "loose") tr("未整理", "Unsorted", "未整理", "", "未整理") else tr("最近添加", "Recently added", "最近追加", "최근 추가", "最近新增")) }
                val freshIds = fresh.map { it.id }
                items(fresh, key = { "added-${it.id}" }) { file ->
                    val isLoose = file.id in loose
                    Poster(
                        file.withPoster(index), source = file, order = freshIds,
                        progress = history.progressOf(file.id),
                        // 还没整理进片库的：标出来，长按不给改（电脑只改片库里的）
                        badge = if (isLoose) tr("未整理", "Unsorted", "未整理", "미정리", "未整理") else null,
                        onLongClick = if (isLoose) null else ({ editing = Editing.Video(file, null) }),
                    ) { play(file, "") }
                }
            }
        }
        }
    }
    if (index != null) EditPanels(data, index, editing, onChange = { editing = it })
    forgetting?.let { entry ->
        PikoDialog(
            onDismissRequest = { forgetting = null },
            title = { Text(tr("从观看记录里去掉？", "Remove from history?", "履歴から削除しますか？", "기록에서 삭제할까요?", "從觀看記錄裡去掉？")) },
            text = { Text(tr("只去掉这台手机上的记录，不动网盘里的视频。", "Only this phone's record is removed. The video stays in the drive.", "この端末の記録だけを削除します。動画は残ります。", "이 기기의 기록만 삭제됩니다. 동영상은 그대로입니다.", "只去掉這台手機上的記錄，不動網盤裡的影片。")) },
            confirmButton = {
                PikoDialogConfirm(tr("去掉", "Remove", "削除", "삭제", "去掉"), onClick = {
                    data.history.forget(entry.fileId)
                    forgetting = null
                })
            },
            dismissButton = { TextButton(onClick = { forgetting = null }) { Text(tr("取消", "Cancel", "キャンセル", "취소", "取消")) } },
        )
    }
}
