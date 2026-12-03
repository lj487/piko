package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.viewer.faces.FaceKit
import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.imports.ImportFolders
import dev.piko.shared.viewer.imports.stemOf
import dev.piko.shared.viewer.plugins.ClassifyItem
import dev.piko.shared.viewer.plugins.PLUGIN_FOLDER
import dev.piko.shared.viewer.plugins.pluginProblem
import dev.piko.shared.viewer.plugins.readPluginFile
import dev.piko.shared.viewer.plugins.PluginAction
import dev.piko.shared.viewer.plugins.PluginHooks
import dev.piko.shared.viewer.plugins.PluginKind
import dev.piko.shared.viewer.plugins.pluginKind
import dev.piko.shared.viewer.plugins.PluginSource
import dev.piko.shared.viewer.plugins.ScriptEngine
import dev.piko.shared.viewer.plugins.ViewerPlugins
import dev.piko.shared.viewer.plugins.ViewerTuning
import io.github.nihildigit.pikpak.FileStat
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
    /** 跑插件脚本的引擎；没有就只认设置文件。 */
    scripts: ScriptEngine? = null,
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

    /** 网盘 /_片库/插件 里的设置和脚本（见 plugins/Plugins.kt）。 */
    val plugins = ViewerPlugins(kept, scripts, context.scope, object : PluginSource {
        override suspend fun list() = context.shelf.files(PLUGIN_FOLDER).orEmpty()
        override suspend fun read(file: FileStat) = context.shelf.read(file)
    }, now)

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
            plugins.open(account)
            phoneIndex.open(account)
        }
    }

    /** 认脸的模型（读进内存约 130 MB）；没下好为 null。给没有系统找脸的入口挑画面用，用完放手。 */
    suspend fun faceReader(): dev.piko.shared.viewer.faces.FaceReader? = faces.reader()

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
        plugins.refresh()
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

    @kotlin.concurrent.Volatile
    private var unsortedPaths: Map<String, String> = emptyMap()

    /** 没整理的视频在哪个文件夹；不知道为空串。 */
    fun unsortedPath(id: String): String = unsortedPaths[id].orEmpty()

    private suspend fun show(index: PeopleIndex, view: CatalogView, rules: ImportRules?) {
        val loose = view.unsorted(daysAgo(context.now(), ViewerTuning.config.unsortedDays))
        unsortedPaths = loose.associate { it.id to view.pathOf(it.parent).orEmpty() }
        unsortedRows.value = loose
        val codes = mutableMapOf<String, List<String>>()
        if (rules != null) {
            for (code in context.infoIn(view, rules).values.mapNotNull { it?.code }) {
                if (code !in codes) avbase.known(code)?.takeIf { it.found }?.let { work -> codes[code] = work.actors.map { rules.data.names[it] ?: it } }
            }
        }
        val known = loadCasts()
        fresh = freshVideos(index, view, rules, { codes[it] }, { row -> known[row.hash]?.cast?.map { it.name }?.ifEmpty { null } }, assigned = classified(index, view, rules))
        val dress = pictures.dressing(index, view)
        val found = fresh
        val recognised = view.videos.mapNotNull { (row, _) -> faces.recognised(row.hash).takeIf { it.isNotEmpty() }?.let { row to it } }
        context.people.grow { plain -> dress(plain.present(view).growing(found).recognised(recognised)) }
    }

    /** 插件说的新视频归给谁；没有插件管这个为空。 */
    private suspend fun classified(index: PeopleIndex, view: CatalogView, rules: ImportRules?): Map<String, List<String>> {
        if (!plugins.has(PluginHooks.CLASSIFY)) return emptyMap()
        val known = index.people.flatMapTo(HashSet()) { it.videoIds }.also { it += index.recent }
        val items = view.videos.asSequence().filter { (row, _) -> row.id !in known }.take(CLASSIFY_MOST).map { (row, path) ->
            ClassifyItem(row.id, row.name, path, row.created, row.size, rules?.javName(stemOf(row.name))?.code.orEmpty())
        }.toList()
        return plugins.classify(items)
    }

    // ---- 插件的按钮 ----

    /** 点了插件的按钮：给它网盘目录，拿回单子并核对。插件没回话为 null。 */
    suspend fun planAction(action: PluginAction): PluginPlan? {
        val owner = context.owner ?: return null
        val view = catalog.view(owner, fresh = 0)
        val rules = context.rules()?.let(context::bookOf)
        val reply = plugins.run(action, pluginSnapshot(view, rules)) ?: return null
        return pluginPlan(action, reply, view)
    }

    /** 人确认了：照单子做，做完马上对一下目录。 */
    suspend fun applyPlan(plan: PluginPlan): PluginDone {
        val done = applyPluginPlan(context, plan)
        PikoLog.i("ViewerPlugins", "Action ${plan.action.id}: ${done.done} done, ${done.failed} failed")
        refresh(atOnce = true)
        return done
    }

    /** 从手机的“文件”里挑插件文件（.js、.json，可以多选）传到 /_片库/插件；同名的旧文件移到待删除。返回说给人听的话；没挑为 null。 */
    suspend fun importPlugins(): String? {
        val picker = picker ?: return null
        val picked = picker.pick()
        if (picked.isEmpty()) return null
        try {
            val cloud = context.importCloud() ?: return "没登录"
            val folders = ImportFolders(cloud)
            val folder = folders.ensure("/$LIBRARY_FOLDER/$PLUGIN_FOLDER")
            val done = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            for (path in picked) {
                val name = kotlinx.io.files.Path(path).name
                val bytes = runCatching { readPluginFile(path) }.getOrNull()
                val why = pluginProblem(name, bytes)
                if (why != null || bytes == null) {
                    wrong += "$name（${why ?: "读不出来"}）"
                    continue
                }
                val old = cloud.list(folder).filter { !it.isFolder && it.name == name }.map { it.id }
                if (old.isNotEmpty()) cloud.move(old, folders.ensure(PLUGIN_PENDING))
                context.gate().permittingPlugin(folder, name, bytes.size.toLong(), gcidOf(bytes)) { context.repository().uploadBytes(folder, name, bytes).getOrThrow() }
                done += name
            }
            plugins.refresh(force = true)
            PikoLog.i("ViewerPlugins", "Imported ${done.size}, refused ${wrong.size}")
            return listOfNotNull(
                if (done.isEmpty()) null else "导入了 ${done.size} 个：${done.joinToString("、")}" + if (done.any { pluginKind(it) == PluginKind.SCRIPT }) "；脚本要在列表里打开才跑" else "",
                if (wrong.isEmpty()) null else "没导入：${wrong.joinToString("、")}",
            ).joinToString("\n")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return context.reason(e)
        } finally {
            picker.drop(picked)
        }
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
        /** 一次最多给插件归类多少个新视频。 */
        private const val CLASSIFY_MOST = 3000
        private const val TPDB_RETRY = 30L * 24 * 3600 * 1000
        private val JSON = Json { ignoreUnknownKeys = true }
        private val CAST_TABLE = MapSerializer(String.serializer(), SavedCast.serializer())
    }
}
