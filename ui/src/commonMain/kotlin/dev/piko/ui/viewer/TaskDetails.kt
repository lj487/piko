package dev.piko.ui.viewer

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.piko.shared.viewer.*
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.platform.ModalCaptionBlocker
import kotlinx.coroutines.*
import kotlin.time.Clock
import kotlin.time.Instant

internal fun ViewerData.preferences(change: (TaskPreferences) -> TaskPreferences) =
    settings.change { it.copy(details = change(it.details)) }

@Composable
internal fun TaskOptions(data: ViewerData, showLayout: Boolean = true) {
    val choices by data.settings.flow.collectAsState()
    val prefs = choices.details
    @Composable fun toggle(title: String, checked: Boolean, set: (TaskPreferences, Boolean) -> TaskPreferences) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f))
            Switch(checked, { value -> data.preferences { set(it, value) } })
        }
    }
    SectionTitle("任务详情")
    ChipRow {
        listOf("精简显示", "完整显示", "记住上次选择").forEach { mode ->
            Chip(mode, prefs.mode == mode) { data.preferences { it.copy(mode = mode) } }
        }
    }
    toggle("显示步骤耗时", prefs.duration) { p, b -> p.copy(duration = b) }
    toggle("显示完整文件路径", prefs.paths) { p, b -> p.copy(paths = b) }
    toggle("显示详细错误原因", prefs.errors) { p, b -> p.copy(errors = b) }
    toggle("新失败时自动展开一次", prefs.autoExpand) { p, b -> p.copy(autoExpand = b) }
    if (!showLayout) return
    SectionTitle("人物和片库海报墙")
    toggle("显示无码和字幕角标", prefs.badges) { p, b -> p.copy(badges = b) }
    ChipRow {
        listOf(0, 2, 3, 4).forEach { n ->
            Chip(if (n == 0) "自适应" else "$n 列", prefs.columns == n) { data.preferences { it.copy(columns = n) } }
        }
    }
    if (LocalPikoPlatform.current.windowsInput) CarouselOptions(data, prefs.carousel)
    SectionTitle("首页精选")
    toggle("两张竖版海报并排显示", prefs.pairedPortraits) { p, b -> p.copy(pairedPortraits = b) }
    ChipRow {
        FeaturedTheme.entries.forEach { theme ->
            Chip(theme.label, prefs.featuredTheme == theme) { data.preferences { it.copy(featuredTheme = theme) } }
        }
    }
    if (prefs.hiddenPicks.isNotEmpty()) TextButton(onClick = {
        data.preferences { it.copy(hiddenPicks = emptySet()) }
    }) { Text("恢复已隐藏的精选（${prefs.hiddenPicks.size}）") }
    SectionTitle("首页模块 · 点击名称显示或隐藏")
    prefs.modules.forEachIndexed { index, name ->
        ChipRow {
            Chip(name, name !in prefs.hidden) {
                data.preferences { it.copy(hidden = if (name in it.hidden) it.hidden - name else it.hidden + name) }
            }
            for (delta in listOf(-1, 1)) if (index + delta in prefs.modules.indices) {
                TextButton(onClick = { data.preferences { p ->
                    p.moveModule(name, delta)
                } }) { Text(if (delta < 0) "上移" else "下移") }
            }
        }
    }
}

@Composable
internal fun TaskCenter(data: ViewerData, page: String) {
    val all = page == "tasks" || page == "classic"
    val ops = Operation.entries.filter { all || it.page == page ||
        (page == "images" && it in listOf(Operation.FACES, Operation.SYNC)) ||
        (page == "index" && it in listOf(Operation.PICTURES, Operation.SYNC)) }
    if (ops.isEmpty()) return
    val runs by data.tasks.runs.collectAsState(data.tasks.current())
    val choices by data.settings.flow.collectAsState()
    var filter by rememberSaveable(page) { mutableStateOf("全部") }
    SectionTitle("操作说明与最近一次结果")
    if (page == "classic") {
        var options by rememberSaveable { mutableStateOf(false) }
        TextButton(onClick = { options = !options }) { Text("显示与交互") }
        if (options) TaskOptions(data)
    }
    if (page == "tasks") ChipRow {
        listOf("全部", "进行中", "等待", "失败", "完成", "电脑端").forEach { item ->
            Chip(item, filter == item) { filter = item }
        }
    }
    val visible = ops.filter { op ->
        val h = runs[op]?.header
        when (filter) {
            "进行中" -> h?.summary?.state == StepState.ACTIVE
            "等待" -> h?.summary?.state == StepState.WAIT
            "失败" -> h?.failures?.isNotEmpty() == true
            "完成" -> h?.summary?.state == StepState.DONE
            "电脑端" -> op == Operation.JASNA
            else -> true
        }
    }
    if (visible.isEmpty()) Note("没有符合条件的任务")
    visible.forEach { op -> key(op) { TaskCard(data, op, runs[op], choices.details) } }
}

@Composable
internal fun TaskCard(data: ViewerData, op: Operation, run: TaskRun?, prefs: TaskPreferences) {
    val h = run?.header
    var expanded by remember(data, op, prefs.mode) {
        mutableStateOf(prefs.mode == "完整显示" || (prefs.mode == "记住上次选择" && op.name in prefs.expanded))
    }
    var full by remember { mutableStateOf(false) }
    val inline = rememberLazyListState()
    val fullscreen = rememberLazyListState()
    val hasFailure = h?.failures?.isNotEmpty() == true
    var failedBefore by remember { mutableStateOf(hasFailure) }
    LaunchedEffect(hasFailure) {
        if (hasFailure && !failedBefore && prefs.autoExpand) expanded = true
        failedBefore = hasFailure
    }
    val ios = dev.piko.ui.theme.LocalAppearance.current.iosUnified
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = if (ios) androidx.compose.foundation.shape.RoundedCornerShape(20.dp) else CardDefaults.shape,
        colors = if (ios) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            else CardDefaults.cardColors()) {
        Column(Modifier.padding(12.dp)) {
            val status = h?.summary?.state?.label ?: "操作说明"
            if (ios) Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(op.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(status, style = MaterialTheme.typography.labelLarge, color = when (h?.summary?.state) {
                    StepState.FAILED, StepState.PARTIAL -> MaterialTheme.colorScheme.error
                    StepState.ACTIVE -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                })
            } else Text(op.title + " · " + status, style = MaterialTheme.typography.titleSmall)
            if (h != null) {
                Note(h.summary.text)
                if (h.stamp > 0) Note("最近更新 ${Instant.fromEpochMilliseconds(h.stamp)}")
                if (h.summary.state == StepState.ACTIVE && h.failures.isNotEmpty()) Note("已有 ${h.failures.size} 条失败记录")
            }
            ChipRow {
                TextButton(onClick = {
                    expanded = !expanded
                    if (prefs.mode == "记住上次选择") data.preferences {
                        it.copy(expanded = if (expanded) it.expanded + op.name else it.expanded - op.name)
                    }
                }) { Text(if (expanded) "收起步骤" else if (h == null) "展开全文" else "展开完整步骤") }
                TextButton(onClick = { full = true }) { Text("全屏查看") }
            }
            if (expanded) TaskLog(data, op, run, prefs, inline, Modifier.heightIn(max = 340.dp))
        }
    }
    if (full) {
        ModalCaptionBlocker()
        Dialog(onDismissRequest = { full = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            val desktop = LocalPikoPlatform.current.closeToTray != null
            var width by remember { mutableStateOf(.78f) }
            Surface(Modifier.fillMaxWidth(if (desktop) width else 1f).fillMaxHeight(if (desktop) .92f else 1f)) {
                Column(Modifier.safeDrawingPadding().padding(16.dp)) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(op.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton(onClick = { full = false }) { Text("返回") }
                    }
                    if (desktop) Slider(width, { width = it }, valueRange = .45f..1f)
                    TaskLog(data, op, run, prefs, fullscreen, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun TaskLog(data: ViewerData, op: Operation, run: TaskRun?, prefs: TaskPreferences,
                    list: LazyListState, modifier: Modifier) {
    val platform = LocalPikoPlatform.current
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    var paths by remember(prefs.paths) { mutableStateOf(prefs.paths) }
    var message by remember(run?.header?.id) { mutableStateOf("") }
    var now by remember { mutableStateOf(Clock.System.now().toEpochMilliseconds()) }
    val display = prefs.copy(paths = paths)
    val h = run?.header
    val count = if (failed) h?.failures?.size ?: 0 else h?.count ?: 0
    var previous by remember(failed, h?.id) { mutableStateOf(count) }
    var unseen by remember(failed, h?.id) { mutableStateOf(0) }
    var following by remember(list) { mutableStateOf(!list.canScrollForward) }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (scrolling, more) ->
            if (scrolling || !more) following = !more
            if (!more) unseen = 0
        }
    }
    LaunchedEffect(count, failed) {
        if (count > previous) {
            if (following) list.scrollToItem(count) else unseen += count - previous
        }
        previous = count
    }
    LaunchedEffect(h?.summary?.state) {
        if (h?.summary?.state == StepState.ACTIVE) while (isActive) {
            now = Clock.System.now().toEpochMilliseconds()
            delay(1000)
        }
    }
    fun copy(value: suspend () -> String) {
        scope.launch {
            try {
                val text = value()
                ensureActive()
                platform.copyToClipboard(op.title, text)
                message = "已复制"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "复制失败，记录已失效或剪贴板不可用" }
        }
    }
    Column(modifier.fillMaxWidth()) {
        if (run != null && run.header.count > 0) ChipRow {
            Chip(if (failed) "恢复全部" else "仅看失败", failed) { failed = !failed }
            TextButton(onClick = { scope.launch { list.scrollToItem(0) } }) { Text("首条") }
            TextButton(onClick = { scope.launch { list.scrollToItem(count) } }) { Text("最新") }
            Chip("完整路径", paths) { paths = !paths }
            TextButton(onClick = { copy {
                withContext(Dispatchers.Default) {
                    buildString {
                        appendLine(op.title)
                        repeat((run.header.count + TASK_PAGE - 1) / TASK_PAGE) { i ->
                            checkNotNull(data.tasks.page(op, run, i)).forEach { appendLine(it.display(display, now)) }
                        }
                    }
                }
            } }) { Text("复制全部日志") }
        }
        if (unseen > 0) TextButton(onClick = {
            scope.launch { list.scrollToItem(count); following = true; unseen = 0 }
        }) { Text("新增 $unseen 条 ↓") }
        if (message.isNotEmpty()) Note(message)
        val cache = remember(h?.id) { mutableMapOf<Pair<Int, Int>, Deferred<List<TaskLine>?>>() }
        val loader = rememberCoroutineScope()
        DisposableEffect(cache) { onDispose { cache.values.forEach { it.cancel() } } }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = list) {
            item {
                Text(op.guide)
                if (h?.count == 1) Note("未提供分步记录")
                if (h?.count == 0) Note(h.summary.text)
                if (failed && count == 0) Note("没有失败记录")
                if (run == null) TextButton(onClick = { copy { op.guide } }) { Text("复制说明") }
            }
            if (run != null) items(count) { pos ->
                val n = if (failed) run.header.failures[pos] else pos
                val page = n / TASK_PAGE
                val revision = minOf(run.header.count, (page + 1) * TASK_PAGE + 1)
                key(run.header.id, n, revision) {
                    val line by produceState<TaskLine?>(null) {
                        val slot = page to revision
                        if (slot !in cache && cache.size >= 6) cache.remove(cache.keys.first())
                        val rows = cache.getOrPut(slot) { loader.async { data.tasks.page(op, run, page) } }.await()
                        value = rows?.getOrNull(n % TASK_PAGE) ?: TaskLine("第 ${n + 1} 条记录不可用")
                    }
                    line?.let { row ->
                        Text(row.display(display, now), Modifier.padding(top = 8.dp))
                        TextButton(onClick = { copy { checkNotNull(data.tasks.page(op, run, page))[n % TASK_PAGE].display(display, now) } }) { Text("复制本条") }
                    } ?: Note("正在读取记录…")
                }
            }
        }
    }
}
