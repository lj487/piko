package dev.piko.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.shared.media.AUTO_QUALITY
import dev.piko.shared.media.ORIGINAL_QUALITY
import dev.piko.shared.media.player.PlayerScreenState
import dev.piko.shared.media.player.trackDisplayNames
import dev.piko.ui.format.formatDurationMillis
import kotlinx.coroutines.delay

internal enum class TvKey { OK, LEFT, RIGHT, UP, DOWN, BACK, PLAY_PAUSE, PLAY, PAUSE, FORWARD, REWIND, NEXT, PREVIOUS, MENU }

internal fun tvKeyOf(key: Key): TvKey? = when (key) {
    Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.ButtonA, Key.Spacebar -> TvKey.OK
    Key.DirectionLeft -> TvKey.LEFT
    Key.DirectionRight -> TvKey.RIGHT
    Key.DirectionUp -> TvKey.UP
    Key.DirectionDown -> TvKey.DOWN
    Key.Back, Key.Escape -> TvKey.BACK
    Key.MediaPlayPause -> TvKey.PLAY_PAUSE
    Key.MediaPlay -> TvKey.PLAY
    Key.MediaPause, Key.MediaStop -> TvKey.PAUSE
    Key.MediaFastForward -> TvKey.FORWARD
    Key.MediaRewind -> TvKey.REWIND
    Key.MediaNext -> TvKey.NEXT
    Key.MediaPrevious -> TvKey.PREVIOUS
    Key.Menu -> TvKey.MENU
    else -> null
}

/** 连着按方向键时一次跳多远：头几下十秒，按住不放就越跳越大。 */
internal fun tvSeekStep(presses: Int): Long = when {
    presses < 6 -> 10_000L
    presses < 16 -> 30_000L
    else -> 60_000L
}

internal fun tvSeekTarget(from: Long, duration: Long, forward: Boolean, presses: Int): Long {
    val end = if (duration > 0) duration - 1_000L else Long.MAX_VALUE
    return (from + if (forward) tvSeekStep(presses) else -tvSeekStep(presses)).coerceIn(0L, end.coerceAtLeast(0L))
}

private enum class TvList { SUBTITLES, AUDIO, QUALITY, SPEED, EPISODES }

private val TV_SPEEDS = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)

/**
 * 电视上的播放控制，只用遥控器：左右快退快进，确认键暂停，上下键出控制条，返回键先收起再退出。
 * 能切字幕、音轨、画质（含原画）、倍速和列表里的别的视频。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvPlayerControls(state: PlayerScreenState, onExit: () -> Unit, modifier: Modifier = Modifier) {
    var barShown by remember { mutableStateOf(false) }
    var list by remember { mutableStateOf<TvList?>(null) }
    // 上次动遥控器之后控制条还留多久
    var activity by remember { mutableIntStateOf(0) }
    var seekTo by remember { mutableStateOf<Long?>(null) }
    var presses by remember { mutableIntStateOf(0) }
    var position by remember { mutableLongStateOf(0L) }
    val root = remember { FocusRequester() }
    val firstButton = remember { FocusRequester() }

    LaunchedEffect(state) {
        while (true) {
            position = state.positionMillis
            delay(250)
        }
    }
    LaunchedEffect(barShown, list) {
        if (!barShown && list == null) runCatching { root.requestFocus() }
        if (barShown && list == null) {
            delay(60)
            runCatching { firstButton.requestFocus() }
        }
    }
    LaunchedEffect(barShown, list, activity, state.isPlaying) {
        if (barShown && list == null && state.isPlaying) {
            delay(6_000)
            barShown = false
        }
    }
    // 快进快退攒到停手才真的跳，按住不放时不会每一下都重新缓冲
    LaunchedEffect(seekTo) {
        val target = seekTo ?: return@LaunchedEffect
        delay(500)
        state.seekTo(target)
        delay(700)
        seekTo = null
        presses = 0
    }

    fun seek(forward: Boolean) {
        val from = seekTo ?: state.positionMillis
        presses++
        seekTo = tvSeekTarget(from, state.durationMillis, forward, presses)
    }

    fun media(key: TvKey): Boolean {
        when (key) {
            TvKey.PLAY_PAUSE -> state.togglePlayPause()
            TvKey.PLAY -> state.play()
            TvKey.PAUSE -> state.pause()
            TvKey.FORWARD -> seek(true)
            TvKey.REWIND -> seek(false)
            TvKey.NEXT -> state.playNext()
            TvKey.PREVIOUS -> state.playPrevious()
            else -> return false
        }
        return true
    }

    val held = remember { mutableSetOf<TvKey>() }

    fun onKey(event: KeyEvent): Boolean {
        val key = tvKeyOf(event.key) ?: return false
        if (key == TvKey.BACK) return false
        activity++
        if (event.type != KeyEventType.KeyDown) {
            held -= key
            return !barShown && list == null
        }
        // 按住不放只有快进快退算连按
        val repeated = !held.add(key)
        val seeking = key == TvKey.LEFT || key == TvKey.RIGHT || key == TvKey.FORWARD || key == TvKey.REWIND
        if (repeated && !seeking && !barShown && list == null) return true
        if (media(key)) return true
        // 控制条或列表开着：方向和确认交给焦点
        if (barShown || list != null) return false
        when (key) {
            TvKey.OK -> if (state.errorMessage != null) state.retry() else state.togglePlayPause()
            TvKey.LEFT -> seek(false)
            TvKey.RIGHT -> seek(true)
            else -> barShown = true
        }
        return true
    }

    BackHandler {
        when {
            list != null -> list = null
            barShown -> barShown = false
            else -> onExit()
        }
    }

    Box(modifier.fillMaxSize().focusRequester(root).onPreviewKeyEvent(::onKey).focusable()) {
        if (state.isLoading && state.errorMessage == null) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Color.White)
                state.loadingSpeedText?.let { Text(it, color = Color.White, modifier = Modifier.padding(top = 12.dp)) }
            }
        }
        state.errorMessage?.let { message ->
            Column(
                Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.75f), RoundedCornerShape(16.dp)).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(message, color = Color.White, style = MaterialTheme.typography.titleLarge)
                Text(tv("按确认键重试，按返回键退出", "OK to retry, Back to leave"), color = Color.White.copy(alpha = 0.8f), modifier = Modifier.padding(top = 12.dp))
            }
        }
        val shownSeek = seekTo
        AnimatedVisibility(
            visible = barShown || list != null || shownSeek != null || (!state.isPlaying && !state.isLoading),
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 48.dp, vertical = 24.dp)) {
                Text(state.title, color = Color.White, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val duration = state.durationMillis
                val at = shownSeek ?: position
                Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(formatDurationMillis(at), color = Color.White)
                    LinearProgressIndicator(
                        progress = { if (duration > 0) (at.toFloat() / duration).coerceIn(0f, 1f) else 0f },
                        modifier = Modifier.weight(1f).padding(horizontal = 16.dp).height(6.dp),
                    )
                    Text(if (duration > 0) formatDurationMillis(duration) else "--:--", color = Color.White)
                }
                if (barShown || list != null) {
                    Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TvButton(
                            if (state.isPlaying) tv("暂停", "Pause") else tv("播放", "Play"),
                            Modifier.focusRequester(firstButton),
                        ) { state.togglePlayPause() }
                        if (state.previousEntry != null) TvButton(tv("上一个", "Previous")) { state.playPrevious() }
                        if (state.nextEntry != null) TvButton(tv("下一个", "Next")) { state.playNext() }
                        if (state.playlist.size > 1) TvButton(tv("列表", "List")) { list = TvList.EPISODES }
                        TvButton(tv("字幕", "Subtitles")) { list = TvList.SUBTITLES }
                        if (state.audioTracks.size > 1) TvButton(tv("音轨", "Audio")) { list = TvList.AUDIO }
                        if (state.qualityOptions.isNotEmpty()) TvButton(tv("画质", "Quality")) { list = TvList.QUALITY }
                        if (state.playbackSpeed != null) TvButton(tv("倍速", "Speed")) { list = TvList.SPEED }
                    }
                }
            }
        }
        list?.let { shown -> TvChoices(state, shown, Modifier.align(Alignment.CenterEnd)) { list = null } }
    }
}

private class TvChoice(val label: String, val selected: Boolean, val choose: () -> Unit)

@Composable
private fun TvChoices(state: PlayerScreenState, list: TvList, modifier: Modifier, onDone: () -> Unit) {
    val choices: List<TvChoice> = when (list) {
        TvList.SUBTITLES -> {
            val tracks = state.subtitleTracks
            listOf(TvChoice(tv("关闭字幕", "Off"), state.selectedSubtitleTrackId == null) { state.selectSubtitleTrack(null) }) +
                trackDisplayNames(tracks).mapIndexed { i, name -> TvChoice(name, tracks[i].id == state.selectedSubtitleTrackId) { state.selectSubtitleTrack(tracks[i]) } }
        }
        TvList.AUDIO -> {
            val tracks = state.audioTracks
            trackDisplayNames(tracks).mapIndexed { i, name -> TvChoice(name, tracks[i].id == state.selectedAudioTrackId) { state.selectAudioTrack(tracks[i]) } }
        }
        TvList.QUALITY -> state.qualityOptions.map { option ->
            val label = when (option) {
                AUTO_QUALITY -> tv("自动", "Auto")
                ORIGINAL_QUALITY -> tv("原画", "Original")
                else -> option
            }
            TvChoice(label, option == state.currentQuality) { state.selectQuality(option) }
        }
        TvList.SPEED -> TV_SPEEDS.map { speed -> TvChoice("${speed}x", speed == state.playbackSpeed) { state.setSpeed(speed) } }
        TvList.EPISODES -> state.playlist.map { entry -> TvChoice(entry.name.substringBeforeLast('.'), entry.fileId == state.fileId) { state.playEntry(entry) } }
    }
    val start = remember(list) { choices.indexOfFirst { it.selected }.coerceAtLeast(0) }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (start - 3).coerceAtLeast(0))
    val focus = remember(list) { FocusRequester() }
    LaunchedEffect(list) {
        delay(60)
        runCatching { focus.requestFocus() }
    }
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxHeight().width(420.dp).background(Color.Black.copy(alpha = 0.85f)).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(choices) { i, choice ->
            TvButton(
                (if (choice.selected) "✓ " else "") + choice.label,
                (if (i == start) Modifier.focusRequester(focus) else Modifier).fillMaxWidth(),
            ) {
                choice.choose()
                onDone()
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun TvButton(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val shape = RoundedCornerShape(12.dp)
    Text(
        label,
        color = if (focused) Color.Black else Color.White,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.titleMedium,
        modifier = modifier
            .background(if (focused) Color.White else Color.White.copy(alpha = 0.12f), shape)
            .border(2.dp, if (focused) Color.White else Color.Transparent, shape)
            .clickable(source, indication = null, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
    )
}

private fun tv(zh: String, en: String) = dev.piko.shared.i18n.tr(zh, en, en, en, zh)
