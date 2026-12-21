package dev.piko.ui.viewer

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.outlined.Person
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import dev.piko.ui.theme.LocalAppearance
import androidx.compose.foundation.clickable
import androidx.compose.material3.IconButton
import androidx.compose.ui.graphics.Color
import dev.piko.ui.components.onPointerHover
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.shared.viewer.Person
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.ui.draw.clip
import dev.piko.ui.components.FileArtwork
import dev.piko.ui.components.FileArtworkFormat
import dev.piko.ui.components.filePresentation
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.ui.BiasAlignment
import dev.piko.shared.data.ThumbnailScale
import dev.piko.ui.components.PosterSpoilerBlur
import dev.piko.ui.components.SpoilerThumbnail
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.LoadProblem
import dev.piko.shared.viewer.PeopleIndex
import dev.piko.shared.viewer.Watched
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.ActionGroup
import dev.piko.ui.components.OverflowMenu
import dev.piko.ui.components.PikoEmptyState
import dev.piko.ui.components.SheetAction
import dev.piko.ui.components.ToTopOnTap
import dev.piko.ui.components.onSecondaryPress
import dev.piko.ui.screens.drive.PosterCard
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.imageThumbnailUrlOf

/** 竖版海报的网格，手机上一行三张。 */
private val LocalPosterGrid = androidx.compose.runtime.staticCompositionLocalOf<LazyGridState?> { null }

@Composable
internal fun PosterGrid(
    padding: PaddingValues,
    state: LazyGridState = rememberLazyGridState(),
    columns: Int = 0,
    onColumns: ((Int) -> Unit)? = null,
    actions: MovieActions? = null,
    letters: List<String> = emptyList(),
    content: LazyGridScope.() -> Unit,
) {
    ToTopOnTap(state)
    val resize = androidx.compose.runtime.rememberUpdatedState(onColumns)
    val count = androidx.compose.runtime.rememberUpdatedState(columns)
    val pinch = if (onColumns == null) Modifier else Modifier.pointerInput(state) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var scale = 1f
            var current = count.value.takeIf { it > 0 } ?: state.layoutInfo.maxSpan.coerceIn(2, 4)
            do {
                val event = awaitPointerEvent()
                if (event.changes.count { it.pressed } >= 2) {
                    scale *= event.calculateZoom()
                    event.changes.forEach { it.consume() }
                    if (scale > 1.2f || scale < .83f) {
                        current = (current + if (scale > 1f) -1 else 1).coerceIn(2, 4)
                        resize.value?.invoke(current)
                        scale = 1f
                    }
                }
            } while (event.changes.any { it.pressed })
        }
    }
    val platform = LocalPikoPlatform.current
    val win = platform.windowsInput
    val ios = LocalAppearance.current.iosUnified
    val anchor = remember(state) { SelectionAnchor() }
    androidx.compose.runtime.CompositionLocalProvider(LocalPosterGrid provides state, LocalMovieActions provides actions, LocalAnchor provides anchor) {
        Box(Modifier.fillMaxSize().padding(padding)) {
        LazyVerticalGrid(
            columns = if (columns in 2..(if (win) 16 else 4)) GridCells.Fixed(columns) else GridCells.Adaptive(if (ios) 100.dp else 108.dp),
            state = state,
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize().padding(end = if (!win) 0.dp else if (letters.isEmpty()) 12.dp else 38.dp)
                .then(pinch).viewerWheel(win && onColumns != null, ctrl = true) { delta ->
                    onColumns?.invoke((state.layoutInfo.maxSpan + delta).coerceIn(2, 16))
                },
            content = content,
        )
        if (win) {
            platform.ListScrollbar(state, Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            LetterRail(letters, state, Modifier.align(Alignment.CenterEnd).padding(end = 12.dp))
        }
        }
    }
}

/** 再点一次当前标签就回到最上面；从别的页退回来时不动。 */
@Composable
internal fun ScrollToTop(requests: Int, state: LazyGridState) {
    var seen by rememberSaveable { mutableIntStateOf(requests) }
    LaunchedEffect(requests) {
        if (requests != seen) {
            seen = requests
            state.animateScrollToItem(0)
        }
    }
}

/** A person's backing file may be a folder. Only its photo belongs in the circle. */
@Composable
internal fun PersonAvatar(
    person: Person,
    file: FileStat,
    hidden: Boolean,
    modifier: Modifier = Modifier,
) {
    val pictures = dev.piko.shared.viewer.ViewerMode.data?.work?.pictures
    var preview by remember(person, pictures, file.thumbnailLink) { mutableStateOf<String?>(null) }
    if (!hidden && pictures != null && person.avatarHash.isBlank()) {
        LaunchedEffect(person, pictures, file.thumbnailLink) {
            kotlinx.coroutines.delay(300)
            preview = pictures.preview(person)
        }
    }
    Box(modifier.clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center) {
        Icon(Icons.Outlined.Person, null, Modifier.fillMaxSize(.52f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!hidden) {
            var previewFailed by remember(preview) { mutableStateOf(false) }
            val photo = preview?.takeUnless { previewFailed } ?: file.thumbnailLink
            if (photo.isNotBlank()) {
                // headBox places the face at 42% of a 2:3 portrait. Keep that point centred in a square.
                SpoilerThumbnail(
                    model = photo, isBlurred = false, blur = PosterSpoilerBlur,
                    modifier = Modifier.fillMaxSize(), thumbnailScale = ThumbnailScale.CROP,
                    alignment = BiasAlignment(0f, -.48f),
                    onError = { if (photo == preview) previewFailed = true },
                )
            }
        }
    }
}

@Composable
internal fun Poster(
    file: FileStat,
    modifier: Modifier = Modifier,
    progress: Float? = null,
    starred: Boolean = false,
    /** 正在选视频时选中没有；不在选为 null。 */
    selected: Boolean? = null,
    /** 左上角的小字，比如“未整理”。 */
    badge: String? = null,
    onLongClick: (() -> Unit)? = null,
    person: Person? = null,
    order: List<String>? = null,
    source: FileStat = file,
    onClick: () -> Unit,
) {
    val win = LocalPikoPlatform.current.windowsInput
    val tools = LocalMovieActions.current.takeIf { person == null }
    var hover by remember(file.id) { mutableStateOf(false) }
    var menu by remember(file.id) { mutableStateOf(false) }
    val preferences = LocalPikoServices.current.preferences
    val blurred by preferences.spoilerBlurFlow.collectAsStateWithLifecycle(initialValue = preferences.currentSnapshot.spoilerBlurEnabled)
    // 已显示的卡片不降级。滚动中新进入视口的卡片短暂等待，掠过即取消解码。
    val grid = LocalPosterGrid.current
    var deferred by remember(file.id, grid) { mutableStateOf(grid?.isScrollInProgress == true) }
    if (deferred && !blurred) LaunchedEffect(file.id, grid) {
        kotlinx.coroutines.delay(80)
        deferred = false
    }
    val visibleFile = remember(file, blurred, deferred) {
        if (blurred || deferred) file.copy(thumbnailLink = "", hash = "") else file
    }
    if (person != null && LocalAppearance.current.iosUnified) {
        Column(modifier.combinedClickable(role = Role.Button, onClick = onClick, onLongClick = onLongClick),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                PersonAvatar(person, file, hidden = blurred || deferred, modifier = Modifier.fillMaxSize())
                if (starred) Icon(Icons.Filled.Star, "已收藏", modifier = Modifier.align(Alignment.BottomEnd)
                    .background(MaterialTheme.colorScheme.surfaceContainer, CircleShape).padding(4.dp).size(16.dp))
            }
            Text(person.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${person.videoIds.size} 部作品", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (badge != null) Text(badge, style = MaterialTheme.typography.labelSmall)
        }
        return
    }
    val interaction = if (win) modifier.onPointerHover { hover = it }.selectWithMouse(source, tools, order) else modifier
    PosterCard(
        file = visibleFile,
        isSelectionMode = selected != null || tools?.selection?.isNotEmpty() == true,
        isSelected = selected == true || tools?.selection?.contains(file.id) == true,
        isSpoilerBlurred = blurred,
        isHighlighted = false,
        onClick = if (tools != null && tools.select != null && selected == null) ({ tools.details(source) }) else onClick,
        onDoubleClick = onClick.takeIf { tools?.select != null && selected == null },
        onLongClick = onLongClick,
        onSelectToggle = {
            if (tools?.select == null) onClick() else {
                val ids = selectMovies(tools.order, tools.selection, null, file.id, false)
                tools.select.invoke(ids.takeIf { it.isNotEmpty() })
            }
        },
        onMoreClick = {},
        moreButton = false,
        modifier = when {
            tools != null -> interaction.onSecondaryPress(true) { menu = true }
            onLongClick != null && selected == null -> interaction.onSecondaryPress(true) { onLongClick() }
            else -> interaction
        },
        watchProgress = progress?.takeIf { it > 0f },
        coverOverlay = if (starred || badge != null || hover || menu) {
            {
                if (tools != null && menu) MovieMenu(source, tools, onClick, onLongClick) { menu = false }
                if (hover && person != null) {
                    Text(person.name + "\n" + person.videoIds.size + " 部 · " + person.latest.take(10),
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = .74f)).padding(4.dp),
                        color = Color.White, style = MaterialTheme.typography.labelSmall)
                }
                if (hover && tools != null) {
                    IconButton(onClick, Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = .5f), MaterialTheme.shapes.large)) {
                        Text("▶", color = Color.White)
                    }
                    IconButton({ tools.data.toggleMovie(source.id) }, Modifier.align(Alignment.TopEnd)) {
                        Text(if (source.id in tools.saved) "★" else "☆", color = Color.Yellow)
                    }
                    Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = .75f)),
                        horizontalArrangement = Arrangement.SpaceEvenly) {
                        @Composable fun action(label: String, click: () -> Unit) {
                            Text(label, Modifier.clickable(onClick = click).padding(vertical = 8.dp), color = Color.White,
                                style = MaterialTheme.typography.labelSmall)
                        }
                        action("详情") { tools.details(source) }
                        action("下载") { tools.download(listOf(source)) }
                        action("⋯") { menu = true }
                    }
                }
                if (starred && !(hover && tools != null)) {
                    Icon(
                        Icons.Filled.Star,
                        contentDescription = tr("已收藏", "Favourite", "お気に入り", "즐겨찾기", "已收藏"),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(20.dp),
                    )
                }
                if (badge != null) {
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        modifier = Modifier.align(Alignment.TopStart).padding(6.dp)
                            .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
        } else {
            null
        },
    )
}

/** Reuse the regular image pipeline, including the account's spoiler preference. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun ViewerBanner(file: FileStat, modifier: Modifier = Modifier, title: String? = null,
                          onLongClick: (() -> Unit)? = null, fullFrame: Boolean = false, play: () -> Unit) {
    val prefs = LocalPikoServices.current.preferences
    val blur by prefs.spoilerBlurFlow.collectAsStateWithLifecycle(initialValue = prefs.currentSnapshot.spoilerBlurEnabled)
    val item = file.filePresentation()
    var failed by remember(file) { mutableStateOf(false) }
    var attempt by remember(file) { mutableIntStateOf(0) }
    Box(modifier.aspectRatio(16f / 9f).clip(MaterialTheme.shapes.large)
        .combinedClickable(onClickLabel = "播放 ${file.name}", onLongClick = onLongClick, onClick = play)) {
        if (blur) Text("封面已隐藏", Modifier.align(Alignment.Center))
        else androidx.compose.runtime.key(file.id, item.visual.thumbnail, attempt) {
            val cover = item.visual.thumbnail
            if (fullFrame && cover != null) {
                SpoilerThumbnail(
                    model = cover, isBlurred = false, blur = PosterSpoilerBlur,
                    modifier = Modifier.fillMaxSize(), thumbnailScale = ThumbnailScale.FIT,
                    stableId = item.visual.stableId, onError = { failed = true },
                )
                if (!failed) Icon(Icons.Filled.PlayArrow, null,
                    Modifier.align(Alignment.BottomEnd).padding(8.dp).size(36.dp)
                        .background(Color.Black.copy(alpha = .55f), CircleShape).padding(6.dp),
                    tint = Color.White)
            } else {
                FileArtwork(item.visual, FileArtworkFormat.Poster,
                    modifier = Modifier.fillMaxSize(), onCoverError = { failed = true })
            }
        }
        if (title != null) Text(title, Modifier.align(Alignment.BottomStart).fillMaxWidth()
            .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = .6f)).padding(10.dp),
            color = androidx.compose.ui.graphics.Color.White, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        if (!blur && failed) androidx.compose.material3.FilledTonalButton(
            onClick = { failed = false; attempt++ }, modifier = Modifier.align(Alignment.Center)
        ) { Text("重试图片") }
    }
}

/** 换了海报图时连内容标识一起换，免得取到视频自己的缩略图缓存。只用来显示，播放仍用原来的文件。 */
internal fun FileStat.withPoster(index: PeopleIndex?): FileStat =
    index?.posters?.get(id)?.let { copy(thumbnailLink = imageThumbnailUrlOf(it, large = true), hash = it) } ?: this

internal fun List<Watched>.progressOf(fileId: String): Float? = firstOrNull { it.fileId == fileId }?.let { if (it.finished) 1f else it.progress }

/** 一排可以左右滑的筛选。 */
@Composable
internal fun ChipRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    if (LocalAppearance.current.iosUnified) {
        val colors = MaterialTheme.colorScheme
        Row(Modifier.clip(RoundedCornerShape(18.dp))
            .background(if (selected) colors.onSurface else colors.surfaceContainer)
            .semantics { this.selected = selected }.clickable(role = Role.Button, onClick = onClick).heightIn(min = 44.dp).padding(horizontal = 13.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(label, maxLines = 1, style = MaterialTheme.typography.labelLarge,
                color = if (selected) colors.surfaceContainer else colors.onSurface)
        }
        return
    }
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, maxLines = 1) },
        leadingIcon = if (selected) {
            { Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) }
        } else {
            null
        },
    )
}

/** 几选一的排序，点开是菜单。 */
@Composable
internal fun <T> SortChip(options: List<Triple<T, String, ImageVector>>, current: T, onChoose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        if (LocalAppearance.current.iosUnified) {
            val label = options.first { it.first == current }.second
            IconButton(onClick = { open = true }) { Icon(IosLines.transfer, "排序，$label") }
        } else FilterChip(
            selected = false,
            onClick = { open = true },
            label = { Text(options.first { it.first == current }.second, maxLines = 1) },
            trailingIcon = { Icon(Icons.Outlined.ArrowDropDown, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) },
        )
        OverflowMenu(
            expanded = open,
            onDismiss = { open = false },
            actions = options.map { (value, label, icon) ->
                SheetAction(icon, label, { onChoose(value) }, group = ActionGroup.Default, checked = value == current)
            },
        )
    }
}

/** 手上有旧的能看时，没读到新的就只在上面写一行。 */
@Composable
internal fun ProblemLine(problem: LoadProblem, label: String = problem.label, onRetry: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRetry) { Text(tr("重试", "Retry", "再試行", "다시 시도", "重試")) }
    }
}

@Composable
internal fun ProblemPage(problem: LoadProblem, padding: PaddingValues, onRetry: () -> Unit) {
    PikoEmptyState(
        title = problem.text,
        description = tr("代码 ${problem.code}", "Code ${problem.code}", "コード ${problem.code}", "코드 ${problem.code}", "代碼 ${problem.code}"),
        actionText = tr("重试", "Retry", "再試行", "다시 시도", "重試"),
        onActionClick = onRetry,
        modifier = Modifier.padding(padding).fillMaxSize(),
    )
}

@Composable
internal fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SectionTitle(text: String) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(text, style = MaterialTheme.typography.titleMedium)
    }
}
