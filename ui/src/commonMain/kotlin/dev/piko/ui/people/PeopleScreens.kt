package dev.piko.ui.people

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.PeopleIndex
import dev.piko.shared.viewer.Person
import dev.piko.shared.viewer.loadPeople
import dev.piko.shared.viewer.loadVideos
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.PikoServices
import dev.piko.ui.components.FullScreenLoading
import dev.piko.ui.components.PikoEmptyState
import dev.piko.ui.components.PikoScaffold
import dev.piko.ui.components.PikoTopBar
import dev.piko.ui.screens.drive.PosterCard
import dev.piko.ui.screens.drive.rememberFolderPoster
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.imageThumbnailUrlOf
import kotlinx.coroutines.CancellationException

/** 上次读到的索引，按账号记在内存里：从人物墙进到某个人、再退回来时不必重读。 */
private object PeopleStore {
    private var account: String? = null
    private var index: PeopleIndex? = null

    suspend fun load(services: PikoServices, fresh: Boolean): PeopleIndex {
        val client = services.clientManager.currentClient.value ?: error("Not logged in")
        index?.takeIf { !fresh && account == client.account }?.let { return it }
        return loadPeople(client, services.driveRepository).also {
            account = client.account
            index = it
        }
    }
}

private sealed interface Loaded<out T> {
    data object Waiting : Loaded<Nothing>
    data object Failed : Loaded<Nothing>
    class Ready<T>(val value: T) : Loaded<T>
}

/** 人物墙：每个人一张竖版海报，点进去看这个人的全部视频。 */
@Composable
fun PeopleScreen(onBack: () -> Unit, onOpenPerson: (Person) -> Unit) {
    val services = LocalPikoServices.current
    var attempt by remember { mutableIntStateOf(0) }
    var state by remember { mutableStateOf<Loaded<PeopleIndex>>(Loaded.Waiting) }
    var query by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(attempt) {
        state = attemptLoad("people") { PeopleStore.load(services, fresh = attempt > 0) }
    }
    PikoScaffold(topBar = { PikoTopBar(title = tr("人物", "People", "人物", "인물", "人物"), onBackClick = onBack) }) { padding ->
        Content(state, padding, onRetry = { state = Loaded.Waiting; attempt++ }) { index ->
            val shown = remember(index, query) {
                val text = query.trim()
                index.people.filter { text.isEmpty() || it.name.contains(text, ignoreCase = true) }
            }
            if (index.people.isEmpty()) {
                PikoEmptyState(
                    title = tr("还没有人物", "No people yet", "人物がありません", "인물이 없습니다", "還沒有人物"),
                    description = tr("网盘里没有人物索引，也没有“按人物”文件夹", "No people index or folder in the drive", "ドライブに人物索引がありません", "드라이브에 인물 색인이 없습니다", "網盤裡沒有人物索引，也沒有「按人物」資料夾"),
                    modifier = Modifier.padding(padding).fillMaxSize(),
                )
                return@Content
            }
            PosterGrid(padding) {
                item(key = "search", span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            label = { Text(tr("找人物", "Find a person", "人物を検索", "인물 찾기", "找人物")) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (index.fromFolders) {
                            Text(
                                tr("还没有人物索引，先按文件夹列出", "No index yet; showing folders", "索引がまだないため、フォルダーを表示", "색인이 없어 폴더로 표시", "還沒有人物索引，先按資料夾列出"),
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                    }
                }
                items(shown, key = { it.id }) { person ->
                    val card = remember(person) {
                        FileStat(
                            kind = FileKind.FOLDER,
                            id = person.folderId ?: person.id,
                            name = if (person.videoIds.isEmpty()) person.name else "${person.name}（${person.videoIds.size}）",
                            thumbnailLink = person.avatarHash.takeIf { it.isNotBlank() }?.let { imageThumbnailUrlOf(it, large = true) }.orEmpty(),
                        )
                    }
                    Poster(if (person.folderId != null) rememberFolderPoster(card) else card) { onOpenPerson(person) }
                }
            }
        }
    }
}

/** 一个人的全部视频，不管文件在哪个文件夹。 */
@Composable
fun PersonScreen(
    personId: String,
    personName: String,
    onBack: () -> Unit,
    onPlay: (file: FileStat, playlist: List<FileStat>) -> Unit,
) {
    val services = LocalPikoServices.current
    var attempt by remember(personId) { mutableIntStateOf(0) }
    var state by remember(personId) { mutableStateOf<Loaded<Pair<PeopleIndex, List<FileStat>>>>(Loaded.Waiting) }
    LaunchedEffect(personId, attempt) {
        state = attemptLoad("person") {
            val client = services.clientManager.currentClient.value ?: error("Not logged in")
            val index = PeopleStore.load(services, fresh = attempt > 0)
            val person = index.person(personId) ?: error("Person is gone")
            index to loadVideos(client, person)
        }
    }
    PikoScaffold(topBar = { PikoTopBar(title = personName, onBackClick = onBack) }) { padding ->
        Content(state, padding, onRetry = { state = Loaded.Waiting; attempt++ }) { (index, videos) ->
            if (videos.isEmpty()) {
                PikoEmptyState(
                    title = tr("没有视频", "No videos", "動画がありません", "동영상이 없습니다", "沒有影片"),
                    modifier = Modifier.padding(padding).fillMaxSize(),
                )
                return@Content
            }
            PosterGrid(padding) {
                items(videos, key = { it.id }) { file ->
                    // 换了海报图时连内容标识一起换，免得取到视频自己的缩略图缓存。只用来显示，播放仍是原文件
                    val shown = remember(file, index) {
                        index.posters[file.id]?.let { file.copy(thumbnailLink = imageThumbnailUrlOf(it, large = true), hash = it) } ?: file
                    }
                    Poster(shown) { onPlay(file, videos) }
                }
            }
        }
    }
}

private suspend fun <T> attemptLoad(what: String, block: suspend () -> T): Loaded<T> = try {
    Loaded.Ready(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    // 人名和文件名不写进日志
    PikoLog.w("People", "Failed to load $what: ${e::class.simpleName}")
    Loaded.Failed
}

@Composable
private fun <T> Content(
    state: Loaded<T>,
    padding: PaddingValues,
    onRetry: () -> Unit,
    content: @Composable (T) -> Unit,
) {
    when (state) {
        Loaded.Waiting -> FullScreenLoading(Modifier.padding(padding))
        Loaded.Failed -> PikoEmptyState(
            title = tr("没读到，请重试", "Could not load. Try again", "読み込めませんでした。もう一度お試しください", "불러오지 못했습니다. 다시 시도해 주세요", "沒讀到，請重試"),
            actionText = tr("重试", "Retry", "再試行", "다시 시도", "重試"),
            onActionClick = onRetry,
            modifier = Modifier.padding(padding).fillMaxSize(),
        )
        is Loaded.Ready -> content(state.value)
    }
}

@Composable
private fun PosterGrid(
    padding: PaddingValues,
    content: androidx.compose.foundation.lazy.grid.LazyGridScope.() -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(108.dp),
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.padding(padding).fillMaxSize(),
        content = content,
    )
}

@Composable
private fun Poster(file: FileStat, onClick: () -> Unit) {
    val preferences = LocalPikoServices.current.preferences
    val blurred by preferences.spoilerBlurFlow.collectAsStateWithLifecycle(initialValue = preferences.currentSnapshot.spoilerBlurEnabled)
    PosterCard(
        file = file,
        isSelectionMode = false,
        isSelected = false,
        isSpoilerBlurred = blurred,
        isHighlighted = false,
        onClick = onClick,
        onLongClick = null,
        onSelectToggle = {},
        onMoreClick = {},
        moreButton = false,
    )
}
