package dev.piko.ui.viewer

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.dp
import dev.piko.shared.viewer.*
import dev.piko.ui.components.onSecondaryPress
import dev.piko.ui.components.rememberDownloadLauncher
import io.github.nihildigit.pikpak.FileStat
import dev.piko.ui.platform.LocalPikoPlatform
import kotlinx.coroutines.launch
import kotlin.math.abs

internal val LocalViewerPlaying = compositionLocalOf { false }
internal val LocalViewerKeys = compositionLocalOf<ViewerKeys?> { null }

internal class ViewerKeys {
    var handle: ((KeyEvent) -> Boolean)? = null
}

@Composable
internal fun viewerShortcuts(grid: LazyGridState, data: ViewerData, search: FocusRequester? = null,
                             typing: Boolean = false, refresh: () -> Unit) {
    val keys = LocalViewerKeys.current ?: return
    val scope = rememberCoroutineScope()
    val handler by rememberUpdatedState<(KeyEvent) -> Boolean> { event ->
        when {
            event.type != KeyEventType.KeyDown -> false
            event.isCtrlPressed && event.key == Key.F && search != null -> {
                scope.launch {
                    grid.scrollToItem(0)
                    withFrameNanos { }
                    if (grid.layoutInfo.visibleItemsInfo.any { it.index == 0 }) search.requestFocus()
                }
                true
            }
            typing -> false
            event.key == Key.F5 -> { refresh(); true }
            event.isCtrlPressed && event.key == Key.Zero -> {
                data.settings.change { it.copy(details = it.details.copy(columns = 0)) }
                true
            }
            event.key == Key.MoveHome || event.key == Key.MoveEnd -> {
                scope.launch { grid.scrollToItem(if (event.key == Key.MoveHome) 0 else (grid.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)) }
                true
            }
            else -> false
        }
    }
    DisposableEffect(keys, grid) {
        val callback: (KeyEvent) -> Boolean = { handler(it) }
        keys.handle = callback
        onDispose { if (keys.handle === callback) keys.handle = null }
    }
}

internal class WheelSteps {
    private var total = 0f
    private var last = -1000L
    private var input = -1000L
    fun step(delta: Float, now: Long): Int {
        if (now - last < 160 || !delta.isFinite()) return 0
        if (total * delta < 0 || now - input > 220) total = 0f
        input = now
        total += delta
        if (abs(total) < .75f) return 0
        val direction = if (total > 0) 1 else -1
        total = 0f
        last = now
        return direction
    }
}

@Composable
internal fun Modifier.viewerWheel(enabled: Boolean, ctrl: Boolean = false, step: (Int) -> Unit): Modifier {
    if (!enabled) return this
    val latest by rememberUpdatedState(step)
    return pointerInput(ctrl) {
        val steps = WheelSteps()
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                if (e.type != PointerEventType.Scroll || e.keyboardModifiers.isCtrlPressed != ctrl) continue
                val change = e.changes.firstOrNull() ?: continue
                if (change.isConsumed) continue
                val delta = change.scrollDelta
                val amount = if (abs(delta.x) > abs(delta.y)) delta.x else delta.y
                if (amount == 0f) continue
                e.changes.forEach { it.consume() }
                val direction = steps.step(amount, change.uptimeMillis)
                if (direction != 0) latest(direction)
            }
        }
    }
}

@Composable
internal fun MovieRow(adaptive: Boolean = false, content: LazyListScope.() -> Unit) {
    if (!LocalPikoPlatform.current.windowsInput) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
        return
    }
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    fun move(delta: Int) {
        scope.launch { state.animateScrollBy(delta * state.layoutInfo.viewportSize.width * .82f) }
    }
    Row(Modifier.fillMaxWidth().viewerWheel(state.canScrollForward || state.canScrollBackward, step = ::move),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton({ move(-1) }, enabled = state.canScrollBackward) { Text("❮") }
        BoxWithConstraints(Modifier.weight(1f)) {
            val width = if (adaptive) (maxWidth + 8.dp) / ((maxWidth.value / 144).toInt().coerceAtLeast(1)) - 8.dp else 116.dp
            CompositionLocalProvider(LocalMovieWidth provides width) {
                LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
            }
        }
        IconButton({ move(1) }, enabled = state.canScrollForward) { Text("❯") }
    }
}
internal val LocalMovieWidth = compositionLocalOf { 116.dp }

@Composable
internal fun CarouselOptions(data: ViewerData, prefs: CarouselPreferences) {
    fun save(next: CarouselPreferences) = data.settings.change { it.copy(details = it.details.copy(carousel = next)) }
    @Composable fun option(label: String, value: Boolean, update: (Boolean) -> CarouselPreferences) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f))
            Switch(value, { save(update(it)) })
        }
    }
    SectionTitle("首页轮播")
    option("启用自动轮播", prefs.automatic) { prefs.copy(automatic = it) }
    option("鼠标悬停暂停", prefs.pauseOnHover) { prefs.copy(pauseOnHover = it) }
    option("滚轮切换影片", prefs.wheel) { prefs.copy(wheel = it) }
    option("鼠标拖动切换", prefs.drag) { prefs.copy(drag = it) }
    option("显示分页指示器", prefs.dots) { prefs.copy(dots = it) }
    option("显示左右导航箭头", prefs.arrows) { prefs.copy(arrows = it) }
    SectionTitle("轮播间隔")
    ChipRow { listOf(3, 5, 8, 10, 15).forEach { Chip("$it 秒", prefs.seconds == it) { save(prefs.copy(seconds = it)) } } }
    SectionTitle("切换动画")
    ChipRow { listOf("水平滑动", "淡入淡出", "无动画").forEach { Chip(it, prefs.animation == it) { save(prefs.copy(animation = it)) } } }
}

internal class MovieActions(
    val data: ViewerData,
    val saved: Set<String>,
    val details: (FileStat) -> Unit,
    val download: (List<FileStat>) -> Unit,
    val order: List<String>,
    val select: ((Set<String>?) -> Unit)?,
    val selection: Set<String>,
)
internal val LocalMovieActions = compositionLocalOf<MovieActions?> { null }

internal fun selectMovies(order: List<String>, selected: Set<String>, anchor: String?, id: String, range: Boolean): Set<String> {
    val start = if (range && anchor != null) order.indexOf(anchor) else -1
    val end = if (start >= 0) order.indexOf(id) else -1
    return when {
        end >= 0 -> selected + order.subList(minOf(start, end), maxOf(start, end) + 1)
        id in selected -> selected - id
        else -> selected + id
    }
}

@Composable
internal fun movieActions(data: ViewerData, saved: Set<String>, order: List<String>,
                          selection: Set<String> = emptySet(), select: ((Set<String>?) -> Unit)? = null,
                          details: (FileStat) -> Unit): MovieActions? {
    if (!LocalPikoPlatform.current.windowsInput) return null
    val downloads = rememberDownloadLauncher()
    return MovieActions(data, saved, details, { downloads.download(it) }, order, select, selection)
}

@Composable
internal fun Modifier.movieMenu(file: FileStat, play: (FileStat) -> Unit): Modifier {
    val tools = LocalMovieActions.current ?: return this
    var open by remember(file.id) { mutableStateOf(false) }
    if (open) MovieMenu(file, tools, { play(file) }, null) { open = false }
    return onSecondaryPress(true) { open = true }
}

@Composable
internal fun MovieMenu(file: FileStat, tools: MovieActions, play: () -> Unit, more: (() -> Unit)?, close: () -> Unit) {
    DropdownMenu(expanded = true, onDismissRequest = close) {
        fun apply(action: () -> Unit) { close(); action() }
        DropdownMenuItem({ Text("播放") }, { apply(play) })
        DropdownMenuItem({ Text("影片详情") }, { apply { tools.details(file) } })
        DropdownMenuItem({ Text(if (file.id in tools.saved) "取消收藏" else "收藏") }, { apply { tools.data.toggleMovie(file.id) } })
        DropdownMenuItem({ Text("下载") }, { apply { tools.download(listOf(file)) } })
        if (more != null) DropdownMenuItem({ Text("更多操作") }, { apply(more) })
    }
}

@Composable
internal fun LetterRail(names: List<String>, grid: LazyGridState, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val entries = remember(names) {
        names.mapIndexed { i, name ->
            val initial = name.trimStart().firstOrNull()?.uppercaseChar()
            (initial?.takeIf { it.isLetter() } ?: '#') to i + 1
        }.distinctBy { it.first }.sortedBy { it.first }
    }
    if (entries.size < 2) return
    Column(modifier.verticalScroll(rememberScrollState())) {
        entries.forEach { (letter, i) ->
            Box(Modifier.size(24.dp).clickable { scope.launch { grid.scrollToItem(i) } }, contentAlignment = Alignment.Center) {
                Text(letter.toString(), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

internal class SelectionAnchor { var id: String? = null }
internal val LocalAnchor = staticCompositionLocalOf { SelectionAnchor() }

@Composable
internal fun Modifier.selectWithMouse(file: FileStat, tools: MovieActions?, order: List<String>?): Modifier {
    if (tools?.select == null) return this
    val anchor = LocalAnchor.current
    val latest by rememberUpdatedState(tools)
    return pointerInput(file.id, order) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Press || !event.buttons.isPrimaryPressed) continue
                val shift = event.keyboardModifiers.isShiftPressed
                val ctrl = event.keyboardModifiers.isCtrlPressed
                if (shift || ctrl) {
                    val actions = latest
                    val ids = selectMovies(order ?: actions.order, actions.selection, anchor.id, file.id, shift)
                    actions.select?.invoke(ids.takeIf { it.isNotEmpty() })
                    event.changes.forEach { it.consume() }
                }
                if (!shift || anchor.id == null) anchor.id = file.id
            }
        }
    }
}

@Composable
internal fun SelectionBar(ids: Set<String>, actions: MovieActions?, file: (String) -> FileStat?, clear: () -> Unit) {
    if (actions == null) return
    ChipRow {
        Text("已选 " + ids.size + " 部")
        TextButton({ actions.download(ids.mapNotNull(file)) }) { Text("下载") }
        TextButton({
            actions.data.settings.change { it.copy(videoFavourites = it.videoFavourites + ids) }
            clear()
        }) { Text("收藏") }
        TextButton(clear) { Text("取消选择") }
    }
}

internal fun carouselPage(current: Int, delta: Int, count: Int): Int = if (count <= 1) 0 else (current + delta).mod(count)
