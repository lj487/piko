package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.viewer.faces.FaceKit
import dev.piko.shared.viewer.imports.ImportProblem
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Instant

/** 打开应用要先验证的那把锁，由 iOS 入口实现。 */
interface ViewerLock {
    val enabled: Boolean

    /** 关掉之前先验证一次；手机没设密码时打不开。结果是改完以后开着没有。 */
    fun change(enabled: Boolean, done: (Boolean) -> Unit)
    val supportsAccessOptions: Boolean get() = false
    val delaySeconds: Int get() = 15
    fun changeDelay(seconds: Int, done: (Int) -> Unit) { done(delaySeconds) }
    fun lockNow() {}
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
    private val repository: () -> PikoDriveRepository,
    val lock: ViewerLock? = null,
    /** 查资料用的网络；没有就不做新视频、海报这些。 */
    web: ViewerWeb? = null,
    private val tools: PictureTools? = null,
    secrets: ViewerSecrets? = null,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val moveAway: suspend (List<String>) -> Result<Unit> = { repository().trash(it) },
    faces: FaceKit? = null,
    files: ViewerFiles? = null,
    /** 跑插件脚本的引擎；没有就只认设置文件。 */
    scripts: dev.piko.shared.viewer.plugins.ScriptEngine? = null,
    /** 发通知；没有就不给开关。 */
    val notices: ViewerNotices? = null,
    /** 入口能不能后台保活。 */
    val canKeepAlive: Boolean = false,
    /** Restore cached people before opening the task book and viewer workers. */
    private val preloadPeople: Boolean = false,
    private val iosUnified: Boolean = false,
    unifiedOnly: Boolean = iosUnified,
) {
    /** 现在连着 Wi‑Fi。 */
    val onWifi: Boolean get() = tools?.onWifi == true

    private val opening = Mutex()
    val tasks = ViewerTasks(kept, scope, now) { client()?.account }
    val libraryQuery = kotlinx.coroutines.flow.MutableStateFlow("")
    private val scan = LibraryScan(kept, now).also { it.tasks = tasks }
    val libraryScan = scan.flow
    val problems = ViewerProblems(now)
    val history = WatchHistory(kept, scope, now)
    val settings = ViewerSettings(kept, scope, unifiedOnly = unifiedOnly)
    val people = PeopleStore(
        cache = cache,
        now = now,
        load = { known -> loadPeople(signedIn(), repository(), known, preferFormal = false) },
        videos = { loadVideos(signedIn(), it) },
        files = { loadVideosById(signedIn(), it) },
        onProblem = { problems.note(it.code) },
    )

    /** 电脑不在时手机自己做的事。 */
    val work: ViewerWork? = web?.let { ViewerWork(cache, kept, scope, client, repository, people, now, it, tools, secrets, faces, { settings.flow.value.faces }, files, scripts = scripts, iosPortraits = iosUnified, onMoved = ::movedAway, onProblem = { problem -> problems.note(problem.code) }, tell = { title, body -> if (settings.flow.value.notify) notices?.say(title, body) }) }

    /** 在这台手机上移走、索引还没更新的视频。 */
    val gone = GoneVideos(kept, now)

    /** 手动改的人物，等电脑读。 */
    val edits = PeopleEdits(kept, now) { edit ->
        signedIn().sendEdit(ViewerMode.gate ?: throw ViewOnlyException(), edit, repository())
    }

    init {
        // 改网盘放开到哪一步，跟着这个账号的设置走
        scope.launch { settings.flow.collect { ViewerMode.gate?.writes = it.writes } }
        // Running clients can publish hourly even without a platform wake callback.
        // Auto publishing is opt-in until durable multi-writer replay is available.
        if (work != null) scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(60_000L)
                val owner = client()?.account ?: continue
                try {
                    open(owner)
                    if (client()?.account == owner) {
                        ViewerBusy.holding {
                            work?.syncCloudEdits(owner)
                            if (settings.flow.value.autoPeopleIndex) scanLibrary(manual = false)
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { failed(e) }
                delay(59 * 60_000L)
            }
        }
    }

    private fun signedIn(): PikPakClient = client() ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)

    suspend fun jasnaTasks(): JasnaTaskList {
        val active = signedIn()
        val result = try { loadJasnaTasks(active, repository()) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            tasks.remote(active.account, null)
            throw e
        }
        tasks.remote(active.account, result)
        check(client()?.account == active.account) { "Account changed" }
        return result
    }

    suspend fun controlJasna(snapshot: JasnaSnapshot, paused: Boolean): String {
        val active = signedIn()
        check(snapshot.account == active.account) { "Account changed" }
        val nonce = kotlin.random.Random.nextInt(0x1000000).toString(16).padStart(6, '0')
        val name = jasnaControlName(snapshot, paused, now(), nonce)
        active.sendJasnaControl(ViewerMode.gate ?: throw ViewOnlyException(), snapshot, name) {
            check(client()?.account == active.account) { "Account changed" }
        }
        return name.substringAfter("c1-${snapshot.worker}-${snapshot.batch}-${snapshot.control!!.approval}-").dropLast(2)
    }

    suspend fun requestJasna(personId: String, requestId: String) {
        val active = signedIn()
        val person = people.state.value.index?.person(personId)
        require(person != null && !person.isDraft && person.folderId == null)
        active.sendJasnaRequest(ViewerMode.gate ?: throw ViewOnlyException(), personId, requestId) {
            check(client()?.account == active.account) { "Account changed" }
        }
    }

    /** 换了账号，或应用刚打开。 */
    suspend fun open(account: String) = opening.withLock {
        if (scan.flow.value.account != account) libraryQuery.value = ""
        settings.open(account)
        edits.open(account)
        gone.open(account)
        if (preloadPeople) {
            if (client()?.account != account) return@withLock
            people.preload(account, edits.pending.value, hidden())
        }
        people.edited(edits.pending.value)
        people.dropped(hidden())
        history.open(account)
        scan.open(account)
        tasks.open(account)
        work?.let {
            it.tasks = tasks
            it.organization.tasks = tasks
            it.open(account)
            tasks.observe(account, it, people)
        }
    }

    fun scanLibraryNow() {
        scope.launch(Dispatchers.Default) { ViewerBusy.holding { scanLibrary(manual = true) } }
    }

    fun generatePeopleIndexNow() {
        scope.launch(Dispatchers.Default) { ViewerBusy.holding { scanLibrary(manual = true, generate = true) } }
    }

    fun uploadPeopleIndexNow(draftId: Long) {
        scope.launch(Dispatchers.Default) {
            ViewerBusy.holding {
                val owner = client()?.account ?: return@holding
                open(owner)
                if (client()?.account == owner) work?.publishPeopleIndex(owner, draftId)
            }
        }
    }

    fun reviewPeopleConflictNow(draftId: Long, conflictId: String, keepId: String?) {
        scope.launch(Dispatchers.Default) {
            val owner = client()?.account ?: return@launch
            work?.reviewPeopleConflict(owner, draftId, conflictId, keepId)
        }
    }

    fun discardPeopleIndexNow(draftId: Long) {
        scope.launch(Dispatchers.Default) {
            val owner = client()?.account ?: return@launch
            work?.discardPeopleIndex(owner, draftId)
        }
    }

    private suspend fun scanLibrary(manual: Boolean, generate: Boolean = false) {
        val drive = client() ?: return
        val work = work ?: return
        val owner = drive.account
        open(owner)
        if (client()?.account != owner) return
        val buildIndex = generate || settings.flow.value.autoPeopleIndex
        scan.run(owner, if (settings.flow.value.autoPeopleIndex) 1 else settings.flow.value.libraryScanHours, manual, writeIndex = buildIndex) {
            val driveRepository = repository()
            val previous = people.indexFor(owner)
            people.open(owner, force = true) { known ->
                if (driveRepository.currentAccount != owner) error("Scan account changed")
                val loaded = loadPeople(drive, driveRepository, known, preferFormal = false)
                if (driveRepository.currentAccount != owner) error("Scan account changed")
                loaded
            }
            settings.reconcileFavourites(owner, previous, people.indexFor(owner))
            val problem = people.state.value.problem
            when {
                problem == LoadProblem.NEWER_INDEX -> LibraryScanPhase.WAITING_INDEX
                !buildIndex && (problem == LoadProblem.NO_INDEX || problem == LoadProblem.BAD_INDEX) -> LibraryScanPhase.WAITING_INDEX
                problem != null && problem != LoadProblem.NO_INDEX && problem != LoadProblem.BAD_INDEX -> LibraryScanPhase.FAILED
                else -> work.scanCompleteTree(owner, buildIndex, forceIndex = generate) { stage, count -> scan.report(owner, stage, count) }
            }
        }
    }

    /** 索引有几 MB，读它、摆它都不占界面那条线。 */
    suspend fun refreshPeople(force: Boolean = false) = withContext(Dispatchers.Default) {
        val account = client()?.account ?: return@withContext
        open(account)
        val previous = people.indexFor(account)
        people.open(account, force)
        settings.reconcileFavourites(account, previous, people.indexFor(account))
        val state = people.state.value
        state.index?.edits?.let { edits.settle(it) }
        state.plain?.takeIf { !it.fromFolders && state.checkedAt > 0 }?.let { gone.settle(it) }
        people.edited(edits.pending.value)
        people.dropped(hidden())
        people.loadCovers()
        background(force)
    }

    private var busy: Job? = null
    private var workedAt = 0L

    /** 人物先显示出来，这些在后面慢慢做；上一轮没做完就不再开一轮，没隔够久也不开：切来切去不该一直忙。 */
    private fun background(force: Boolean) {
        val work = work ?: return
        if (busy?.isActive == true) return
        if (!force && now() - workedAt < WORK_GAP) return
        workedAt = now()
        busy = scope.launch(Dispatchers.Default) {
            ViewerBusy.holding {
                if (force) {
                    try { client()?.account?.let { work.syncCloudEdits(it, force = true) } }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { failed(e) }
                }
                work.refresh()
                people.loadCovers()
                work.imports.tick()
                work.pictures.make()
                work.faces.recognise()
                people.loadCovers()
            }
        }
    }

    private var resumedAt = 0L

    /** 回到应用：隔一分钟以上就重新对一下目录，PikPak 那边新加的马上进人物和最近添加（用户 2026-12-03）。 */
    suspend fun resumed() {
        val work = work ?: return
        if (now() - resumedAt < RESUME_GAP) return
        resumedAt = now()
        refreshPeople()
        // 后台那一轮会对目录的，就不再对一遍
        if (busy?.isActive != true) withContext(Dispatchers.Default) { ViewerBusy.holding { work.refresh() } }
    }

    /** 系统在后台叫醒：看导入的进度，下好的整理进库，新视频归到人物下。应用没开着也会叫。 */
    suspend fun wake() = ViewerBusy.holding {
        val account = client()?.account ?: return@holding false
        open(account)
        people.open(account)
        val work = work ?: return@holding false
        work.imports.tick()
        try { work.syncCloudEdits(account) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { failed(e) }
        if (settings.flow.value.autoPeopleIndex || settings.flow.value.libraryScanHours > 0) scanLibrary(manual = false) else work.refresh()
        true
    }

    /** 充电、连着 Wi-Fi 时系统给的长一点的后台时间：海报、大头照、认脸。 */
    suspend fun idle() = ViewerBusy.holding {
        val account = client()?.account ?: return@holding false
        open(account)
        people.open(account)
        val work = work ?: return@holding false
        try { work.syncCloudEdits(account) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { failed(e) }
        if (settings.flow.value.autoPeopleIndex || settings.flow.value.libraryScanHours > 0) scanLibrary(manual = false) else work.refresh()
        work.pictures.make()
        work.faces.recognise()
        people.loadCovers()
        // 一周查一遍整个片库，冷的提前唤醒；没查完的下次接着
        if (!iosUnified) work.warm.periodic { onWifi }
        true
    }

    /** 用这一张当大头照；不随界面结束。[done] 的参数是没换成的原因，换成了是 null。 */
    fun useHead(person: String, shot: HeadShot, done: (String?) -> Unit) {
        val work = work ?: return
        val owner = client()?.account ?: return
        scope.launch {
            tasks.record(owner, Operation.PORTRAIT, TaskLine("保存手动选择的头像", StepState.ACTIVE), fresh = true)
            val problem = try {
                // 选定的这张脸也当这个人的样脸：电脑不开时手机认新视频、挑头像都用它
                shot.vector?.let { vector -> people.state.value.index?.person(person)?.name?.let { name -> work.faces.remember(person, name, vector) } }
                work.pictures.useHead(person, shot.bytes)
                people.loadCovers()
                null
            } catch (e: CancellationException) {
                tasks.record(owner, Operation.PORTRAIT, TaskLine("选择已中断", StepState.CANCEL), finishPrevious = true)
                throw e
            } catch (e: ViewOnlyException) {
                e.errorDescription ?: ViewerMode.REFUSED
            } catch (e: Exception) {
                failed(e).label
            }
            tasks.record(owner, Operation.PORTRAIT, if (problem != null) TaskLine("保存失败", StepState.FAILED, reason = problem)
                else TaskLine("已保留手动头像", StepState.DONE), finishPrevious = true)
            done(problem)
        }
    }

    /** 移到“_待删除”的结果。[problem] 是没移完的原因。 */
    class Removal(val moved: Int, val left: Int, val problem: String?)

    /**
     * 把这些视频（连它们自己的字幕）移到“_待删除”，移走的马上不列。一批一批移，中间出错就停，已经移走的算数。
     * 不随界面结束。
     */
    fun removeVideos(ids: List<String>, done: (Removal) -> Unit) {
        scope.launch(Dispatchers.Default) { done(ViewerBusy.holding { remove(ids) }) }
    }

    internal suspend fun remove(ids: List<String>): Removal {
        val wanted = ids.distinct()
        var moved = 0
        var problem: String? = null
        // 移要等网盘几秒到一分多钟：先不列，没移成的再列回来
        leaving.update { it + wanted }
        people.dropped(hidden())
        try {
            for (batch in wanted.chunked(REMOVE_BATCH)) {
                val failure = moveAway(batch).exceptionOrNull()
                if (failure is CancellationException) throw failure
                if (failure != null) {
                    problem = (failure as? ViewOnlyException)?.errorDescription ?: (failure as? ImportProblem)?.message ?: failed(failure).label
                    break
                }
                moved += batch.size
                gone.add(batch)
            }
        } finally {
            withContext(NonCancellable) {
                leaving.update { it - wanted.toSet() }
                people.dropped(hidden())
            }
        }
        people.loadCovers()
        return Removal(moved, wanted.size - moved, problem)
    }

    private val leaving = MutableStateFlow<Set<String>>(emptySet())

    private fun hidden(): Set<String> = gone.flow.value.keys + leaving.value

    /** 查重移走的：和删除一样，索引更新以前先不列。 */
    private suspend fun movedAway(ids: List<String>) {
        gone.add(ids)
        people.dropped(hidden())
    }

    /** 改一条：发给电脑，手机上马上照着显示。发不出去抛出来，什么也没改。 */
    suspend fun edit(kind: EditKind, person: String = "", into: String = "", name: String = "", video: String = "", undo: String = "") {
        val time = now()
        val index = people.state.value.index
        edits.add(
            PeopleEdit(
                newEditId(time), time / 1000, kind,
                person = person, into = into, name = name, video = video, undo = undo,
                from = index?.person(person)?.name.orEmpty(),
                to = name.ifEmpty { index?.person(into)?.name.orEmpty() },
                source = peopleIndexSource(),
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
        appendLine("索引写着的视频 ${index?.files?.size ?: 0}；刚移走 ${gone.flow.value.size}")
        appendLine("有海报 ${index?.posters?.size ?: 0}；最近添加 ${index?.recent?.size ?: 0}；有字幕 ${index?.subtitled?.size ?: "不明"}")
        appendLine("手动改动 ${index?.edits?.let { "${it.size} 条，没对上 ${it.count { e -> e.state == DoneEdit.State.FAILED }}" } ?: "电脑还不会读"}；等电脑读 ${edits.pending.value.size}")
        work?.let { w ->
            appendLine("导入 ${w.imports.flow.value.groupingBy { it.state.name }.eachCount()}；海报大头照 ${w.pictures.state.value}；TPDB ${if (w.tpdb.ready) "填了" else "没填"}")
            appendLine("认脸 ${w.faces.state.value}")
        }
        appendLine("收藏 ${settings.flow.value.favourites.size}；观看记录 ${history.flow.value.size}；接着看 ${history.flow.value.count { it.resumable }}")
        appendLine("开屏锁 ${if (lock == null) "没有" else if (lock.enabled) "开" else "关"}；连续播放 ${if (settings.flow.value.playNext) "开" else "关"}；改网盘 ${settings.flow.value.writes.name}")
        appendLine()
        val seen = problems.flow.value
        appendLine("这次打开以后出过的问题 ${seen.size} 个（新的在前）")
        seen.forEach { (at, code) -> appendLine("  ${time(at)} $code") }
    }

    private companion object {
        const val WORK_GAP = 10 * 60_000L
        const val RESUME_GAP = 60_000L
        const val REMOVE_BATCH = 50
    }

    private fun time(millis: Long): String = Instant.fromEpochMilliseconds(millis).toString().substringBefore('.')
}
