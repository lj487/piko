package dev.piko.ui.viewer

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.LocalWindowInfo
import dev.piko.ui.components.onPointerHover
import dev.piko.ui.platform.LocalPikoPlatform
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.data.ThumbnailScale
import dev.piko.shared.viewer.*
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.PosterSpoilerBlur
import dev.piko.ui.components.SpoilerThumbnail
import dev.piko.ui.components.filePresentation
import dev.piko.ui.theme.LocalPikoMotion
import dev.piko.ui.theme.LocalWindowVisible
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun ViewerData.toggleMovie(id: String) = settings.change {
    it.copy(videoFavourites = if (id in it.videoFavourites) it.videoFavourites - id else it.videoFavourites + id)
}

@Composable
internal fun FeaturedCarousel(
    files: List<FileStat>, index: PeopleIndex?, choices: ViewerChoices, data: ViewerData,
    history: List<Watched>, details: ((FileStat) -> Unit)? = null, play: (FileStat) -> Unit,
) {
    if (files.isEmpty()) return
    var paused by rememberSaveable { mutableStateOf(false) }
    // Keep the page count, key lookup and in-flight scrolls on one snapshot of the IDs.
    key(files.map { it.id }) {
        FeaturedPages(files, index, choices, data, history, details, play, paused) { paused = !paused }
    }
}

@Composable
private fun FeaturedPages(
    files: List<FileStat>, index: PeopleIndex?, choices: ViewerChoices, data: ViewerData,
    history: List<Watched>, details: ((FileStat) -> Unit)?, play: (FileStat) -> Unit, paused: Boolean, togglePause: () -> Unit,
) {
    val windows = LocalPikoPlatform.current.windowsInput
    val ios = dev.piko.ui.theme.LocalAppearance.current.iosUnified
    val pager = rememberPagerState { files.size }
    val scope = rememberCoroutineScope()
    val prefs = LocalPikoServices.current.preferences
    val concealed by prefs.spoilerBlurFlow.collectAsStateWithLifecycle(initialValue = prefs.currentSnapshot.spoilerBlurEnabled)
    val reduced = LocalPikoMotion.current.reduced
    val dragging by pager.interactionSource.collectIsDraggedAsState()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    // 自动滚动也会触发 isScrollInProgress，不能用它作为启动动画的 effect 键。
    LaunchedEffect(pager, pager.settledPage, dragging, paused, reduced, lifecycle) {
        if (windows || paused || reduced || dragging || files.size < 2 || lifecycle != Lifecycle.State.RESUMED) return@LaunchedEffect
        delay(6500)
        if (!pager.isScrollInProgress) pager.animateScrollToPage((pager.currentPage + 1) % files.size)
    }
    val colors = MaterialTheme.colorScheme
    val target = when (choices.details.featuredTheme) {
        FeaturedTheme.SYSTEM -> colors.surfaceContainer
        FeaturedTheme.TONAL -> if (ios) colors.surfaceVariant else colors.secondaryContainer
        FeaturedTheme.CINEMA -> Color(0xff17191f)
    }
    val background = if (reduced) target else animateColorAsState(target, label = "featured theme").value
    Column {
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = background,
            contentColor = if (choices.details.featuredTheme == FeaturedTheme.CINEMA) Color.White else contentColorFor(target)) {
            BoxWithConstraints {
                val scale = LocalDensity.current.fontScale
                val large = scale > 1.25f
                val frame = (maxWidth * (if (ios) .72f else 9f / 16f)).coerceIn(if (large) 224.dp else 176.dp, 380.dp)
                val allowPair = allowPortraitPair(choices.details.pairedPortraits, concealed, maxWidth.value, scale)
                val content: @Composable (Int) -> Unit = { page ->
                    val file = files[page]
                    val cover = file.withPoster(index)
                    var layout by remember(file.id, cover.hash, concealed) { mutableStateOf(CoverLayout.UNKNOWN) }
                    val portrait = layout == CoverLayout.PORTRAIT
                    val next = if (allowPair && portrait && files.size > 1) files[(page + 1) % files.size] else null
                    val nextCover = next?.withPoster(index)
                    var otherLayout by remember(next?.id, nextCover?.hash) { mutableStateOf(CoverLayout.UNKNOWN) }
                    val paired = next != null && otherLayout == CoverLayout.PORTRAIT
                    val owner = index?.withVideo(file.id)?.name
                    val badge = if (choices.details.badges) index.marks(file.id, file.name).badge else null
                    Column {
                        Row(Modifier.fillMaxWidth().height(frame), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(if (portrait && !paired) .45f else .5f).fillMaxHeight()
                                .movieMenu(file, play)
                                .clickable(onClickLabel = "播放 ${file.name}") { play(file) }, contentAlignment = Alignment.Center) {
                                if (concealed) Text("封面已隐藏")
                                else FeaturedImage(file, cover, layout) { layout = it }
                            }
                            if (portrait) Box(Modifier.weight(if (paired) .5f else .55f).fillMaxHeight(),
                                contentAlignment = Alignment.Center) {
                                // 候选图只在左图已确认为竖版时解码。比例未确认前右侧始终显示当前影片资料。
                                if (next != null && nextCover != null && (paired || otherLayout == CoverLayout.UNKNOWN)) {
                                    val opacity = if (paired) 1f else 0f
                                    val opacityValue = if (reduced) opacity else animateFloatAsState(opacity, label = "second poster").value
                                    Box(Modifier.fillMaxSize().graphicsLayer { alpha = opacityValue }
                                        .then(if (paired) Modifier.movieMenu(next, play).clickable(onClickLabel = "播放 ${next.name}") { play(next) } else Modifier)) {
                                        key(next.id, nextCover.hash) {
                                            FeaturedImage(next, nextCover, otherLayout, placeholder = false) { otherLayout = it }
                                        }
                                    }
                                }
                                if (!paired) Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                                    if (!large && owner != null) Text(owner, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (!large && badge != null) Text(badge, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth()) {
                            val visible = if (paired) listOf(file, next) else listOf(file)
                            visible.forEach { movie ->
                                key(movie.id) {
                                    Column(Modifier.weight(1f)) {
                                        val marks = if (choices.details.badges) index.marks(movie.id, movie.name).badge else null
                                        val caption = if (portrait && !paired && !large) "精选推荐"
                                            else listOfNotNull(marks, movie.name).joinToString(" · ")
                                        Text(caption, Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                            style = if (ios) MaterialTheme.typography.titleLarge else LocalTextStyle.current,
                                            maxLines = if (ios) 2 else 1, overflow = TextOverflow.Ellipsis)
                                        if (ios) IosFeaturedActions(movie, data, movie.id in choices.videoFavourites,
                                            history.any { it.fileId == movie.id && it.resumable }, details, play)
                                        else FeaturedActions(movie, paired, movie.id in choices.videoFavourites,
                                            history.any { it.fileId == movie.id && it.resumable }, data, play)
                                    }
                                }
                            }
                        }
                    }
                }
                if (windows) {
                    WindowSlides(files.size, choices.details.carousel, paused, togglePause,
                        lifecycle == Lifecycle.State.RESUMED, reduced, content)
                } else HorizontalPager(pager, Modifier.fillMaxWidth(), key = { files[it].id }) { page -> content(page) }
            }
        }
        if (ios && !windows && files.size > 1) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center) {
                val current = pager.currentPage.coerceIn(files.indices)
                val count = minOf(files.size, 7)
                val start = (current - count / 2).coerceIn(0, files.size - count)
                repeat(count) { dot ->
                    val active = dot + start == current
                    Surface(Modifier.padding(3.dp).size(if (active) 9.dp else 6.dp),
                        shape = androidx.compose.foundation.shape.CircleShape,
                        color = if (active) colors.onSurface else colors.outlineVariant) {}
                }
                Text("${current + 1} / ${files.size}", Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelSmall)
                if (!reduced) TextButton(onClick = togglePause) { Text(if (paused) "自动轮播" else "暂停轮播") }
            }
        } else if (!windows && files.size > 1) ChipRow {
            fun move(delta: Int) {
                scope.launch {
                    val target = (pager.currentPage + files.size + delta) % files.size
                    if (reduced) pager.scrollToPage(target) else pager.animateScrollToPage(target)
                }
            }
            TextButton(onClick = { move(-1) }) { Text("上一部") }
            Text("${pager.currentPage.coerceAtMost(files.lastIndex) + 1} / ${files.size}")
            TextButton(onClick = { move(1) }) { Text("下一部") }
            if (!reduced) TextButton(onClick = togglePause) { Text(if (paused) "自动轮播" else "暂停轮播") }
        }
    }
}

@Composable
private fun FeaturedImage(file: FileStat, cover: FileStat, layout: CoverLayout,
                          placeholder: Boolean = true, resolved: (CoverLayout) -> Unit) {
    var failed by remember(file.id, cover.hash, file.hash) { mutableIntStateOf(0) }
    val visual = (if (failed == 0) cover else file).filePresentation().visual
    val model = visual.thumbnail.takeIf { failed < 2 }
    if (model == null) {
        if (placeholder) Text("暂无封面")
        return
    }
    key(file.id, model) {
        SpoilerThumbnail(model, false, PosterSpoilerBlur,
            modifier = if (layout == CoverLayout.CENTER) Modifier.fillMaxSize(.94f) else Modifier.fillMaxSize(),
            thumbnailScale = ThumbnailScale.FIT, stableId = visual.stableId,
            onAspectRatio = { resolved(coverLayout(it)) },
            onError = {
                resolved(CoverLayout.UNKNOWN)
                failed = if (failed == 0 && cover.hash != file.hash) 1 else 2
            })
    }
}

@Composable
private fun FeaturedActions(file: FileStat, compact: Boolean, saved: Boolean, resume: Boolean,
                            data: ViewerData, play: (FileStat) -> Unit) {
    val tools = LocalMovieActions.current
    val action = if (resume) "续播" else "播放"
    fun hide() = data.settings.change {
        it.copy(details = it.details.copy(hiddenPicks = it.details.hiddenPicks + file.id))
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        if (compact) {
            IconButton(onClick = { play(file) }) { Icon(Icons.Filled.PlayArrow, "$action ${file.name}") }
            IconButton(onClick = { data.toggleMovie(file.id) }) {
                Icon(if (saved) Icons.Filled.Star else Icons.Outlined.StarBorder,
                    (if (saved) "取消收藏 " else "收藏 ") + file.name)
            }
            if (tools != null) IconButton({ tools.details(file) }) { Icon(Icons.Outlined.Info, "影片详情") }
            IconButton(onClick = ::hide) { Icon(Icons.Outlined.VisibilityOff, "隐藏 ${file.name}") }
        } else ChipRow {
            Button(onClick = { play(file) }) { Text(action) }
            Chip(if (saved) "已收藏" else "收藏", saved) { data.toggleMovie(file.id) }
            if (tools != null) TextButton({ tools.details(file) }) { Text("详情") }
            TextButton(onClick = ::hide, colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)) { Text("隐藏") }
        }
    }
}

@Composable
private fun WindowSlides(count: Int, prefs: CarouselPreferences, paused: Boolean, toggle: () -> Unit,
                         active: Boolean, reduced: Boolean, content: @Composable (Int) -> Unit) {
    var page by remember(count) { mutableIntStateOf(0) }
    var direction by remember { mutableIntStateOf(1) }
    var hovered by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var restart by remember { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    fun move(delta: Int) {
        restart++
        direction = if (delta < 0) -1 else 1
        page = carouselPage(page, delta, count)
    }
    val running = count > 1 && active && LocalWindowVisible.current && LocalWindowInfo.current.isWindowFocused &&
        !LocalViewerPlaying.current && prefs.automatic && !paused && !dragging && !(prefs.pauseOnHover && hovered)
    LaunchedEffect(running, restart, prefs.seconds) {
        if (running) {
            delay(prefs.seconds.coerceIn(3, 15) * 1000L)
            move(1)
        }
    }
    val drag = if (!prefs.drag || count < 2) Modifier else Modifier.pointerInput(count) {
        var x = 0f
        detectHorizontalDragGestures(
            onDragStart = { dragging = true; x = 0f },
            onDragCancel = { dragging = false },
            onDragEnd = {
                dragging = false
                if (kotlin.math.abs(x) > 30.dp.toPx()) move(if (x < 0) 1 else -1)
            },
        ) { change, delta -> change.consume(); x += delta }
    }
    Box(Modifier.fillMaxWidth().onPointerHover { hovered = it }
        .viewerWheel(prefs.wheel && count > 1) { focus.requestFocus(); move(it) }
        .onPreviewKeyEvent {
            if (count < 2 || it.type != KeyEventType.KeyDown) false
            else when (it.key) {
                Key.DirectionLeft -> { move(-1); true }
                Key.DirectionRight -> { move(1); true }
                else -> false
            }
        }.focusRequester(focus).focusable().then(drag)) {
        AnimatedContent(page, transitionSpec = {
            when {
                reduced || prefs.animation == "无动画" -> EnterTransition.None togetherWith ExitTransition.None
                prefs.animation == "淡入淡出" -> fadeIn(tween(300)) togetherWith fadeOut(tween(300))
                else -> slideInHorizontally(tween(300)) { it * direction } togetherWith
                    slideOutHorizontally(tween(300)) { -it * direction }
            }
        }, label = "首页精选") { content(it) }
        if (count > 1) {
            if (hovered && prefs.arrows) {
                FilledTonalIconButton({ move(-1) }, Modifier.align(Alignment.CenterStart)) { Text("❮") }
                FilledTonalIconButton({ move(1) }, Modifier.align(Alignment.CenterEnd)) { Text("❯") }
            }
            FilledTonalButton(toggle, Modifier.align(Alignment.TopEnd).padding(6.dp), enabled = prefs.automatic) {
                Text((if (paused || !prefs.automatic) "▶" else "Ⅱ") + "  ${page + 1}/$count")
            }
            if (prefs.dots) Surface(Modifier.align(Alignment.BottomCenter).padding(bottom = 84.dp),
                shape = MaterialTheme.shapes.large, color = Color.Black.copy(alpha = .5f)) {
                Row { repeat(count) { i ->
                    IconButton({ move(i - page) }, Modifier.size(30.dp)) {
                        Text(if (i == page) "●" else "○", color = Color.White)
                    }
                } }
            }
        }
    }
}

@Composable
private fun IosFeaturedActions(file: FileStat, data: ViewerData, saved: Boolean, resume: Boolean,
                               details: ((FileStat) -> Unit)?, play: (FileStat) -> Unit) {
    var open by remember(file.id) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { play(file) }, modifier = Modifier.weight(1f).heightIn(min = 44.dp),
            contentPadding = PaddingValues(horizontal = 8.dp),
            colors = ButtonDefaults.buttonColors(containerColor = LocalContentColor.current,
                contentColor = if (LocalContentColor.current == Color.White) Color.Black else MaterialTheme.colorScheme.surfaceContainer)) {
            Icon(Icons.Filled.PlayArrow, null)
            Text(if (resume) "续播" else "播放")
        }
        Box {
            IconButton(onClick = { open = true }) { Icon(Icons.Outlined.MoreHoriz, "更多影片操作") }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                if (details != null) DropdownMenuItem(text = { Text("影片详情") }, onClick = { open = false; details(file) })
                DropdownMenuItem(text = { Text(if (saved) "取消收藏" else "收藏") },
                    onClick = { open = false; data.toggleMovie(file.id) })
                DropdownMenuItem(text = { Text("隐藏这部精选") }, onClick = {
                    open = false
                    data.preferences { it.copy(hiddenPicks = it.hiddenPicks + file.id) }
                })
            }
        }
    }
}
