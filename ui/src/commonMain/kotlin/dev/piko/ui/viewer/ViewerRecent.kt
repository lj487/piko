package dev.piko.ui.viewer

import dev.piko.shared.viewer.plugins.PluginHooks
import dev.piko.shared.viewer.plugins.RecentItem
import dev.piko.shared.viewer.plugins.ViewerTuning
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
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
internal fun RecentTab(data: ViewerData, scrollToTop: Int, onPlay: (FileStat, List<FileStat>) -> Unit) {
    val client by LocalPikoServices.current.clientManager.currentClient.collectAsStateWithLifecycle()
    val state by data.people.state.collectAsStateWithLifecycle()
    val history by data.history.flow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val grid = rememberLazyGridState()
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
    val mode = if (unified) section else "all"
    val resume = remember(history, mode) { history.filter { it.resumable }.take(if (mode == "resume") history.size else ROW_ITEMS) }
    val seen = remember(history, resume, mode) { if (mode == "history") history else history.filter { it !in resume }.take(ROW_ITEMS) }
    val listed = remember(index, unsorted, tuning.recentItems) { recentAdded(index, unsorted, tuning.recentItems) }
    // 插件可以再筛、再排（见 plugins/Plugins.kt）
    val added = withPlugins(data, PluginHooks.RECENT, listed) { ids ->
        recentAdded(
            ids.map { id ->
                val file = loose[id] ?: index?.file(id)
                RecentItem(id, file?.name.orEmpty(), data.work?.unsortedPath(id).orEmpty(), file?.createdTime.orEmpty(), file?.sizeBytes ?: 0L, id in loose)
            },
        )?.map { it.id }
    }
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

    PikoScaffold(topBar = { PikoTopBar(title = tr("最近", "Recent", "最近", "최근", "最近")) }) { padding ->
        val failed = problem
        if (resume.isEmpty() && seen.isEmpty() && added.isEmpty() && loose.isEmpty()) {
            PikoEmptyState(
                title = tr("还没有看过的", "Nothing watched yet", "まだ視聴履歴がありません", "아직 본 것이 없습니다", "還沒有看過的"),
                description = tr("观看记录只保存在当前设备", "What you watch is kept on this device only", "視聴履歴はこの端末にだけ保存されます", "시청 기록은 이 기기에만 저장됩니다", "觀看記錄只儲存在目前裝置"),
                modifier = Modifier.padding(padding).fillMaxSize(),
            )
            return@PikoScaffold
        }
        RefreshBox(isRefreshing = state.refreshing, onRefresh = { scope.launch { data.refreshPeople(force = true) } }, modifier = Modifier.padding(padding)) {
        PosterGrid(PaddingValues(), grid) {
            if (unified) item(key = "filters", span = { GridItemSpan(maxLineSpan) }) {
                ChipRow {
                    Chip(tr("全部", "All", "すべて", "", "全部"), mode == "all") { section = "all" }
                    Chip(tr("续播", "Continue", "続き", "", "續播"), mode == "resume") { section = "resume" }
                    Chip(tr("最近添加", "Added", "最近追加", "", "最近新增"), mode == "added") { section = "added" }
                    Chip(tr("观看历史", "History", "履歴", "", "觀看歷史"), mode == "history") { section = "history" }
                    Chip(tr("未整理", "Unsorted", "未整理", "", "未整理"), mode == "loose") { section = "loose" }
                }
            }
            if (failed != null) {
                item(key = "problem", span = { GridItemSpan(maxLineSpan) }) { ProblemLine(failed) { attempt++ } }
            }
            listOf(
                Triple("resume", tr("接着看", "Continue watching", "続きから再生", "이어 보기", "接著看"), resume),
                Triple("seen", tr("看过的", "Watched", "視聴済み", "본 것", "看過的"), seen),
            ).forEach { (key, title, entries) ->
                if (mode == "all" && entries.isNotEmpty()) {
                    item(key = "$key-title", span = { GridItemSpan(maxLineSpan) }) { SectionTitle(title) }
                    item(key = key, span = { GridItemSpan(maxLineSpan) }) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(entries.mapNotNull { entry -> card(entry)?.let { entry to it } }, key = { it.first.fileId }) { (entry, file) ->
                                Poster(
                                    file = file.withPoster(index),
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
                items(entries, key = { "history-${it.fileId}" }) { entry ->
                    card(entry)?.let { file ->
                        Poster(file.withPoster(index), progress = if (entry.finished) 1f else entry.progress,
                            onLongClick = { forgetting = entry }) { play(file, entry.person) }
                    }
                }
            }
            val fresh = if (mode == "loose") loose.values.toList() else if (mode == "all" || mode == "added") added.mapNotNull { loose[it] ?: if (it in files) files[it] else index?.file(it) } else emptyList()
            if (fresh.isNotEmpty()) {
                item(key = "added-title", span = { GridItemSpan(maxLineSpan) }) { SectionTitle(if (mode == "loose") tr("未整理", "Unsorted", "未整理", "", "未整理") else tr("最近添加", "Recently added", "最近追加", "최근 추가", "最近新增")) }
                items(fresh, key = { "added-${it.id}" }) { file ->
                    val isLoose = file.id in loose
                    Poster(
                        file.withPoster(index),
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
