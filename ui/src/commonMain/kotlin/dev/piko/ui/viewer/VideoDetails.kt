package dev.piko.ui.viewer

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.viewer.*
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.FileArtwork
import dev.piko.ui.components.FileArtworkFormat
import dev.piko.ui.components.filePresentation
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.rememberDownloadLauncher
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import dev.piko.shared.naming.parseMediaName
import kotlinx.coroutines.withContext

@Composable
internal fun VideoDetails(data: ViewerData, index: PeopleIndex, initial: FileStat, dismiss: () -> Unit,
                          edit: (FileStat) -> Unit, openPerson: ((Person) -> Unit)?, play: (FileStat) -> Unit) {
    val choices by data.settings.flow.collectAsState()
    val history by data.history.flow.collectAsState()
    val downloads = rememberDownloadLauncher()
    var file by remember(initial) { mutableStateOf(initial) }
    var notice by remember(file) { mutableStateOf("") }
    val catalog by produceState<CatalogView?>(null, data) { value = data.work?.localCatalog() }
    val row = catalog?.rows?.get(file.id)
    val parsed = remember(file) { parseMediaName(file.name) }
    val scope = rememberCoroutineScope()
    var confirmLookup by remember(file) { mutableStateOf(false) }
    var reading by remember(file) { mutableStateOf(false) }
    var lookup by remember(file) { mutableStateOf("") }
    val owners = remember(index, file) { index.people.filter { file.id in it.videoIds } }
    val versions by produceState(emptyList<String>(), index, file) {
        value = withContext(Dispatchers.Default) { index.versionsOf(file.name) }
    }
    val related = remember(owners, versions, file) {
        owners.asSequence().flatMap { it.videoIds.asSequence() }.distinct()
            .filter { it != file.id && it !in versions }.mapNotNull(index::file).take(8).toList()
    }
    val saved = file.id in choices.videoFavourites
    val resume = history.firstOrNull { it.fileId == file.id && it.resumable }
    PikoDialog(onDismissRequest = dismiss, title = { Text("影片详情") }, text = {
        Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ViewerBanner(file.withPoster(index), Modifier.fillMaxWidth()) { play(file) }
            Text(file.name, style = MaterialTheme.typography.titleMedium)
            parsed.title?.takeIf { it != file.name }?.let { Note(it) }
            if (parsed.tags.isNotEmpty()) Note(parsed.tags.joinToString(" · ") { it.text })
            parsed.av?.let { av ->
                Note("番号 ${av.code}" + (av.part?.let { " · $it" } ?: ""))
                val work = data.work
                if (work != null && work.canLookupTitle(av.code) && file.id in index.files) {
                    if (confirmLookup) {
                        Note("仅将番号 ${av.code} 提交给 JAVDB 查询。优先使用已核验缓存，不会覆盖手动资料。")
                        ChipRow {
                            TextButton(onClick = {
                                confirmLookup = false
                                reading = true
                                val id = file.id
                                scope.launch {
                                    try {
                                        val actors = work.lookupTitle(id, av.code)
                                        if (file.id == id) lookup = if (actors.isEmpty()) "暂无可核验记录，保留本地资料" else "JAVDB · ${actors.joinToString("、")}"
                                    } catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { if (file.id == id) lookup = "查询失败，保留本地资料" }
                                    finally { if (file.id == id) reading = false }
                                }
                            }) { Text("允许查询") }
                            TextButton(onClick = { confirmLookup = false }) { Text("取消") }
                        }
                    } else TextButton(enabled = !reading, onClick = { confirmLookup = true }) {
                        Text(if (reading) "正在核对…" else "JAVDB 重新匹配")
                    }
                    if (lookup.isNotEmpty()) Note(lookup)
                }
            }
            if (row != null) {
                Note(details(row.duration, row.width, row.height, row.size))
                catalog?.pathOf(row.parent)?.takeIf { it.isNotEmpty() }?.let { Note(it) }
            } else file.sizeBytes.takeIf { it > 0 }?.let { Note(details(0.0, 0, 0, it)) }
            index.files[file.id]?.created?.takeIf { it.isNotBlank() }?.let { Note(it) }
            index.subtitled?.let { Note(if (file.id in it) "已关联字幕" else "索引未关联字幕") }
            val kinds = owners.flatMap { it.kinds }.distinct()
            if (kinds.isNotEmpty()) Note(kinds.joinToString(" · ") { it.label })
            if (owners.isNotEmpty()) ChipRow {
                owners.forEach { person ->
                    if (openPerson == null) Text(person.name) else Chip(person.name, false) { openPerson(person) }
                }
            }
            ChipRow {
                Chip(if (saved) "已收藏" else "收藏", saved) {
                    data.settings.change { p -> p.copy(videoFavourites = if (saved) p.videoFavourites - file.id else p.videoFavourites + file.id) }
                }
                TextButton(onClick = { downloads.download(listOf(file)) { notice = it ?: "已加入下载队列" } }) { Text("下载") }
                if (index.editable || choices.writes != ViewerWrites.VIEW)
                    TextButton(onClick = { edit(file) }) { Text("编辑资料") }
            }
            if (notice.isNotEmpty()) Note(notice)
            Note("播放后可在播放器中选择投屏设备、音轨和字幕。")
            if (versions.size > 1) {
                SectionTitle("同名版本")
                versions.forEach { id ->
                    index.file(id)?.let { next ->
                        TextButton(enabled = id != file.id, onClick = { file = next }) { Text(next.name) }
                    }
                }
            }
            if (related.isNotEmpty()) {
                SectionTitle("同人物作品")
                val prefs = LocalPikoServices.current.preferences
                val hidden by prefs.spoilerBlurFlow.collectAsStateWithLifecycle(initialValue = prefs.currentSnapshot.spoilerBlurEnabled)
                related.forEach { next ->
                    key(next.id) {
                        val visual = next.withPoster(index).filePresentation().visual
                        Surface(onClick = { file = next }, shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainer) {
                            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                FileArtwork(visual, if (hidden) FileArtworkFormat.Icon else FileArtworkFormat.Poster,
                                    modifier = Modifier.size(64.dp, 88.dp).clip(MaterialTheme.shapes.small),
                                    showVideoPlayMark = false)
                                Text(next.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
    }, confirmButton = {
        Button(onClick = { play(file) }) { Text(if (resume != null) "继续观看" else "播放") }
    }, dismissButton = { TextButton(onClick = dismiss) { Text("关闭") } })
}

@Composable
internal fun LibraryFolders(paths: List<String>, dismiss: () -> Unit, dimension: String = "文件夹", select: (String?) -> Unit) {
    var term by remember { mutableStateOf("") }
    PikoDialog(onDismissRequest = dismiss, title = { Text("按${dimension}筛选") }, text = {
        Column {
            OutlinedTextField(term, { term = it }, label = { Text("搜索$dimension") }, singleLine = true)
            LazyColumn(Modifier.heightIn(max = 380.dp)) {
                item { TextButton(onClick = { select(null) }) { Text("所有$dimension") } }
                items(paths.filter { it.contains(term, true) }) { path ->
                    TextButton(onClick = { select(path) }) { Text(path) }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = dismiss) { Text("关闭") } })
}
