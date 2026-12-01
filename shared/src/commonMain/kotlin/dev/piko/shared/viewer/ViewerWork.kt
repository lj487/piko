package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.faces.FACES_FOLDER
import dev.piko.shared.viewer.faces.FaceBook
import dev.piko.shared.viewer.faces.FaceFiles
import dev.piko.shared.viewer.faces.FaceKit
import dev.piko.shared.viewer.faces.FaceReader
import dev.piko.shared.viewer.faces.peopleIn
import dev.piko.shared.viewer.faces.pixels
import dev.piko.shared.viewer.imports.CloudItem
import dev.piko.shared.viewer.imports.CodeInfo
import dev.piko.shared.viewer.imports.ExistingItem
import dev.piko.shared.viewer.imports.ImportCloud
import dev.piko.shared.viewer.imports.ImportJobs
import dev.piko.shared.viewer.imports.ImportProblem
import dev.piko.shared.viewer.imports.ImportRules
import dev.piko.shared.viewer.imports.JAV_ROOT
import dev.piko.shared.viewer.imports.PikPakImportCloud
import dev.piko.shared.viewer.imports.RuleData
import dev.piko.shared.viewer.imports.stemOf
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.getFile
import io.github.nihildigit.pikpak.imageThumbnailUrlOf
import io.github.nihildigit.pikpak.listFiles
import io.github.nihildigit.pikpak.videoThumbnailUrlOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** 手机上放 TPDB 密钥的地方，由入口用钥匙串实现。 */
interface ViewerSecrets {
    fun read(name: String): String?
    fun write(name: String, value: String)
}

/** 让人从手机的“文件”里挑几个，给的是拷贝的路径，由入口实现。 */
interface ViewerFiles {
    /** 没挑为空。 */
    suspend fun pick(): List<String>

    /** 拷贝用完了。 */
    fun drop(paths: List<String>)
}

/** 海报、大头照做到哪了。 */
data class PictureProgress(val waiting: Int = 0, val made: Int = 0, val failed: Int = 0, val running: Boolean = false, val why: String = "")

/** 认脸做到哪了。[model] 是模型下了几成（0 到 100），没下为 0，好了是 100；[known] 是认识几个人。 */
data class FaceProgress(
    val known: Int = 0,
    val model: Int = 0,
    val waiting: Int = 0,
    val checked: Int = 0,
    val found: Int = 0,
    val running: Boolean = false,
    /** 网盘里还没有样脸和模型。 */
    val missing: Boolean = false,
)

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

@Serializable
private data class SavedPerformer(val name: String, val gender: String = "", val image: String = "")

@Serializable
private data class SavedCast(val at: Long, val cast: List<SavedPerformer> = emptyList())

@Serializable
internal data class SavedFace(
    val at: Long,
    /** 认出的人物 id。 */
    val people: List<String> = emptyList(),
    /** 告诉过电脑了。 */
    val sent: Boolean = false,
    /** 没看成：取不到画面。 */
    val failed: Boolean = false,
)

@Serializable
private data class SavedPictures(
    /** 视频指纹 → 海报的指纹。 */
    val posters: Map<String, String> = emptyMap(),
    /** 人物 id → 大头照的指纹。 */
    val heads: Map<String, String> = emptyMap(),
    /** 人物 id → 自己挑的大头照的指纹，电脑写进索引以前先在手机上显示。 */
    val chosen: Map<String, String> = emptyMap(),
    /** 做不成的，到什么时候再试（秒）。 */
    val later: Map<String, Long> = emptyMap(),
    /** 2：1.2 起换了打开视频的办法，以前没做成的都再试。 */
    val version: Int = 1,
)

/**
 * 电脑不在时手机自己做的事：导入整理、新视频进人物、查重、海报和大头照。
 * 都只在应用开着时做。
 */
class ViewerWork(
    cache: PikoCacheStore,
    private val kept: PikoCacheStore,
    private val scope: CoroutineScope,
    private val client: () -> PikPakClient?,
    private val repository: () -> PikoDriveRepository,
    private val people: PeopleStore,
    private val now: () -> Long,
    private val web: ViewerWeb,
    private val tools: PictureTools?,
    private val secrets: ViewerSecrets?,
    private val faceKit: FaceKit? = null,
    private val wantsFaces: () -> Boolean = { true },
    private val files: ViewerFiles? = null,
    /** 查重移走了这些视频。 */
    private val onMoved: suspend (List<String>) -> Unit = {},
    private val onProblem: (LoadProblem) -> Unit,
) {
    private val cacheStore = cache
    private val turn = Mutex()
    private var account = ""
    val catalog = DriveCatalog.of(client, cache, RepositoryTree(repository), now)
    val avbase = Avbase(cache, web, now)
    val tpdb = Tpdb(web) { secrets?.read(TPDB_KEY) }
    val imports = ImportJobs(kept, now, cloud = { importCloud() }, rules = { rules() }, onPlaced = { refresh(atOnce = true) }, similar = { similar(it) })
    val canMakePictures: Boolean get() = tools != null
    val canKeepKey: Boolean get() = secrets != null
    val canRecognise: Boolean get() = faceKit != null && tools != null
    val canPickModels: Boolean get() = canRecognise && files != null

    private val pictureState = MutableStateFlow(PictureProgress())
    val pictures: StateFlow<PictureProgress> = pictureState.asStateFlow()
    private val duplicateState = MutableStateFlow(DuplicateProgress())
    val duplicates: StateFlow<DuplicateProgress> = duplicateState.asStateFlow()
    private val alikeState = MutableStateFlow(AlikeProgress())
    val alike: StateFlow<AlikeProgress> = alikeState.asStateFlow()
    private var alikeFile = ""
    private var printFile = ""
    private var printTable: PrintTable? = null
    private var printAt = 0L

    private val faceState = MutableStateFlow(FaceProgress())
    val faces: StateFlow<FaceProgress> = faceState.asStateFlow()
    private var savedFaces: Map<String, SavedFace> = emptyMap()
    private var faceFiles: FaceFiles? = null
    private var faceBook: FaceBook? = null
    private var faceBookName = ""
    private var facesAt = 0L

    private var ruleFile = ""
    private var ruleData: RuleData? = null
    private var ruleAt = 0L
    private var casts: MutableMap<String, SavedCast>? = null
    private var saved = SavedPictures()
    private var fresh: List<FreshVideo> = emptyList()

    /** 片名 → 番号。正则算一遍不便宜，算过的记着；规则换了重来。只认番号文件夹里的。 */
    private val infoOf = HashMap<String, CodeInfo?>()
    private var infoFor: RuleData? = null
    private val codeLock = Mutex()

    private suspend fun infoIn(view: CatalogView, rules: ImportRules): Map<String, CodeInfo?> = codeLock.withLock {
        if (infoFor !== rules.data) {
            infoOf.clear()
            infoFor = rules.data
        }
        view.videos.filter { it.second.startsWith("$JAV_ROOT/") }.associate { (row, _) ->
            if (row.name !in infoOf) infoOf[row.name] = rules.javName(stemOf(row.name))
            row.name to infoOf[row.name]
        }
    }

    private var ruleBook: ImportRules? = null

    /** 规则表编一次正则不便宜，表没换就接着用。 */
    private fun bookOf(table: RuleData): ImportRules = ruleBook?.takeIf { it.data === table } ?: ImportRules(table).also { ruleBook = it }

    fun setTpdbKey(value: String) {
        secrets?.write(TPDB_KEY, value.trim())
    }

    private fun gate() = ViewerMode.gate ?: throw ViewOnlyException()
    private fun importCloud(): ImportCloud? = client()?.let { PikPakImportCloud(it, gate()) }
    private fun drive(): PikPakClient = client() ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)

    suspend fun open(account: String) {
        imports.open(account)
        turn.withLock {
            if (account == this.account) return@withLock
            this.account = account
            saved = kept.read(picturesKey())?.let { runCatching { JSON.decodeFromString(SavedPictures.serializer(), it) }.getOrNull() } ?: SavedPictures(version = SAVED_VERSION)
            savedFaces = kept.read(facesKey())?.let { runCatching { JSON.decodeFromString(FACE_TABLE, it) }.getOrNull() }.orEmpty()
            if (saved.version < SAVED_VERSION) {
                saved = saved.copy(later = emptyMap(), version = SAVED_VERSION)
                savedFaces = savedFaces.filterValues { !it.failed }
                savePictures()
                saveFaces()
            }
            fresh = emptyList()
            faceState.value = FaceProgress()
            faceFiles = null
            faceBook = null
            faceBookName = ""
            facesAt = 0
            duplicateState.value = DuplicateProgress()
            alikeState.value = AlikeProgress(done = kept.read(alikeKey())?.let { runCatching { JSON.decodeFromString(KEYS, it) }.getOrNull() }.orEmpty().toSet())
            alikeFile = ""
            printFile = ""
            printTable = null
            printAt = 0
            pictureState.value = PictureProgress()
        }
    }

    /** 网盘里最新的一份规则；还没有为 null。十分钟内不再去看。 */
    suspend fun rules(): RuleData? {
        ruleData?.takeIf { now() - ruleAt < RULES_FRESH }?.let { return it }
        val file = newest("规则", 2_000_000) ?: return null
        if (file.name != ruleFile || ruleData == null) {
            ruleData = RuleData.parse(repository().readBytes(file.id).getOrThrow().decodeToString())
            ruleFile = file.name
        }
        ruleAt = now()
        return ruleData
    }

    /** `/_片库` 里最新的一份 `<kind>-<时间>.json`。 */
    private suspend fun newest(kind: String, most: Long): FileStat? {
        val drive = drive()
        val library = drive.listFiles("").singleOrNull { it.isFolder && !it.trashed && it.name == LIBRARY_FOLDER } ?: return null
        val name = Regex("$kind-[0-9]{8}-[0-9]{6}\\.json")
        return drive.listFiles(library.id).filter { !it.isFolder && !it.trashed && name.matches(it.name) && it.sizeBytes in 1..most }.maxByOrNull { it.name }
    }

    // ---- 新视频进人物 ----

    /** 看有没有新来的视频，先用已经知道的显示，再去查不知道的。出错只记一笔：没有它人物照样能看。 */
    suspend fun refresh(atOnce: Boolean = false) {
        val owner = client()?.account ?: return
        try {
            val index = people.state.value.plain?.takeIf { !it.fromFolders } ?: return
            // 刚放好文件的要马上看到，不用刚列过的目录
            val view = if (atOnce) catalog.view(owner, fresh = 0) else catalog.view(owner)
            val table = rules()
            val rules = table?.let(::bookOf)
            show(index, view, rules)
            if (rules == null) return
            var learned = false
            for (code in unknownCodes(fresh, rules).filter { avbase.known(it) == null }.take(LOOKUPS)) {
                val work = avbase.work(code) ?: break
                learned = learned || work.found
            }
            learned = askTpdb() || learned
            if (learned) show(index, view, rules)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onProblem(problemOf(e))
        }
    }

    private suspend fun show(index: PeopleIndex, view: CatalogView, rules: ImportRules?) {
        val codes = mutableMapOf<String, List<String>>()
        if (rules != null) {
            for (code in infoIn(view, rules).values.mapNotNull { it?.code }) {
                if (code !in codes) avbase.known(code)?.takeIf { it.found }?.let { work -> codes[code] = work.actors.map { rules.data.names[it] ?: it } }
            }
        }
        val known = loadCasts()
        fresh = freshVideos(index, view, rules, { codes[it] }, { row -> known[row.hash]?.cast?.map { it.name }?.ifEmpty { null } })
        val posters = saved.posters
        val heads = saved.heads
        val chosen = saved.chosen.filter { (id, hash) -> index.person(id)?.avatarHash != hash }
        if (chosen.size != saved.chosen.size) {
            saved = saved.copy(chosen = chosen)
            savePictures()
        }
        val byHash = view.videos.filter { it.first.hash in posters }.associate { it.first.id to posters.getValue(it.first.hash) }
        val found = fresh
        val seen = savedFaces
        val recognised = view.videos.mapNotNull { (row, _) -> seen[row.hash]?.people?.takeIf { it.isNotEmpty() }?.let { row to it } }
        people.grow { plain -> plain.growing(found).recognised(recognised).decorated(byHash, heads, chosen) }
    }

    private suspend fun loadCasts(): MutableMap<String, SavedCast> = casts
        ?: (cacheStore.read(CASTS)?.let { runCatching { JSON.decodeFromString(CAST_TABLE, it) }.getOrNull() }.orEmpty().toMutableMap()).also { casts = it }

    /** 新来的欧美片去 TPDB 查。返回查到了没有。 */
    private suspend fun askTpdb(): Boolean {
        if (!tpdb.ready) return false
        val known = loadCasts()
        val todo = fresh.filter { it.kind == PersonKind.WESTERN && it.row.hash.isNotEmpty() && (known[it.row.hash]?.let { c -> c.cast.isEmpty() && now() - c.at > TPDB_RETRY } ?: true) }.take(LOOKUPS)
        val prints = mutableMapOf<String, String>()
        for (video in todo) fingerprint(video.row)?.let { prints[video.row.hash] = it }
        if (prints.isEmpty()) return false
        val found = tpdb.byHash(prints.values.toList())
        prints.forEach { (hash, print) -> known[hash] = SavedCast(now(), found[print].orEmpty().map { SavedPerformer(it.name, it.gender, it.image) }) }
        cacheStore.write(CASTS, JSON.encodeToString(CAST_TABLE, known))
        return found.isNotEmpty()
    }

    private suspend fun fingerprint(row: CatalogRow): String? {
        if (row.size <= 2L * Tpdb.CHUNK) return null
        val url = drive().getFile(row.id).downloadUrl ?: return null
        val head = web.part(url, 0, Tpdb.CHUNK)
        val tail = web.part(url, row.size - Tpdb.CHUNK, Tpdb.CHUNK)
        return if (head.size == Tpdb.CHUNK && tail.size == Tpdb.CHUNK) Tpdb.oshash(row.size, head, tail).ifEmpty { null } else null
    }

    // ---- 查重 ----

    /** [again] 时先去网盘核对一遍，不用刚列过的目录。 */
    fun findDuplicates(again: Boolean = false) {
        if (duplicateState.value.busy) return
        duplicateState.update { DuplicateProgress(report = it.report.takeIf { again }, busy = true, left = it.left) }
        scope.launch(Dispatchers.Default) {
            try {
                val owner = client()?.account ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
                val rules = bookOf(rules() ?: throw ImportProblem("网盘里还没有整理规则，要先更新电脑上的程序"))
                val view = if (again) catalog.view(owner, fresh = 0) else catalog.view(owner)
                val infos = infoIn(view, rules)
                val report = findDuplicates(view, rules) { infos[it] }
                duplicateState.update { it.copy(report = report, busy = false, problem = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                duplicateState.update { it.copy(busy = false, problem = reason(e)) }
            }
        }
    }

    /** 移动攒成一批一起做，界面不等。 */
    private val moves = MoveQueue(scope, { importCloud() }, ::reason, onMoved)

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
        duplicateState.update { it.copy(report = DuplicateReport(report.same, report.unclear - group), problem = null) }
        if (gone.isEmpty() || gone.size >= group.copies.size) return
        duplicateState.update { it.copy(left = it.left + gone.size) }
        moves.add(listOf(jobOf(gone, group.copies.filter { it !in gone }) { left -> DuplicateReport(left.same, left.unclear + group) }))
    }

    /** 移走 [gone]；没移成用 [back] 列回来。 */
    private fun jobOf(gone: List<Copy>, stay: List<Copy>, back: (DuplicateReport) -> DuplicateReport) = MoveJob(gone.size, { gone to stay }) { moved, problem ->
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
                val file = newest("查重", 8_000_000)
                if (file == null) {
                    alikeState.update { it.copy(busy = false, report = null, missing = true) }
                    return@launch
                }
                val report = alikeState.value.report?.takeIf { file.name == alikeFile }
                    ?: AlikeReport.parse(repository().readBytes(file.id).getOrThrow().decodeToString()) ?: throw ImportProblem("电脑写的查重结果读不懂，要更新手机上的版本")
                alikeFile = file.name
                alikeState.update { it.copy(busy = false, report = report, missing = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                alikeState.update { it.copy(busy = false, problem = reason(e)) }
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

    /** 这一组要移的、要留的，照现在的目录。对不上的不算。 */
    private suspend fun copiesOf(group: AlikeGroup, leave: List<AlikeFile>): Pair<List<Copy>, List<Copy>> {
        val owner = client()?.account ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        val view = catalog.view(owner)
        val copies = copiesIn(view)
        fun copyOf(file: AlikeFile): Copy? = view.rows[file.id]
            ?.takeIf { it.name == file.name && it.size == file.size && it.hash.uppercase() == file.hash && view.pathOf(it.parent) == file.folder }?.let { copies.of(it, file.folder) }
        return leave.mapNotNull(::copyOf) to group.files.filter { it !in leave }.mapNotNull(::copyOf)
    }

    private var copiesKept: Pair<CatalogView, Copies>? = null

    private fun copiesIn(view: CatalogView): Copies = copiesKept?.takeIf { it.first === view }?.second ?: Copies(view).also { copiesKept = view to it }

    /** 这一组不是重复：告诉电脑，以后不列。电脑上的程序还不会读时只在这台手机上不列。 */
    fun apart(group: AlikeGroup) {
        if (!begin(group)) return
        inTurn {
            val problem = try {
                if (people.state.value.plain?.can(EditKind.APART) == true) {
                    val drive = drive()
                    for ((one, two) in group.pairs()) drive.sendEdit(gate(), PeopleEdit(newEditId(now()), now() / 1000, EditKind.APART, video = one, other = two))
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reason(e)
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
        if (done && account.isNotEmpty()) kept.write(alikeKey(), JSON.encodeToString(KEYS, alikeState.value.done.toList().takeLast(KEPT_KEYS)))
    }

    /** 这个视频的几张画面，拿来并排看；取不到为空。 */
    suspend fun framesOf(group: AlikeGroup, file: AlikeFile): List<ByteArray> = withContext(Dispatchers.Default) {
        val tools = tools ?: return@withContext emptyList()
        tools.opened(file.id, { drive().getFile(file.id).downloadUrl }) { url ->
            group.momentsOf(file).mapNotNull { moment -> tools.frame(url, moment)?.using { it.jpeg(PixelBox(0, 0, it.width, it.height), FRAME_WIDTH) } }
        }.orEmpty()
    }

    /** 新下的视频和库里的哪些像。没有电脑写的指纹表、没有时长或截图、连不上都当没有：导入照常。 */
    private suspend fun similar(item: CloudItem): List<ExistingItem> = try {
        val owner = client()?.account
        val mark = item.hash.uppercase()
        val table = if (owner == null || mark.length != 40) null else prints()
        if (owner == null || table == null) {
            emptyList()
        } else {
            val view = catalog.view(owner)
            val identical = view.videos.filter { (row, _) -> row.id != item.id && row.size == item.size && row.hash.uppercase() == mark }
            val ids = if (item.duration > 0) table.like(item.duration, printOf(mark)).toSet() else emptySet()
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
        val picture = tools?.open(web.picture(videoThumbnailUrlOf(mark, large = true))) ?: return ""
        try {
            return picture.rgb()?.let { Prints.of(picture.width, picture.height, it) }.orEmpty()
        } finally {
            picture.close()
        }
    }

    /** 电脑写的指纹表；十分钟内不再去看。 */
    private suspend fun prints(): PrintTable? {
        printTable?.takeIf { now() - printAt < RULES_FRESH }?.let { return it }
        val file = newest("指纹", 4_000_000) ?: return null
        if (file.name != printFile || printTable == null) {
            printTable = PrintTable.parse(repository().readBytes(file.id).getOrThrow().decodeToString())
            printFile = file.name
        }
        printAt = now()
        return printTable
    }

    private fun alikeKey() = "alike-${accountKey(account)}.json"

    // ---- 认脸 ----

    /** 现在就做，不等充电。 */
    fun facesNow() {
        scope.launch { recogniseFaces(asked = true) }
    }

    /** 电脑没认过的新视频：连 Wi-Fi、在充电、手机不烫时看几个。认出来的先在手机上显示，再告诉电脑。 */
    suspend fun recogniseFaces(asked: Boolean = false, most: Int = 5) {
        val kit = faceKit ?: return
        val tools = tools ?: return
        if (!wantsFaces() || faceState.value.running) return
        fun go() = wantsFaces() && tools.onWifi && (asked || tools.resting)
        faceState.update { it.copy(running = true) }
        try {
            val owner = client()?.account ?: return
            val files = faceFiles(asked) ?: return
            val book = faceBook ?: return
            val index = people.state.value.plain?.takeIf { !it.fromFolders } ?: return
            val todo = strangers(index, catalog.view(owner), book)
            faceState.update { it.copy(known = book.people.size, waiting = todo.size, checked = savedFaces.size, found = savedFaces.count { s -> s.value.people.isNotEmpty() }, missing = false) }
            if (kit.has(files)) faceState.update { it.copy(model = 100) } else if (go()) if (!fetch(kit, files, ::go)) return
            if (todo.isEmpty() || !kit.has(files) || !go()) return
            var reader: FaceReader? = null
            var learned = false
            for (row in todo.take(most)) {
                if (!go()) break
                val read = reader ?: kit.open(files).also { reader = it }
                val found = tools.opened(row.id, { drive().getFile(row.id).downloadUrl }) { url -> tools.peopleIn(url, read, book, ::go) }
                if (found == null && !go()) break
                learned = learned || !found.isNullOrEmpty()
                savedFaces = savedFaces + (row.hash to SavedFace(now(), found.orEmpty().map { it.id }, failed = found == null))
                saveFaces()
                faceState.update { it.copy(waiting = it.waiting - 1, checked = savedFaces.size, found = savedFaces.count { s -> s.value.people.isNotEmpty() }) }
            }
            if (learned) {
                tellFaces(index, catalog.view(owner))
                refresh()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onProblem(problemOf(e))
        } finally {
            faceState.update { it.copy(running = false) }
        }
    }

    /** 从手机的“文件”里挑模型来装：和网盘里的是同一份，大小和指纹都要对得上。返回说给人听的话；没挑为 null。 */
    suspend fun installModels(onBusy: (Boolean) -> Unit = {}): String? {
        val kit = faceKit ?: return null
        val picked = files?.pick().orEmpty()
        if (picked.isEmpty()) return null
        onBusy(true)
        return try {
            withContext(Dispatchers.Default) {
                val wanted = faceFiles(asked = true) ?: return@withContext "电脑还没把样脸放到网盘，装了也用不上"
                val done = picked.mapNotNull { kit.install(it, wanted) }.distinctBy { it.id }
                val left = wanted.models.filter { !kit.has(it) }
                if (left.isEmpty()) {
                    kit.tidy(wanted)
                    faceState.update { it.copy(model = 100) }
                }
                when {
                    left.isEmpty() -> "装好了"
                    done.isEmpty() -> "不是要的文件：要 ${left.joinToString("、") { it.name }}，内容也要一样"
                    else -> "装了 ${done.joinToString("、") { it.name }}，还差 ${left.joinToString("、") { it.name }}"
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reason(e)
        } finally {
            files?.drop(picked)
            onBusy(false)
        }
    }

    private suspend fun fetch(kit: FaceKit, files: FaceFiles, go: () -> Boolean): Boolean {
        val total = files.models.sumOf { it.sizeBytes }
        var before = 0L
        for (file in files.models) {
            val done = kit.download(file, { drive().getFile(file.id).downloadUrl }, go) { got -> faceState.update { it.copy(model = ((before + got) * 99 / total).toInt()) } }
            if (!done) return false
            before += file.sizeBytes
        }
        kit.tidy(files)
        faceState.update { it.copy(model = 100) }
        return true
    }

    /** 网盘里的样脸和模型；一天看一次有没有新的。 */
    private suspend fun faceFiles(asked: Boolean): FaceFiles? {
        faceFiles?.takeIf { faceBook != null && now() - facesAt < if (asked) RULES_FRESH else FACES_FRESH }?.let { return it }
        val drive = drive()
        val library = drive.listFiles("").singleOrNull { it.isFolder && !it.trashed && it.name == LIBRARY_FOLDER }
        val folder = library?.let { drive.listFiles(it.id).singleOrNull { f -> f.isFolder && !f.trashed && f.name == FACES_FOLDER } }
        val files = folder?.let { FaceFiles.of(drive.listFiles(it.id)) }
        if (files == null) {
            faceState.update { it.copy(missing = true) }
            return null
        }
        if (files.book.name != faceBookName || faceBook == null) {
            faceBook = FaceBook.parse(repository().readBytes(files.book.id).getOrThrow().decodeToString())
            faceBookName = files.book.name
        }
        faceFiles = files
        facesAt = now()
        return files.takeIf { faceBook != null }
    }

    /** 电脑没认过、也不知道是谁的视频，新的在前。看过的不再看，没看成的过几天再试。 */
    private fun strangers(index: PeopleIndex, view: CatalogView, book: FaceBook): List<CatalogRow> {
        val known = fresh.filter { it.people.isNotEmpty() }.mapTo(HashSet()) { it.row.id }
        return view.videos.filter { (row, path) ->
            row.hash.length == 40 && row.created.take(10) >= book.since && row.id !in known && index.withVideo(row.id) == null && personOfFolder(path) == null &&
                savedFaces[row.hash].let { it == null || (it.failed && now() - it.at > FACE_RETRY) }
        }.map { it.first }.distinctBy { it.hash }.sortedByDescending { it.created }
    }

    /** 认出来的告诉电脑，电脑写进索引以后别的设备也看得到。电脑上的程序还不会读就先只在手机上显示。 */
    private suspend fun tellFaces(index: PeopleIndex, view: CatalogView) {
        if (!index.can(EditKind.FACE)) return
        val drive = drive()
        for ((row, _) in view.videos.distinctBy { it.first.hash }) {
            val mine = savedFaces[row.hash]?.takeIf { !it.sent && it.people.isNotEmpty() } ?: continue
            for (person in mine.people) drive.sendEdit(gate(), PeopleEdit(newEditId(now()), now() / 1000, EditKind.FACE, person = person, video = row.id))
            savedFaces = savedFaces + (row.hash to mine.copy(sent = true))
            saveFaces()
        }
    }

    private suspend fun saveFaces() {
        if (account.isEmpty()) return
        kept.write(facesKey(), JSON.encodeToString(FACE_TABLE, savedFaces))
    }

    private fun facesKey() = "faces-${accountKey(account)}.json"

    // ---- 海报和大头照 ----

    private class PictureTask(val key: String, val make: suspend () -> ByteArray?)

    /** 现在就做，不等充电。 */
    fun makePicturesNow() {
        scope.launch { makePictures(asked = true) }
    }

    /** 连着 Wi-Fi、在充电、手机不烫时做几张。[most] 是这次最多几张；[asked] 是人点的，不等充电。 */
    suspend fun makePictures(most: Int = 20, asked: Boolean = false) {
        val tools = tools ?: return
        if (pictureState.value.running) return
        if (!asked && !(tools.onWifi && tools.resting)) return
        try {
            val todo = wanted(tools)
            pictureState.update { it.copy(waiting = todo.size) }
            if (!tools.onWifi || todo.isEmpty()) return
            pictureState.update { it.copy(running = true) }
            var done = 0
            for (task in todo.take(most)) {
                if (!tools.onWifi || !(asked || tools.resting)) break
                // 没做成的原因：取不到画面，还是传不上去。日志里也记，没有片名
                var why = ""
                try {
                    val bytes = task.make()
                    if (bytes != null && bytes.size in HEAD_BYTES) upload(task.key, bytes) else why = if (bytes == null) "取不到画面" else "图的大小不对"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ViewOnlyException) {
                    PikoLog.w(TAG, "Picture refused: ${e.errorDescription}")
                    pictureState.update { it.copy(why = e.errorDescription.orEmpty()) }
                    throw e
                } catch (e: Exception) {
                    onProblem(problemOf(e))
                    why = problemOf(e).label
                    PikoLog.w(TAG, "Picture not made: ${e::class.simpleName}")
                }
                val ok = why.isEmpty()
                if (!ok) saved = saved.copy(later = saved.later + (task.key to now() / 1000 + PICTURE_RETRY))
                savePictures()
                done++
                pictureState.update { it.copy(waiting = todo.size - done, made = it.made + if (ok) 1 else 0, failed = it.failed + if (ok) 0 else 1, why = why.ifEmpty { it.why }) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onProblem(problemOf(e))
        } finally {
            pictureState.update { it.copy(running = false) }
        }
        if (pictureState.value.made > 0) refresh()
    }

    /** 还没有海报的新视频、还没有大头照的新人物。做不成的过几天再试。 */
    private suspend fun wanted(tools: PictureTools): List<PictureTask> {
        val owner = client()?.account ?: return emptyList()
        val index = people.state.value.plain?.takeIf { !it.fromFolders } ?: return emptyList()
        val table = rules() ?: return emptyList()
        val rules = bookOf(table)
        val time = now() / 1000
        fun due(key: String) = (saved.later[key] ?: 0) < time
        val view = catalog.view(owner)
        val from = dayBefore(index.updated) ?: return emptyList()
        val posters = view.videos
            .filter { (row, _) -> row.hash.length == 40 && row.id !in index.posters && row.hash !in saved.posters && due(row.hash) && row.created.take(10) >= from && !isTall(row.width, row.height) }
            .distinctBy { it.first.hash }.sortedByDescending { it.first.created }
            .map { (row, path) -> PictureTask(row.hash) { posterFor(tools, rules, row, path) } }
        val named = fresh.flatMap { video -> video.people.map { it to video } }.groupBy({ it.first }, { it.second })
        val heads = named.keys.filter { name -> index.person(personIdOf(name)) == null && personIdOf(name) !in saved.heads && due(personIdOf(name)) }
            .map { name -> PictureTask(personIdOf(name)) { headFor(tools, rules, name, named.getValue(name)) } }
        return heads + posters
    }

    private suspend fun posterFor(tools: PictureTools, rules: ImportRules, row: CatalogRow, path: String): ByteArray? {
        val code = if (path.startsWith("/日本番号/")) rules.javName(stemOf(row.name))?.code else null
        val cover = code?.let { avbase.work(it) }?.cover.orEmpty()
        if (cover.isNotEmpty()) {
            val picture = tools.open(web.picture(cover)) ?: return null
            try {
                return picture.front()
            } finally {
                picture.close()
            }
        }
        return tools.opened(row.id, { drive().getFile(row.id).downloadUrl }) { url -> tools.posterOf(url) }
    }

    /**
     * 先用自己片子里的：番号是本人单独主演的封面上最大的脸，欧美是自己片子里和 TPDB 照片最像的脸（要有认脸的模型）。
     * 都没有才用照片本身；也没有就不做，不猜。
     */
    private suspend fun headFor(tools: PictureTools, rules: ImportRules, name: String, videos: List<FreshVideo>): ByteArray? {
        val cover = videos.filter { it.kind == PersonKind.CODE && it.people == listOf(name) }
            .mapNotNull { rules.javName(stemOf(it.row.name))?.code }.firstNotNullOfOrNull { code -> avbase.known(code)?.takeIf { it.actors.size == 1 }?.cover?.ifEmpty { null } }
        cover?.let { url -> tools.open(web.picture(url))?.using { it.head(rightHalf = true) } }?.let { return it }
        val image = loadCasts().values.flatMap { it.cast }.firstOrNull { it.name == name && it.image.isNotEmpty() }?.image ?: return null
        return tools.open(web.picture(image))?.using { photo -> headLike(tools, photo, videos) ?: photo.head() }
    }

    /** 片子里和 [photo] 最像的一张脸。没有模型、不够像、分不出是谁都为 null。 */
    private suspend fun headLike(tools: PictureTools, photo: Picture, videos: List<FreshVideo>): ByteArray? {
        val kit = faceKit ?: return null
        val files = faceFiles(asked = false)?.takeIf { kit.has(it) } ?: return null
        val reader = kit.open(files)
        val wanted = photo.pixels()?.let { reader.read(it) }?.firstOrNull()?.vector ?: return null
        val seen = mutableListOf<LikeFace>()
        for (video in videos.take(HEAD_VIDEOS)) {
            tools.opened(video.row.id, { drive().getFile(video.row.id).downloadUrl }) { url ->
                for (moment in headMoments(0)) {
                    tools.frame(url, moment)?.using { picture ->
                        picture.pixels()?.let { reader.read(it) }.orEmpty().forEach { read -> picture.likeFace(wanted, read.vector, read.face.left, read.face.right)?.let { seen += it } }
                    }
                }
            }
        }
        return bestLike(seen)?.bytes
    }

    /** 挑给人看的大头照：从这个人自己的海报、截图和片子里找脸，找到一张给一张。每次 [round] 看别的片子、别的地方。 */
    suspend fun headShots(person: Person, round: Int, onFound: suspend (HeadShot) -> Unit) = withContext(Dispatchers.Default) {
        val tools = tools ?: return@withContext
        val index = people.state.value.index ?: return@withContext
        val ids = index.ownFirst(person)
        var problem: Exception? = null
        var found = 0
        suspend fun look(open: suspend () -> Picture?) {
            try {
                val shots = open()?.using { it.headShots() }.orEmpty()
                found += shots.size
                shots.forEach { onFound(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e
            }
        }
        // 海报、截图按指纹取，不占网盘流量，先看
        for (id in turnOf(ids, round, SHOT_POSTERS)) {
            val link = index.posters[id]?.let { imageThumbnailUrlOf(it, large = true) } ?: index.files[id]?.hash?.takeIf { it.isNotBlank() }?.let { videoThumbnailUrlOf(it, large = true) } ?: continue
            look { tools.open(web.picture(link)) }
        }
        for (id in turnOf(ids, round, SHOT_VIDEOS)) {
            try {
                tools.opened(id, { drive().getFile(id).downloadUrl }) { url -> for (moment in headMoments(round)) look { tools.frame(url, moment) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e
            }
        }
        if (found == 0) problem?.let { throw it }
    }

    /** 用 [bytes] 当 [person] 的大头照：传上去、告诉电脑，手机上马上换。 */
    suspend fun useHead(person: String, bytes: ByteArray) = withContext(Dispatchers.Default) {
        require(bytes.size in HEAD_BYTES)
        val hash = gcidOf(bytes)
        put(HEADS_FOLDER, "$person-${hash.take(8).lowercase()}.jpg", bytes, hash)
        saved = saved.copy(chosen = saved.chosen + (person to hash))
        savePictures()
        drive().sendEdit(gate(), PeopleEdit(newEditId(now()), now() / 1000, EditKind.LOOK, person = person, video = hash))
        refresh()
    }

    /** 传到 `/_片库/封面`，再告诉电脑一声。 */
    private suspend fun upload(key: String, bytes: ByteArray) {
        val hash = gcidOf(bytes)
        put(if (key.startsWith("p")) HEADS_FOLDER else key.take(2), "$key.jpg", bytes, hash)
        saved = if (key.startsWith("p")) saved.copy(heads = saved.heads + (key to hash)) else saved.copy(posters = saved.posters + (key to hash))
        savePictures()
        drive().sendEdit(gate(), PeopleEdit(newEditId(now()), now() / 1000, EditKind.PICTURE, person = key, video = hash))
    }

    /** 传到 `/_片库/封面/<[folder]>`；已经有一样的就不传。 */
    private suspend fun put(folder: String, file: String, bytes: ByteArray, hash: String) {
        val drive = drive()
        val gate = gate()
        val library = drive.listFiles("").singleOrNull { it.isFolder && !it.trashed && it.name == LIBRARY_FOLDER } ?: throw ViewOnlyException("网盘里要有且只有一个“$LIBRARY_FOLDER”文件夹")
        val covers = drive.listFiles(library.id).singleOrNull { it.isFolder && !it.trashed && it.name == COVERS_FOLDER } ?: throw ViewOnlyException("网盘里要有“$LIBRARY_FOLDER/$COVERS_FOLDER”文件夹")
        val there = drive.listFiles(covers.id).firstOrNull { it.isFolder && !it.trashed && it.name == folder }?.id
            ?: PikPakImportCloud(drive, gate).mkdir(covers.id, folder)
        if (drive.listFiles(there).none { !it.trashed && it.name == file && it.hash.uppercase() == hash }) {
            gate.permittingUpload(there, file, bytes.size.toLong(), hash) { repository().uploadBytes(there, file, bytes).getOrThrow() }
        }
    }

    private suspend fun savePictures() {
        if (account.isEmpty()) return
        val keep = saved.copy(later = saved.later.filterValues { it > now() / 1000 })
        saved = keep
        kept.write(picturesKey(), JSON.encodeToString(SavedPictures.serializer(), keep))
    }

    private fun picturesKey() = "pictures-${accountKey(account)}.json"

    private fun reason(e: Exception): String = (e as? ImportProblem)?.message ?: (e as? ViewOnlyException)?.errorDescription ?: problemOf(e).label

    companion object {
        private const val TPDB_KEY = "tpdb"
        private const val CASTS = "tpdb-casts.json"
        private const val LOOKUPS = 10
        private const val RULES_FRESH = 10 * 60_000L
        private const val TPDB_RETRY = 30L * 24 * 3600 * 1000
        private const val PICTURE_RETRY = 5L * 24 * 3600
        private val JSON = Json { ignoreUnknownKeys = true }
        private val CAST_TABLE = MapSerializer(String.serializer(), SavedCast.serializer())
        private val FACE_TABLE = MapSerializer(String.serializer(), SavedFace.serializer())
        private const val FACES_FRESH = 24L * 3600 * 1000
        private const val FACE_RETRY = 5L * 24 * 3600 * 1000
        private const val FRAME_WIDTH = 480
        private const val KEPT_KEYS = 1000
        private const val SAVED_VERSION = 2
        private const val TAG = "ViewerWork"
        private const val HEAD_VIDEOS = 3
        private const val SHOT_POSTERS = 8
        private const val SHOT_VIDEOS = 3
        private val KEYS = ListSerializer(String.serializer())
    }
}

const val COVERS_FOLDER = "封面"
const val HEADS_FOLDER = "头像"

/** PikPak 的文件指纹，大写。 */
internal suspend fun gcidOf(bytes: ByteArray): String =
    io.github.nihildigit.pikpak.PikPakHash.fromSource(kotlinx.io.Buffer().apply { write(bytes) }, bytes.size.toLong()).uppercase()

/** 手机认出来的：加到那些人下面。索引里已经有主的不动，不认识的人不加。 */
internal fun PeopleIndex.recognised(found: List<Pair<CatalogRow, List<String>>>): PeopleIndex {
    val more = mutableMapOf<String, MutableList<CatalogRow>>()
    for ((row, ids) in found) if (withVideo(row.id) == null) ids.filter { person(it) != null }.forEach { more.getOrPut(it) { mutableListOf() } += row }
    if (more.isEmpty() || fromFolders) return this
    val shown = people.map { person ->
        val videos = more[person.id]?.sortedByDescending { it.created } ?: return@map person
        // 第一个是封面，电脑挑过的不换
        person.changed(videoIds = (person.videoIds.take(1) + videos.map { it.id } + person.videoIds.drop(1)).distinct(), latest = maxOf(person.latest, videos.first().created))
    }
    return changed(people = shown, files = files + more.values.flatten().filter { it.id !in files }.associate { it.id to IndexedVideo(it.name, it.size, it.created, it.hash) })
}

/** 换上手机刚做好、电脑还没写进索引的海报和大头照。索引里已经有的不换；自己挑的（[chosen]）总是换。 */
internal fun PeopleIndex.decorated(made: Map<String, String>, heads: Map<String, String>, chosen: Map<String, String> = emptyMap()): PeopleIndex {
    if (made.isEmpty() && heads.isEmpty() && chosen.isEmpty()) return this
    val shown = people.map { person ->
        val head = chosen[person.id] ?: heads[person.id].takeIf { person.avatarHash.isBlank() }
        if (head == null) person else person.changed(avatarHash = head)
    }
    return changed(people = shown, posters = made + posters)
}
