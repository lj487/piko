package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.CloudItem
import dev.piko.shared.viewer.imports.ExistingItem
import dev.piko.shared.viewer.imports.ImportProblem
import io.github.nihildigit.pikpak.videoThumbnailUrlOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/** 电脑比出来的重复做到哪了。 */
data class AlikeProgress(
    val report: AlikeReport? = null,
    val busy: Boolean = false,
    val moved: Int = 0,
    val problem: String? = null,
    /** 网盘里还没有电脑写的结果。 */
    val missing: Boolean = false,
    /** 处理过的组，电脑更新结果以前不再列。 */
    val done: Set<String> = emptySet(),
    /** 排着队在移、在告诉电脑的组：先不列，没做成再列回来。 */
    val working: Set<String> = emptySet(),
) {
    val groups: List<AlikeGroup> by lazy { report?.groups.orEmpty().filter { it.key !in done && it.key !in working } }
}

/** 查重做到哪了。[busy] 是在找；[moved] 是移走了几个视频，[left] 是排着队还没移的。 */
data class DuplicateProgress(val report: DuplicateReport? = null, val busy: Boolean = false, val moved: Int = 0, val left: Int = 0, val problem: String? = null)

/** 查重：完全一样的、同一集的在手机上算，换过编码和名字的用电脑比好的结果；还有导入时看新下的和库里哪些像。 */
class DuplicateWork internal constructor(
    private val context: WorkContext,
    /** 移走了这些视频。 */
    onMoved: suspend (List<String>) -> Unit,
) {
    private val scope = context.scope
    private val catalog = context.catalog
    private val duplicateState = MutableStateFlow(DuplicateProgress())
    val duplicates: StateFlow<DuplicateProgress> = duplicateState.asStateFlow()
    private val alikeState = MutableStateFlow(AlikeProgress())
    val alike: StateFlow<AlikeProgress> = alikeState.asStateFlow()

    /** 能并排看画面。 */
    val canCompare: Boolean get() = context.tools != null
    private val alikeFile = context.shelf.Latest("查重", 8_000_000) { AlikeReport.parse(it) }
    private val printFile = context.shelf.Latest("指纹", 4_000_000) { PrintTable.parse(it) }

    /** 处理过的组。 */
    private val settled = KeptState(context.kept, ListSerializer(String.serializer()), emptyList(), "alike")
    private val organized = KeptState(context.kept, ListSerializer(ListSerializer(String.serializer())), emptyList(), "organized-duplicates")
    private val organizedTurn = Mutex()
    private var organizedOwner = ""

    private fun signedIn(): String = context.owner ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)

    internal suspend fun open(account: String) {
        settled.open(account)
        organizedTurn.withLock {
            organized.open(account)
            organizedOwner = account
        }
        duplicateState.value = DuplicateProgress()
        alikeState.value = AlikeProgress(done = settled.value.toSet())
        alikeFile.forget()
        printFile.forget()
    }

    /** [again] 时先去网盘核对一遍，不用刚列过的目录。 */
    fun findDuplicates(again: Boolean = false) {
        if (duplicateState.value.busy) return
        duplicateState.update { DuplicateProgress(report = it.report.takeIf { again }, busy = true, left = it.left) }
        scope.launch(Dispatchers.Default) {
            try {
                val owner = signedIn()
                val rules = context.bookOf(context.rules() ?: organizationRules)
                val view = if (again) catalog.view(owner, fresh = 0) else catalog.view(owner)
                val infos = context.infoIn(view, rules)
                val report = withOrganized(view, findDuplicates(view, rules) { infos[it] })
                if (context.owner == owner) duplicateState.update { it.copy(report = report, busy = false, problem = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                duplicateState.update { it.copy(busy = false, problem = context.reason(e)) }
            }
        }
    }

    internal suspend fun stageGroups(owner: String, groups: List<List<String>>) = organizedTurn.withLock {
        if (context.owner != owner || organizedOwner != owner || groups.isEmpty()) return@withLock
        organized.change { saved ->
            val ids = groups.flatten().toSet()
            (saved.filterNot { group -> group.any { it in ids } } + groups).distinct()
        }
    }

    private fun withOrganized(view: CatalogView, ordinary: DuplicateReport): DuplicateReport {
        val copies = Copies(view)
        val knownDuplicates = ordinary.same.flatMapTo(HashSet()) { group ->
            (listOf(group.keep) + group.extra).map { it.row.id }
        }
        val queued = organized.value.mapNotNull { group ->
            val rows = group.mapNotNull rowLoop@{ id ->
                if (id in knownDuplicates) return@rowLoop null
                val row = view.rows[id]?.takeIf { it.isVideo } ?: return@rowLoop null
                val path = view.pathOf(row.parent)?.takeUnless(::isPendingPath) ?: return@rowLoop null
                copies.of(row, path)
            }
            if (rows.size < 2) null else SameCode("整理待确认", 0, rows, organizationGroupId = group.first())
        }
        val ids = queued.flatMapTo(HashSet()) { group -> group.copies.map { it.row.id } }
        return DuplicateReport(
            ordinary.same.filter { group -> group.keep.row.id !in ids && group.extra.none { it.row.id in ids } },
            queued + ordinary.unclear.filter { group -> group.copies.none { it.row.id in ids } },
        )
    }

    /** 移动攒成一批一起做，界面不等。 */
    private val moves = MoveQueue(scope, { context.importCloud() }, context::reason, pathOf = ::folderPath, onMoved = onMoved)

    /** 文件夹现在的路径；目录拿不到为 null。 */
    private suspend fun folderPath(id: String): String? = try {
        catalog.view(signedIn()).pathOf(id)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** 告诉电脑的，一条一条来。 */
    private val telling = Mutex()

    private fun inTurn(block: suspend () -> Unit) {
        scope.launch(Dispatchers.Default) { telling.withLock { block() } }
    }

    /** 把一样的多余几份移到 `/_待删除/重复`。每份移之前现看：还在原处、名字大小指纹没变，要留的那份也在。 */
    fun moveSame() {
        val report = duplicateState.value.report ?: return
        val todo = report.same
        if (todo.isEmpty()) return
        duplicateState.update { it.copy(report = DuplicateReport(emptyList(), report.unclear), left = it.left + todo.sumOf { group -> group.extra.size }, problem = null) }
        moves.add(todo.map { group -> jobOf(group.extra, listOf(group.keep)) { left -> DuplicateReport(left.same + SameFiles(group.keep, group.extra), left.unclear) } })
    }

    /** 同一集留哪些由人定：[gone] 移到 `/_待删除/重复`。 */
    fun settle(group: SameCode, gone: List<Copy>) {
        val report = duplicateState.value.report ?: return
        if (group !in report.unclear) return
        if (gone.size >= group.copies.size || gone.any { it !in group.copies }) return
        duplicateState.update { it.copy(report = DuplicateReport(report.same, report.unclear - group), problem = null) }
        if (gone.isEmpty()) {
            if (group.organizationGroupId != null) {
                val owner = context.owner
                val ids = group.copies.mapTo(HashSet()) { it.row.id }
                inTurn {
                    organizedTurn.withLock {
                        if (context.owner == owner && organizedOwner == owner) {
                            organized.change { it.filterNot { queued -> queued.count { id -> id in ids } >= 2 } }
                        }
                    }
                }
            }
            return
        }
        duplicateState.update { it.copy(left = it.left + gone.size) }
        moves.add(listOf(jobOf(gone, group.copies.filter { it !in gone }) { left -> DuplicateReport(left.same, left.unclear + group) }))
    }

    /** 移走 [gone]；没移成用 [back] 列回来。 */
    private fun jobOf(gone: List<Copy>, stay: List<Copy>, back: (DuplicateReport) -> DuplicateReport) = MoveJob(gone.size, { Prepared(gone, stay) }) { moved, problem ->
        duplicateState.update {
            it.copy(
                report = it.report?.let { left -> if (problem != null && moved.isEmpty()) back(left) else left },
                moved = it.moved + moved.size,
                left = (it.left - gone.size).coerceAtLeast(0),
                problem = problem ?: it.problem,
            )
        }
    }

    // ---- 电脑比出来的：换过编码、画质、名字的同一个视频 ----

    /** 取电脑写的结果。 */
    fun loadAlike() {
        if (alikeState.value.busy) return
        alikeState.update { it.copy(busy = true, problem = null) }
        scope.launch(Dispatchers.Default) {
            try {
                val report = alikeFile.get(anyway = true) { throw ImportProblem("电脑写的查重结果读不懂，要更新手机上的版本") }
                alikeState.update { it.copy(busy = false, report = report, missing = report == null) }
                // 之前已经移走的先列着，目录拿到了再去掉；拿不到就照电脑写的列
                val owner = context.owner
                if (report != null && owner != null) {
                    val present = try {
                        report.present(catalog.view(owner))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (present != null) alikeState.update { if (it.report === report) it.copy(report = present) else it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                alikeState.update { it.copy(busy = false, problem = context.reason(e)) }
            }
        }
    }

    /** 把 [gone] 移到 `/_待删除/重复`，别的留着。移之前现看，变了的不动。这一组马上不列。 */
    fun settle(group: AlikeGroup, gone: List<AlikeFile>) = settleAll(listOf(group to gone))

    /** 好几组一起。 */
    fun settleAll(choices: List<Pair<AlikeGroup, List<AlikeFile>>>) {
        val jobs = choices.mapNotNull { (group, gone) ->
            val leave = gone.filter { !it.locked && it in group.files }
            if (leave.isEmpty() || leave.size >= group.files.size || !begin(group)) return@mapNotNull null
            MoveJob(leave.size, { copiesOf(group, leave) }) { moved, problem ->
                finish(group, done = problem == null || moved.isNotEmpty(), moved.size, problem)
            }
        }
        moves.add(jobs)
    }

    /** 这一组要移的、要留的，照现在的目录。对不上的不算；要移的已经在 `/_待删除` 里或已经没了，是之前处理过的。 */
    private suspend fun copiesOf(group: AlikeGroup, leave: List<AlikeFile>): Prepared {
        val view = catalog.view(signedIn())
        val copies = copiesIn(view)
        fun copyOf(file: AlikeFile): Copy? = view.rows[file.id]
            ?.takeIf { it.name == file.name && it.size == file.size && it.hash.uppercase() == file.hash && view.pathOf(it.parent) == file.folder }?.let { copies.of(it, file.folder) }
        fun handled(file: AlikeFile): Boolean = view.rows[file.id]?.let { row -> view.pathOf(row.parent)?.let(::isPendingPath) ?: true } ?: true
        val gone = leave.associateWith(::copyOf)
        return Prepared(gone.values.filterNotNull(), group.files.filter { it !in leave }.mapNotNull(::copyOf), handled = gone.count { (file, copy) -> copy == null && handled(file) })
    }

    private var copiesKept: Pair<CatalogView, Copies>? = null

    private fun copiesIn(view: CatalogView): Copies = copiesKept?.takeIf { it.first === view }?.second ?: Copies(view).also { copiesKept = view to it }

    /** 这一组不是重复：告诉电脑，以后不列。电脑上的程序还不会读时只在这台手机上不列。 */
    fun apart(group: AlikeGroup) {
        if (!begin(group)) return
        inTurn {
            val problem = try {
                if (context.people.state.value.plain?.can(EditKind.APART) == true) {
                    for ((one, two) in group.pairs()) context.send(PeopleEdit(context.editId(), context.now() / 1000, EditKind.APART, video = one, other = two))
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                context.reason(e)
            }
            finish(group, done = problem == null, 0, problem)
        }
    }

    /** 排上队；已经在排的、处理过的不再排。 */
    private fun begin(group: AlikeGroup): Boolean {
        var fresh = false
        alikeState.update {
            fresh = group.key !in it.working && group.key !in it.done
            if (fresh) it.copy(working = it.working + group.key, problem = null) else it
        }
        return fresh
    }

    private suspend fun finish(group: AlikeGroup, done: Boolean, moved: Int, problem: String?) {
        alikeState.update { it.copy(working = it.working - group.key, moved = it.moved + moved, problem = problem ?: it.problem, done = if (done) it.done + group.key else it.done) }
        if (done) settled.change { (it - group.key + group.key).takeLast(KEPT_KEYS) }
    }

    /** 这个视频的几张画面，拿来并排看；取不到为空。 */
    suspend fun framesOf(group: AlikeGroup, file: AlikeFile): List<ByteArray> = withContext(Dispatchers.Default) {
        val tools = context.tools ?: return@withContext emptyList()
        tools.opened(file.id, { context.link(file.id) }) { url ->
            group.momentsOf(file).mapNotNull { moment -> tools.frame(url, moment)?.using { it.jpeg(PixelBox(0, 0, it.width, it.height), FRAME_WIDTH) } }
        }.orEmpty()
    }

    /** 新下的视频和库里的哪些像。没有电脑写的指纹表、没有时长或截图、连不上都当没有：导入照常。 */
    suspend fun similar(item: CloudItem): List<ExistingItem> = try {
        val owner = context.owner
        val mark = item.hash.uppercase()
        if (owner == null || mark.length != 40 || item.size <= 0) {
            emptyList()
        } else {
            val view = catalog.view(owner)
            val identical = view.videos.filter { (row, _) -> row.id != item.id && row.size == item.size && row.hash.uppercase() == mark }
            // 内容指纹完全相同不依赖电脑额外生成的截图索引。
            val table = try {
                printFile.get()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val ids = if (item.duration > 0 && table != null) table.like(item.duration, printOf(mark)).toSet() else emptySet()
            val close = view.videos.filter { (row, _) -> row.id in ids && row.id != item.id }
            (identical + close).distinctBy { it.first.id }.map { (row, path) ->
                ExistingItem(path, CloudItem(row.id, row.name, isFolder = false, size = row.size, hash = row.hash, duration = row.duration, width = row.width, height = row.height))
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private suspend fun printOf(mark: String): String {
        val picture = context.tools?.open(context.web.picture(videoThumbnailUrlOf(mark, large = true))) ?: return ""
        try {
            return picture.rgb()?.let { Prints.of(picture.width, picture.height, it) }.orEmpty()
        } finally {
            picture.close()
        }
    }

    private companion object {
        const val FRAME_WIDTH = 480
        const val KEPT_KEYS = 1000
    }
}
