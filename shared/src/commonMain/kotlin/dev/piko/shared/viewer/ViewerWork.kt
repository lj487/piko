package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.viewer.faces.FaceKit
import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.imports.ImportJobs
import dev.piko.shared.viewer.imports.PickedLinks
import dev.piko.shared.viewer.imports.readPickedLinks
import dev.piko.shared.viewer.imports.JobState
import dev.piko.shared.viewer.imports.ImportRules
import dev.piko.shared.viewer.imports.RuleData
import io.github.nihildigit.pikpak.PikPakClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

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

@Serializable
private data class SavedPerformer(val name: String, val gender: String = "", val image: String = "")

@Serializable
private data class SavedCast(val at: Long, val cast: List<SavedPerformer> = emptyList())

/**
 * 电脑不在时手机自己做的事：导入整理、新视频进人物，还有分出去的查重（[DuplicateWork]）、认脸（[FaceWork]）、
 * 海报和大头照（[PictureWork]）。都只在应用开着时做。
 */
class ViewerWork(
    cache: PikoCacheStore,
    kept: PikoCacheStore,
    scope: CoroutineScope,
    client: () -> PikPakClient?,
    repository: () -> PikoDriveRepository,
    people: PeopleStore,
    now: () -> Long,
    private val web: ViewerWeb,
    tools: PictureTools?,
    private val secrets: ViewerSecrets?,
    faceKit: FaceKit? = null,
    wantsFaces: () -> Boolean = { true },
    files: ViewerFiles? = null,
    /** 查重移走了这些视频。 */
    onMoved: suspend (List<String>) -> Unit = {},
    onProblem: (LoadProblem) -> Unit,
    /** 做完了说一声：标题、内容。开不开由设置管。 */
    private val tell: (String, String) -> Unit = { _, _ -> },
) {
    private val cacheStore = cache
    private val turn = Mutex()
    private var account = ""
    val catalog = DriveCatalog.of(client, cache, RepositoryTree(repository), now)
    private val context = WorkContext(kept, scope, client, repository, people, now, web, tools, catalog, onProblem)
    val avbase = Avbase(cache, web, now)
    val tpdb = Tpdb(web) { secrets?.read(TPDB_KEY) }
    val copies = DuplicateWork(context) { moved ->
        onMoved(moved)
        tell("查重移好了", "移走了 ${moved.size} 个，在 /_待删除/重复")
    }
    val imports = ImportJobs(kept, now, cloud = { context.importCloud() }, rules = { rules() }, onPlaced = { refresh(atOnce = true) }, similar = { copies.similar(it) })
    val faces = FaceWork(context, faceKit, files, wantsFaces, { fresh }, { refresh() })

    /** 唤醒长期没看的视频（见 WarmWork.kt）。 */
    val warm = WarmWork(kept, now, { context.owner?.let { catalog.view(it).videos.map { row -> row.first.id } } }, PikPakWarmProbe(context::drive))
    val pictures = PictureWork(context, avbase, { fresh }, ::photoOf, faces::reader, faces::book) { refresh() }
    val canKeepKey: Boolean get() = secrets != null

    @Volatile
    private var fresh: List<FreshVideo> = emptyList()
    private val castLock = Mutex()
    private var casts: Map<String, SavedCast>? = null

    fun setTpdbKey(value: String) {
        secrets?.write(TPDB_KEY, value.trim())
    }

    suspend fun open(account: String) {
        imports.open(account)
        turn.withLock {
            if (account == this.account) return@withLock
            this.account = account
            fresh = emptyList()
            unsortedRows.value = emptyList()
            context.open()
            copies.open(account)
            val upgraded = pictures.open(account)
            faces.open(account, again = upgraded)
            warm.open(account)
            phoneIndex.open(account)
        }
    }

    /** 网盘里最新的一份整理规则；还没有为 null。 */
    suspend fun rules(): RuleData? = context.rules()

    init {
        // 导入整理好了、要人选、没做成：说一声
        var before: Map<String, JobState>? = null
        context.scope.launch {
            imports.flow.collect { now ->
                importNotices(before, now).forEach { (title, body) -> tell(title, body) }
                before = now.associate { it.id to it.state }
            }
        }
    }

    private val picker = files

    /** 有没有手机的“文件”选择器。 */
    val canPickFiles: Boolean get() = picker != null

    /** 从手机的“文件”里挑种子，或者放着磁力链接的文字文件，可以多选，读成磁力链接。没挑为 null。 */
    suspend fun pickLinks(): PickedLinks? {
        val picker = picker ?: return null
        val picked = picker.pick()
        if (picked.isEmpty()) return null
        return try {
            withContext(Dispatchers.Default) { readPickedLinks(picked) }.also {
                PikoLog.i("ViewerWork", "Picked ${picked.size} files: ${it.magnets.size} magnets, ${it.bad.size} unreadable")
            }
        } finally {
            picker.drop(picked)
        }
    }

    /** 不随界面结束：提交到一半、整理到一半，关了面板、换了页也接着做。 */
    fun detached(block: suspend () -> Unit) {
        context.scope.launch(Dispatchers.Default) {
            try {
                ViewerBusy.holding { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                context.note(e)
            }
        }
    }

    // ---- 新视频进人物 ----

    /** 看有没有新来的视频，先用已经知道的显示，再去查不知道的。出错只记一笔：没有它人物照样能看。 */
    suspend fun refresh(atOnce: Boolean = false) {
        val owner = context.owner ?: return
        try {
            val index = context.people.state.value.plain?.takeIf { !it.fromFolders } ?: return
            // 刚放好文件的要马上看到，不用刚列过的目录
            val view = if (atOnce) catalog.view(owner, fresh = 0) else catalog.view(owner)
            val rules = context.rules()?.let(context::bookOf)
            show(index, view, rules)
            if (rules == null) return
            var learned = false
            for (code in unknownCodes(fresh, rules).filter { avbase.known(it) == null }.take(LOOKUPS)) {
                val work = avbase.work(code) ?: break
                learned = learned || work.found
            }
            learned = askTpdb() || learned
            if (learned) show(index, view, rules)
            publish(index)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.note(e)
        }
    }

    /** 电脑长期不开时把手机整理好的写回网盘（见 PhoneIndex.kt）；不挡着别的，出错只记一笔。 */
    private val phoneIndex = PhoneIndexWriter(context)

    private fun publish(plain: PeopleIndex) {
        context.scope.launch(Dispatchers.Default) {
            try {
                val grown = context.people.grown() ?: return@launch
                ViewerBusy.holding { phoneIndex.maybe(plain, grown, context.people.baseText()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                context.note(e)
            }
        }
    }

    private val unsortedRows = MutableStateFlow<List<CatalogRow>>(emptyList())

    /** 最近添加里还没整理进片库的视频（见 RecentAdded.kt），每次对目录时更新。 */
    val unsorted: StateFlow<List<CatalogRow>> = unsortedRows.asStateFlow()

    private suspend fun show(index: PeopleIndex, view: CatalogView, rules: ImportRules?) {
        unsortedRows.value = view.unsorted(daysAgo(context.now(), UNSORTED_DAYS))
        val codes = mutableMapOf<String, List<String>>()
        if (rules != null) {
            for (code in context.infoIn(view, rules).values.mapNotNull { it?.code }) {
                if (code !in codes) avbase.known(code)?.takeIf { it.found }?.let { work -> codes[code] = work.actors.map { rules.data.names[it] ?: it } }
            }
        }
        val known = loadCasts()
        fresh = freshVideos(index, view, rules, { codes[it] }, { row -> known[row.hash]?.cast?.map { it.name }?.ifEmpty { null } })
        val dress = pictures.dressing(index, view)
        val found = fresh
        val recognised = view.videos.mapNotNull { (row, _) -> faces.recognised(row.hash).takeIf { it.isNotEmpty() }?.let { row to it } }
        context.people.grow { plain -> dress(plain.present(view).growing(found).recognised(recognised)) }
    }

    private suspend fun loadCasts(): Map<String, SavedCast> = castLock.withLock {
        casts ?: (cacheStore.read(CASTS)?.let { runCatching { JSON.decodeFromString(CAST_TABLE, it) }.getOrNull() }.orEmpty()).also { casts = it }
    }

    /** 新来的欧美片去 TPDB 查。返回查到了没有。 */
    private suspend fun askTpdb(): Boolean {
        if (!tpdb.ready) return false
        val known = loadCasts()
        val todo = fresh.filter { it.kind == PersonKind.WESTERN && it.row.hash.isNotEmpty() && (known[it.row.hash]?.let { c -> c.cast.isEmpty() && context.now() - c.at > TPDB_RETRY } ?: true) }.take(LOOKUPS)
        val prints = mutableMapOf<String, String>()
        for (video in todo) fingerprint(video.row)?.let { prints[video.row.hash] = it }
        if (prints.isEmpty()) return false
        val found = tpdb.byHash(prints.values.toList())
        castLock.withLock {
            val next = casts.orEmpty() + prints.map { (hash, print) -> hash to SavedCast(context.now(), found[print].orEmpty().map { SavedPerformer(it.name, it.gender, it.image) }) }
            casts = next
            cacheStore.write(CASTS, JSON.encodeToString(CAST_TABLE, next))
        }
        return found.isNotEmpty()
    }

    private suspend fun fingerprint(row: CatalogRow): String? {
        if (row.size <= 2L * Tpdb.CHUNK) return null
        val url = context.link(row.id) ?: return null
        val head = web.part(url, 0, Tpdb.CHUNK)
        val tail = web.part(url, row.size - Tpdb.CHUNK, Tpdb.CHUNK)
        return if (head.size == Tpdb.CHUNK && tail.size == Tpdb.CHUNK) Tpdb.oshash(row.size, head, tail).ifEmpty { null } else null
    }

    private suspend fun photoOf(name: String): String? = loadCasts().values.flatMap { it.cast }.firstOrNull { it.name == name && it.image.isNotEmpty() }?.image

    companion object {
        private const val TPDB_KEY = "tpdb"
        private const val CASTS = "tpdb-casts.json"
        private const val LOOKUPS = 10
        private const val TPDB_RETRY = 30L * 24 * 3600 * 1000
        private val JSON = Json { ignoreUnknownKeys = true }
        private val CAST_TABLE = MapSerializer(String.serializer(), SavedCast.serializer())
    }
}
