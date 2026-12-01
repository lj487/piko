package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoDriveRepository
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Instant

/** 打开应用要先验证的那把锁，由 iOS 入口实现。 */
interface ViewerLock {
    val enabled: Boolean

    /** 关掉之前先验证一次；手机没设密码时打不开。结果是改完以后开着没有。 */
    fun change(enabled: Boolean, done: (Boolean) -> Unit)
}

/** 出过的问题，只记时间和代码；不记片名、人名、账号和地址。 */
class ViewerProblems(private val now: () -> Long) {
    private val entries = MutableStateFlow<List<Pair<Long, String>>>(emptyList())
    val flow: StateFlow<List<Pair<Long, String>>> = entries.asStateFlow()

    fun note(code: String) {
        val entry = now() to code
        entries.update { (listOf(entry) + it).take(MAX) }
    }

    private companion object {
        const val MAX = 50
    }
}

/** 看片版自己的数据，应用启动时建一次。都只在这台手机上。 */
class ViewerData(
    /** 丢了能重新取回的放缓存目录。 */
    cache: PikoCacheStore,
    /** 丢了就没了的放应用私有目录。 */
    kept: PikoCacheStore,
    private val scope: CoroutineScope,
    private val client: () -> PikPakClient?,
    repository: () -> PikoDriveRepository,
    val lock: ViewerLock? = null,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val opening = Mutex()
    val problems = ViewerProblems(now)
    val history = WatchHistory(kept, scope, now)
    val settings = ViewerSettings(kept, scope)
    val people = PeopleStore(
        cache = cache,
        now = now,
        load = { known -> loadPeople(signedIn(), repository(), known) },
        videos = { loadVideos(signedIn(), it) },
        files = { loadVideosById(signedIn(), it) },
        onProblem = { problems.note(it.code) },
    )

    /** 手动改的人物，等电脑读。 */
    val edits = PeopleEdits(kept, now) { edit ->
        signedIn().sendEdit(ViewerMode.gate ?: throw ViewOnlyException(), edit)
    }

    private fun signedIn(): PikPakClient = client() ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)

    /** 换了账号，或应用刚打开。 */
    suspend fun open(account: String) = opening.withLock {
        settings.open(account)
        history.open(account)
        edits.open(account)
        people.edited(edits.pending.value)
    }

    suspend fun refreshPeople(force: Boolean = false) {
        val account = client()?.account ?: return
        open(account)
        people.open(account, force)
        people.state.value.index?.edits?.let { edits.settle(it) }
        people.edited(edits.pending.value)
        people.loadCovers()
    }

    /** 改一条：发给电脑，手机上马上照着显示。发不出去抛出来，什么也没改。 */
    suspend fun edit(kind: EditKind, person: String = "", into: String = "", name: String = "", video: String = "", undo: String = "") {
        val time = now()
        val index = people.state.value.index
        edits.add(
            PeopleEdit(
                newEditId(time), time / 1000, kind, person, into, name, video, undo,
                from = index?.person(person)?.name.orEmpty(),
                to = name.ifEmpty { index?.person(into)?.name.orEmpty() },
            ),
        )
        people.edited(edits.pending.value)
        people.loadCovers()
    }

    /** 同上，不随界面结束。[done] 的参数是没改成的原因，改成了是 null。 */
    fun change(
        kind: EditKind,
        person: String = "",
        into: String = "",
        name: String = "",
        video: String = "",
        undo: String = "",
        done: (String?) -> Unit,
    ) {
        scope.launch {
            val problem = try {
                edit(kind, person, into, name, video, undo)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: ViewOnlyException) {
                e.errorDescription ?: ViewerMode.REFUSED
            } catch (e: Exception) {
                failed(e).label
            }
            done(problem)
        }
    }

    suspend fun videosById(ids: List<String>): List<FileStat> = loadVideosById(signedIn(), ids)

    fun failed(error: Throwable): LoadProblem = problemOf(error).also { problems.note(it.code) }

    /** 诊断：版本、数目、出过的问题。里面没有片名、人名、账号和地址。 */
    fun report(version: String, device: String): String = buildString {
        val state = people.state.value
        val index = state.index
        appendLine("Piko 看片版 $version")
        appendLine(device)
        appendLine("导出时间 ${time(now())}")
        appendLine()
        appendLine("人物 ${index?.people?.size ?: 0}；来自${if (index == null) "无" else if (index.fromFolders) "文件夹" else "索引"}")
        PersonKind.entries.forEach { kind ->
            appendLine("  ${kind.name}: ${index?.people?.count { kind in it.kinds } ?: 0}")
        }
        appendLine("索引写于 ${index?.updatedText?.filter { it.isDigit() || it in "-: T" }.orEmpty().ifBlank { "不明" }}")
        appendLine("上次核对 ${if (state.checkedAt > 0) time(state.checkedAt) else "还没有"}；现在的问题 ${state.problem?.code ?: "无"}")
        appendLine("有海报 ${index?.posters?.size ?: 0}；最近添加 ${index?.recent?.size ?: 0}；有字幕 ${index?.subtitled?.size ?: "不明"}")
        appendLine("手动改动 ${index?.edits?.let { "${it.size} 条，没对上 ${it.count { e -> e.state == DoneEdit.State.FAILED }}" } ?: "电脑还不会读"}；等电脑读 ${edits.pending.value.size}")
        appendLine("收藏 ${settings.flow.value.favourites.size}；观看记录 ${history.flow.value.size}；接着看 ${history.flow.value.count { it.resumable }}")
        appendLine("开屏锁 ${if (lock == null) "没有" else if (lock.enabled) "开" else "关"}；连续播放 ${if (settings.flow.value.playNext) "开" else "关"}")
        appendLine()
        val seen = problems.flow.value
        appendLine("这次打开以后出过的问题 ${seen.size} 个（新的在前）")
        seen.forEach { (at, code) -> appendLine("  ${time(at)} $code") }
    }

    private fun time(millis: Long): String = Instant.fromEpochMilliseconds(millis).toString().substringBefore('.')
}
