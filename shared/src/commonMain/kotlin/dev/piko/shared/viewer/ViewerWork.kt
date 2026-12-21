package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.viewer.faces.FaceKit
import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.imports.ImportFolders
import dev.piko.shared.viewer.imports.stemOf
import dev.piko.shared.viewer.plugins.ClassifyItem
import dev.piko.shared.viewer.plugins.PLUGIN_FOLDER
import dev.piko.shared.viewer.plugins.installPluginFile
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
import io.github.nihildigit.pikpak.listFiles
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
private data class SavedCast(
    val at: Long,
    val cast: List<SavedPerformer> = emptyList(),
    // 旧版把查询错误也当成未命中。旧的空记录再查一次。
    val confirmedMiss: Boolean = false,
    /** 已经计算过的头尾指纹，后续查询直接使用。 */
    val fingerprint: String = "",
)

private data class TpdbBatch(val checked: Int = 0, val matched: Int = 0)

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
    iosPortraits: Boolean = false,
    /** 做完了说一声：标题、内容。开不开由设置管。 */
    private val tell: (String, String) -> Unit = { _, _ -> },
) {
    private val cacheStore = cache
    private val turn = Mutex()
    private val pluginWrites = Mutex()
    private var account = ""
    val catalog = DriveCatalog.of(client, cache, RepositoryTree(repository), now)
    private val context = WorkContext(kept, scope, client, repository, people, now, web, tools, catalog, onProblem)
    val avbase = Avbase(cache, web, now)
    private val metadata = CloudMetadata(context)
    private val javdb = JavdbLookup(cache, web, now)
    val tpdb = Tpdb(web) { secrets?.read(TPDB_KEY) }
    val copies = DuplicateWork(context) { moved ->
        onMoved(moved)
        tell("查重移好了", "移走了 ${moved.size} 个，在 /_待删除/重复")
    }
    val organization = LibraryOrganization(context, copies, ::verifiedOrganizationCodes) { refresh(atOnce = true) }
    val imports = ImportJobs(kept, now, cloud = { owner -> if (ViewerMode.gate?.writes == ViewerWrites.VIEW) null else context.importCloud(owner) }, rules = { rules() }, onPlaced = { refresh(atOnce = true) }, similar = { copies.similar(it) }, verifiedCode = ::verifiedImportCode)
    val faces = FaceWork(context, faceKit, files, wantsFaces, { fresh }, { refresh() })

    /** 网盘 /_片库/插件 里的设置和脚本（见 plugins/Plugins.kt）。 */
    val plugins = ViewerPlugins(kept, scripts, object : PluginSource {
        override suspend fun list(): List<FileStat> {
            val drive = context.drive()
            val owner = drive.account
            fun guard() { check(context.owner == owner && account == owner) { "插件账号已变化" } }
            suspend fun exact(parent: String, name: String): String? {
                guard()
                val entries = drive.listFiles(parent).filter { !it.trashed && it.name.equals(name, ignoreCase = true) }
                guard()
                check(entries.size <= 1 && entries.all { it.isFolder && it.name == name }) { "插件目录重名或类型冲突" }
                return entries.singleOrNull()?.id
            }
            val library = exact("", LIBRARY_FOLDER) ?: return emptyList()
            val folder = exact(library, PLUGIN_FOLDER) ?: return emptyList()
            return drive.listFiles(folder).also { guard() }
        }
        override suspend fun read(file: FileStat): String {
            val owner = context.owner
            val repository = context.repository()
            check(owner == account && repository.currentAccount == owner) { "插件账号已变化" }
            val bytes = repository.readBytes(file.id).getOrThrow()
            check(context.owner == owner && repository.currentAccount == owner && account == owner) { "插件账号已变化" }
            check(bytes.size.toLong() == file.sizeBytes && bytes.size.toLong() in 1..dev.piko.shared.viewer.plugins.PLUGIN_MAX) { "插件文件大小不一致" }
            if (processedVideoKey(file.hash) != null) check(gcidOf(bytes) == file.hash.uppercase()) { "插件文件指纹不一致" }
            return bytes.decodeToString()
        }
    }, now)

    /** 唤醒长期没看的视频（见 WarmWork.kt）。 */
    val warm = WarmWork(kept, now, { context.owner?.let { catalog.view(it).videos.map { row -> row.first.id } } }, PikPakWarmProbe(context::drive))
    val pictures = PictureWork(context, avbase, javdb, cache.takeIf { iosPortraits }, { fresh }, ::photoOf, faces::reader, faces::book) { refresh() }
    suspend fun faceReader(): dev.piko.shared.viewer.faces.FaceReader? = faces.reader()
    val canKeepKey: Boolean get() = secrets != null
    val processingStatus = context.processing.state
    private val manualProcessingSync = Mutex()

    /** Only reconcile existing receipts; do not start model inference, downloads or TPDB queries. */
    fun syncProcessingNow() = detached {
        if (!manualProcessingSync.tryLock()) return@detached
        try {
            val owner = context.owner ?: return@detached
            if (owner != account || !context.processing.refresh(owner, force = true)) return@detached
            context.processing.publish(owner, faces.processingRecords() + pictures.processingRecords() +
                fingerprints.value.map { (key, value) -> ProcessingRecord("oshash", key, listOf(value)) })
            if (context.owner == owner && account == owner) {
                val index = indexedPeople()
                val view = catalog.view(owner)
                if (context.owner == owner) show(index, view, peopleRules(index))
            }
        } finally {
            manualProcessingSync.unlock()
        }
    }

    @Volatile
    private var fresh: List<FreshVideo> = emptyList()
    private val castLock = Mutex()
    private val tpdbTurn = Mutex()
    private var casts: Map<String, SavedCast>? = null
    private val fingerprints = KeptState(kept, MapSerializer(String.serializer(), String.serializer()), emptyMap(), "video-fingerprints")

    fun setTpdbKey(value: String): Boolean {
        val vault = secrets ?: return false
        val key = value.trim()
        vault.write(TPDB_KEY, key)
        return vault.read(TPDB_KEY).orEmpty() == key
    }

    suspend fun queryTpdb(): String {
        if (!tpdb.ready) return "请先保存 TPDB 密钥"
        val owner = context.owner ?: return "请先登录网盘"
        return try {
            context.people.open(owner)
            val index = indexedPeople()
            val view = catalog.view(owner, fresh = 0)
            val result = askTpdb(view, index, retryMisses = true)
            if (owner == context.owner) show(index, view, peopleRules(index))
            when {
                result.checked == 0 -> "没有符合查询条件的欧美片"
                result.matched == 0 -> "TPDB 查了 ${result.checked} 个视频，未匹配到出演者"
                else -> "TPDB 查了 ${result.checked} 个视频，${result.matched} 个匹配到出演者"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: TpdbFailure) {
            e.message ?: "TPDB 查询失败"
        } catch (e: Exception) {
            "TPDB 查询失败：${context.reason(e)}"
        }
    }

    suspend fun open(account: String) {
        imports.open(account)
        turn.withLock {
            if (account == this.account) return@withLock
            this.account = account
            fresh = emptyList()
            unsortedRows.value = emptyList()
            context.open()
            context.processing.open(account)
            copies.open(account)
            organization.open(account)
            indexDraft = null
            indexProgress.value = IndexProgress()
            val upgraded = pictures.open(account)
            faces.open(account, again = upgraded)
            warm.open(account)
            plugins.open(account)
            phoneIndex.open(account)
            fingerprints.open(account) { normalizeProcessedKeys(it) { a, _ -> a } }
        }
    }

    /** 网盘里最新的一份整理规则；还没有为 null。 */
    fun canLookupTitle(code: String): Boolean = JavdbPage.accepts(code)

    suspend fun lookupTitle(fileId: String, code: String): List<String> = withContext(Dispatchers.Default) {
        val owner = context.owner ?: return@withContext emptyList()
        val file = context.people.indexFor(owner)?.files?.get(fileId) ?: return@withContext emptyList()
        require(canLookupTitle(code) && dev.piko.shared.naming.parseMediaName(file.name).av?.code == code)
        javdb.lookup(listOf(code))
        val actors = javdb.evidence()[metadataCode(code)]?.actors.orEmpty()
        check(context.owner == owner)
        actors
    }

    suspend fun localCatalog(): CatalogView? {
        val owner = context.owner ?: return null
        return catalog.localView(owner)?.takeIf { context.owner == owner }
    }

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

    /** 从手机的“文件”多选种子或链接文本。没挑为 null。 */
    suspend fun pickLinks(): PickedLinks? {
        val picker = picker ?: return null
        val picked = picker.pick()
        if (picked.isEmpty()) return null
        return try {
            withContext(Dispatchers.Default) { readPickedLinks(picked) }.also {
                PikoLog.i("ViewerWork", "Picked ${picked.size} files: ${it.links.size} links, ${it.bad.size} unreadable")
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

    internal suspend fun scanCompleteTree(owner: String, generateIndex: Boolean = false, forceIndex: Boolean = false, report: (LibraryScanStage, Int?) -> Unit = { _, _ -> }): LibraryScanPhase {
        repeat(3) { attempt ->
            try { return scanCompleteTreeOnce(owner, generateIndex, forceIndex, report) }
            catch (e: CloudIndexConflict) {
                if (forceIndex || attempt == 2) {
                    reportIndex(owner, IndexProgress(context.reason(e)), StepState.FAILED)
                    return LibraryScanPhase.FAILED
                }
                kotlinx.coroutines.delay((attempt + 1) * 1500L + kotlin.random.Random.nextLong(1000L))
            }
        }
        return LibraryScanPhase.FAILED
    }

    private suspend fun scanCompleteTreeOnce(owner: String, generateIndex: Boolean, forceIndex: Boolean, report: (LibraryScanStage, Int?) -> Unit): LibraryScanPhase = turn.withLock {
        if (context.owner != owner || account != owner) return@withLock LibraryScanPhase.FAILED
        // A pending manual draft is never silently uploaded or replaced by an automatic scan.
        val building = generateIndex && (forceIndex || indexDraft == null)
        if (building) {
            if (forceIndex) indexDraft = null
            reportIndex(owner, IndexProgress("正在读取云端索引", 0, running = true), StepState.ACTIVE)
        }
        try {
            val base = if (building) phoneIndex.readBase(owner) else null
            val index = if (building) base?.let(::uneditedPeople) ?: PeopleIndex(emptyList(), updated = "19700102-000000")
                else indexedPeople() ?: return@withLock LibraryScanPhase.WAITING_INDEX
            report(LibraryScanStage.SYNC_DIRECTORY, null)
            if (building) reportIndex(owner, IndexProgress("正在同步完整网盘目录", 1, running = true), StepState.ACTIVE)
            var view = catalog.completeTreeView(owner)
            if (view == null && forceIndex && building) {
                // Manual generation may actively build the repository's tree; scheduled scans remain incremental only.
                val repository = context.repository()
                if (repository.currentAccount != owner) return@withLock LibraryScanPhase.FAILED
                repository.probeRemoteChanges(force = true, incrementalOnly = false).getOrThrow()
                view = catalog.completeTreeView(owner)
            }
            if (view == null) {
                if (building) reportIndex(owner, IndexProgress("完整目录尚未同步，请稍后重新生成"), StepState.FAILED)
                return@withLock LibraryScanPhase.WAITING_DIRECTORY
            }
            if (context.owner != owner) return@withLock LibraryScanPhase.FAILED
            tasks?.scanFiles(owner, view.videos)
            report(LibraryScanStage.CLASSIFY, view.videos.size)
            val rules = peopleRules(index) ?: if (building) context.bookOf(organizationRules) else null
            if (building) reportIndex(owner, IndexProgress("正在汇总人物、视频和字幕", 2, running = true), StepState.ACTIVE)
            context.processing.refresh(owner)
            val scanned = ScannedVideos(view)
            var generated = show(index, view, rules, scanned)
            report(LibraryScanStage.LOOKUP, null)
            if (tpdb.ready) {
                try {
                    if (askTpdb(view, index).matched > 0) generated = show(index, view, rules, scanned)
                } catch (e: CancellationException) { throw e } catch (e: Exception) { context.note(e) }
            }
            if (building) reportIndex(owner, IndexProgress("正在核对人物分类资料", 3, running = true), StepState.ACTIVE)
            if (rules != null && context.owner == owner && lookupJavdb(view, rules)) generated = show(index, view, rules, scanned)
            if (rules != null && context.owner == owner && lookUpAvbase(repairCodes(view, rules) + unknownCodes(fresh, rules))) {
                if (context.owner != owner) return@withLock LibraryScanPhase.FAILED
                generated = show(index, view, rules, scanned)
            }
            if (building && generated != null && context.owner == owner) {
                report(LibraryScanStage.WRITE_INDEX, null)
                val current = scanned.publishable(generated)
                val cloudBase = checkNotNull(base)
                val projected = projectCloudPeople(cloudBase, current, context.drive().cloudPeopleCommands(cloudBase.folder, context.repository(), cloudCommands(cloudBase.raw).mapTo(HashSet()) { it.id }))
                val shown = parsePeopleIndex(projected.toString()) ?: throw dev.piko.shared.viewer.imports.ImportProblem("人物索引投影失败")
                val original = makePhoneIndexDraft(++indexSequence, owner, cloudBase, shown, indexCatalogDigest(view))
                val draftRoot = cloudRoot(original.text)
                val merged = kotlinx.serialization.json.JsonObject(projected + (CONFLICT_REVIEWS to draftRoot.getValue(CONFLICT_REVIEWS)))
                val draft = original.copy(text = merged.toString(), preview = original.preview.copy(
                    unchanged = !cloudProjectionChanged(cloudBase, merged), bytes = merged.toString().encodeToByteArray().size))
                if (forceIndex || draft.preview.conflicts.isNotEmpty()) {
                    indexDraft = draft
                    val message = if (draft.preview.conflicts.isNotEmpty()) "发现同名人物冲突，等待人工审核" else "生成完成，等待确认上传"
                    reportIndex(owner, IndexProgress(message, 4, preview = draft.preview), StepState.WAIT)
                } else {
                    reportIndex(owner, IndexProgress("正在核验并上传网盘索引", 4, running = true), StepState.ACTIVE)
                    val latest = catalog.completeTreeView(owner) ?: throw dev.piko.shared.viewer.imports.ImportProblem("目录未同步完成，已取消上传")
                    val result = phoneIndex.publish(owner, draft, indexCatalogDigest(latest))
                    reloadPublishedIndex(owner)
                    reportIndex(owner, IndexProgress(result, 5), StepState.DONE)
                }
            }
            if (!forceIndex && generateIndex && context.owner == owner) phoneIndex.cleanup(owner)
            if (context.owner == owner) LibraryScanPhase.COMPLETED else LibraryScanPhase.FAILED
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudIndexConflict) {
            throw e
        } catch (e: Exception) {
            if (building) reportIndex(owner, IndexProgress(context.reason(e)), StepState.FAILED)
            LibraryScanPhase.FAILED
        } finally {
            if (building && indexProgress.value.running) reportIndex(owner, IndexProgress("生成中断，请重新生成"), StepState.CANCEL)
        }
    }

    /** Apply every client's durable commands even when full library scans are disabled. */
    private var lastCloudEditOwner = ""
    private var lastCloudEditCheck: Long? = null

    suspend fun syncCloudEdits(owner: String, force: Boolean = false) = turn.withLock {
        if (context.owner != owner || account != owner) return@withLock
        if (!force && lastCloudEditOwner == owner && lastCloudEditCheck?.let { context.now() - it in 0 until 3_600_000L } == true) return@withLock
        repeat(4) { attempt ->
            try {
                if (!context.clientIsPublisher(owner)) {
                    reloadPublishedIndex(owner)
                    lastCloudEditOwner = owner
                    lastCloudEditCheck = context.now()
                    return@withLock
                }
                val base = phoneIndex.readBase(owner)
                val unedited = uneditedPeople(base) ?: return@withLock
                val waiting = context.drive().cloudPeopleCommands(base.folder, context.repository(), cloudCommands(base.raw).mapTo(HashSet()) { it.id })
                if (!context.processing.refresh(owner)) throw dev.piko.shared.viewer.imports.ImportProblem("云端图片处理记录读取失败")
                val projected = projectCloudPeople(base, pictures.cloudArtwork(unedited), waiting)
                val draft = cloudEditDraft(++indexSequence, owner, base, projected)
                phoneIndex.publish(owner, draft, draft.catalogDigest)
                reloadPublishedIndex(owner)
                lastCloudEditOwner = owner
                lastCloudEditCheck = context.now()
                try { phoneIndex.cleanup(owner) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { context.note(e) }
                return@withLock
            } catch (e: CloudIndexConflict) {
                if (attempt == 3) throw e
                kotlinx.coroutines.delay((attempt + 1) * 1500L + kotlin.random.Random.nextLong(1000L))
            }
        }
    }

    suspend fun publishPeopleIndex(owner: String, draftId: Long) = turn.withLock {
        if (account != owner || context.owner != owner) return@withLock
        val draft = indexDraft?.takeIf { it.preview.id == draftId } ?: return@withLock
        if (draft.preview.conflicts.isNotEmpty()) {
            reportIndex(owner, IndexProgress("请先完成同名人物审核", 4, preview = draft.preview), StepState.WAIT)
            return@withLock
        }
        reportIndex(owner, IndexProgress("正在检查网盘变化并上传", 4, running = true, preview = draft.preview), StepState.ACTIVE)
        try {
            val latest = catalog.completeTreeView(owner) ?: throw dev.piko.shared.viewer.imports.ImportProblem("目录未同步完成，请重试")
            val result = phoneIndex.publish(owner, draft, indexCatalogDigest(latest), manual = true)
            indexDraft = null
            reloadPublishedIndex(owner)
            reportIndex(owner, IndexProgress(result, 5), StepState.DONE)
        } catch (e: CancellationException) {
            reportIndex(owner, IndexProgress("上传中断，请核对云端后重试", 4, preview = draft.preview), StepState.CANCEL)
            throw e
        } catch (e: Exception) {
            reportIndex(owner, IndexProgress(context.reason(e), 4, preview = draft.preview), StepState.FAILED)
        }
    }

    suspend fun reviewPeopleConflict(owner: String, draftId: Long, conflictId: String, keepId: String?) = turn.withLock {
        if (owner != account || owner != context.owner) return@withLock
        val draft = indexDraft?.takeIf { it.preview.id == draftId } ?: return@withLock
        try {
            val next = reviewPhoneIndexDraft(draft, ++indexSequence, conflictId, keepId, context.now() / 1000)
            indexDraft = next
            val message = if (next.preview.conflicts.isEmpty()) "审核完成，等待确认上传" else "剩余 ${next.preview.conflicts.size} 对人物待审核"
            reportIndex(owner, IndexProgress(message, 4, preview = next.preview), StepState.WAIT)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            reportIndex(owner, IndexProgress(context.reason(e), 4, preview = draft.preview), StepState.FAILED)
        }
    }

    suspend fun discardPeopleIndex(owner: String, draftId: Long) = turn.withLock {
        if (owner == account && owner == context.owner && indexDraft?.preview?.id == draftId) {
            indexDraft = null
            reportIndex(owner, IndexProgress("已放弃本次预览，未上传"), StepState.CANCEL)
        }
    }

    private suspend fun reloadPublishedIndex(owner: String) {
        val drive = context.drive().takeIf { it.account == owner } ?: return
        val repository = context.repository()
        if (repository.currentAccount != owner) return
        context.people.open(owner, force = true) { known -> loadPeople(drive, repository, known, preferFormal = false) }
    }

    /** 看有没有新来的视频，先用已经知道的显示，再去查不知道的。出错只记一笔：没有它人物照样能看。 */
    suspend fun refresh(atOnce: Boolean = false) {
        val owner = context.owner ?: return
        plugins.refresh()
        try {
            val index = indexedPeople()
            if (index == null && !tpdb.ready) return
            // 刚放好文件的要马上看到，不用刚列过的目录
            val view = if (atOnce) catalog.view(owner, fresh = 0) else catalog.view(owner)
            val rules = peopleRules(index)
            context.processing.refresh(owner)
            show(index, view, rules)
            var learned = try {
                askTpdb(view, index).matched > 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                context.note(e)
                false
            }
            if (rules != null) {
                val unknown = unknownCodes(fresh, rules).filter { avbase.known(it) == null }
                val legacy = fresh.asSequence().filter { it.path.startsWith("/日本番号/") }
                    .mapNotNull { rules.javName(stemOf(it.row.name))?.code }.distinct().toList().filter { avbase.needsIdentity(it) }
                learned = lookupJavdb(view, rules) || learned
                learned = lookUpAvbase(repairCodes(view, rules) + unknown + legacy) || learned
            }
            if (owner != context.owner) return
            if (learned) show(index, view, rules)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.note(e)
        }
    }

    private suspend fun repairCodes(view: CatalogView, rules: ImportRules): List<String> {
        val grown = context.people.grown() ?: return emptyList()
        return buildList {
            for (code in historicalAvbaseCodes(grown, view, rules)) {
                if (avbase.known(code) == null || avbase.needsIdentity(code)) add(code)
                if (size == LOOKUPS) break
            }
        }
    }

    /** Syntax alone is not evidence. Require an exact work hit with a nonempty cast. */
    private fun CodeWork?.hasCast(): Boolean = this?.let { it.found && it.actors.any { name -> name.isNotBlank() } } == true

    private suspend fun verifiedImportCode(code: String): Boolean = avbase.work(code).hasCast()

    /** Bound new network lookups during whole-library organization; unverified files stay put. */
    private suspend fun verifiedOrganizationCodes(codes: List<String>): Set<String> {
        val verified = mutableSetOf<String>()
        var requested = 0
        val owner = context.owner ?: return emptySet()
        for (code in codes.distinct()) {
            if (context.owner != owner) return emptySet()
            val cached = avbase.known(code)
            val result = cached ?: if (requested < 20) {
                requested++
                avbase.work(code)
            } else null
            if (result.hasCast()) verified += code
        }
        return verified
    }

    private suspend fun lookupJavdb(view: CatalogView, rules: ImportRules): Boolean =
        javdb.lookup(context.infoIn(view, rules).values.mapNotNull { it?.code }.distinct())

    private suspend fun lookUpAvbase(codes: List<String>): Boolean {
        var found = false
        for (code in codes.distinct().take(LOOKUPS)) {
            val work = avbase.work(code, refreshIdentity = true) ?: break
            found = found || work.found
        }
        return found
    }

    private fun indexedPeople(): PeopleIndex? {
        val state = context.people.state.value
        return state.plain?.takeIf { state.fileName.isNotBlank() && !it.fromFolders }
    }

    private suspend fun peopleRules(index: PeopleIndex?): ImportRules? {
        if (index == null) return null
        return try {
            context.rules()?.let(context::bookOf)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.note(e)
            null
        }
    }

    private val phoneIndex = PhoneIndexWriter(context)
    private var indexSequence = 0L
    private var indexDraft: PhoneIndexDraft? = null
    data class IndexProgress(val message: String = "", val step: Int = 0, val running: Boolean = false, val preview: PhoneIndexPreview? = null)
    internal var tasks: ViewerTasks? = null
    private fun reportIndex(owner: String, progress: IndexProgress, state: StepState) {
        if (owner != context.owner || owner != account) return
        indexProgress.value = progress
        val details = progress.preview?.let {
            "\n本地草稿 · 基于 ${it.baseName ?: "新索引"} · ${it.people} 人 · ${it.videos} 部 · 字幕 ${it.subtitles} · 冲突 ${it.conflicts.size}"
        }.orEmpty()
        tasks?.record(owner, Operation.INDEX, TaskLine(progress.message + details, state),
            fresh = progress.running && progress.step == 0, finishPrevious = true)
    }
    private val indexProgress = MutableStateFlow(IndexProgress())
    val peopleIndexProgress: StateFlow<IndexProgress> = indexProgress.asStateFlow()

    private val unsortedRows = MutableStateFlow<List<CatalogRow>>(emptyList())

    /** 最近添加里还没整理进片库的视频（见 RecentAdded.kt），每次对目录时更新。 */
    val unsorted: StateFlow<List<CatalogRow>> = unsortedRows.asStateFlow()

    @kotlin.concurrent.Volatile
    private var unsortedPaths: Map<String, String> = emptyMap()

    /** 没整理的视频在哪个文件夹；不知道为空串。 */
    fun unsortedPath(id: String): String = unsortedPaths[id].orEmpty()

    private suspend fun show(index: PeopleIndex?, view: CatalogView, rules: ImportRules?, scanned: ScannedVideos? = null): PeopleIndex? {
        val loose = view.unsorted(daysAgo(context.now(), ViewerTuning.config.unsortedDays))
        unsortedPaths = loose.associate { it.id to view.pathOf(it.parent).orEmpty() }
        unsortedRows.value = loose
        val known = loadCasts()
        val performers = { row: CatalogRow -> processedVideoKey(row.hash)?.let { known[it] }?.cast?.map { it.name }?.ifEmpty { null } }
        if (index == null) {
            fresh = emptyList()
            context.people.grow(local = { it.growingWestern(view, performers) }) { it }
            return null
        }
        val codes = mutableMapOf<String, List<String>>()
        val identified = mutableMapOf<String, List<AvbaseActor>>()
        val titleInfo = if (rules != null) context.infoIn(view, rules) else emptyMap()
        if (rules != null) {
            val evidence = mergeOnlineEvidence(metadata.read(), javdb.evidence())
            for (code in titleInfo.values.mapNotNull { it?.code }.distinct()) {
                weightedWork(code, avbase.known(code), evidence)?.takeIf { it.found }?.let { work ->
                    codes[code] = work.actors
                    identified[code] = work.cast.orEmpty()
                }
            }
        }
        val assigned = classified(index, view, rules)
        fun scan(base: PeopleIndex) = scanFreshPeople(base, view, rules, { codes[it] }, performers, assigned, { titleInfo[it.name]?.code }) {
            identified[it].orEmpty()
        }
        val found = scan(index)
        fresh = found.videos
        val dress = pictures.dressing(index, view)
        val personNames = PersonNames(index, rules?.data)
        val recognised = view.videos.mapNotNull { (row, _) -> faces.recognised(row.hash).takeIf { it.isNotEmpty() }?.let { row to it } }
        fun render(plain: PeopleIndex): PeopleIndex {
            val current = if (plain === index) found else scan(plain)
            // Keep the person's ID when their old videos disappeared during the same scan.
            return dress(personNames.applyConfirmedDisplay(current.index.growing(current.videos)).present(view).recognised(recognised))
        }
        val rendered = render(index)
        // An authoritative cloud projection must not be modified by a local-only growth pass:
        // it could revive hidden or detached people. The next complete scan republishes its baseline.
        context.people.grow(local = { plain ->
            val local = when {
                plain.cloudManaged -> plain
                index.updated == "19700102-000000" -> rendered
                else -> plain.growingWestern(view, performers, assigned.keys, rules)
            }
            if (scanned != null && plain.updated == index.updated) scanned.display(local) else local
        }) { plain ->
            if (plain.cloudManaged) dress(plain) else if (plain === index) rendered else render(plain)
        }
        return rendered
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

    private val pluginPlanLock = Mutex()
    private var pendingPluginPlan: PluginPlan? = null

    /** A preview is single-use and bound to the account, plugin version, grants and source files. */
    suspend fun planAction(action: PluginAction): PluginPlan? = pluginPlanLock.withLock {
        pendingPluginPlan = null
        val owner = context.owner ?: return@withLock null
        if (!plugins.refreshForAction()) return@withLock null
        val access = plugins.access(action)?.takeIf { it.account == owner } ?: return@withLock null
        var view = catalog.completeTreeView(owner)
        if (view == null) {
            val repository = context.repository()
            if (repository.currentAccount != owner) return@withLock null
            repository.probeRemoteChanges(force = true, incrementalOnly = false).getOrThrow()
            view = catalog.completeTreeView(owner)
        }
        val complete = view ?: return@withLock null
        val rules = context.rules()?.let(context::bookOf)
        val reply = plugins.run(action, pluginSnapshot(complete, rules, dev.piko.shared.viewer.plugins.PluginPermission.SUBTITLES in access.permissions)) ?: return@withLock null
        if (context.owner != owner || !plugins.authorized(action, access)) return@withLock null
        pluginPlan(action, reply, complete, access.permissions, access).also { pendingPluginPlan = it }
    }

    suspend fun applyPlan(plan: PluginPlan): PluginDone = pluginPlanLock.withLock {
        if (pendingPluginPlan !== plan) return@withLock PluginDone(0, plan.total, "预览已失效，请重新生成")
        pendingPluginPlan = null
        val access = plan.access ?: return@withLock PluginDone(0, plan.total, "缺少授权")
        val owner = access.account
        fun allowed() = context.owner == owner && plugins.authorized(plan.action, access)
        fun rejected(reason: String): PluginDone {
            tasks?.record(owner, Operation.PLUGIN, TaskLine("未执行 ${plan.action.plugin} · ${plan.action.title}", StepState.FAILED, reason = reason), fresh = true)
            return PluginDone(0, plan.total, reason)
        }
        if (!allowed() || !plugins.refreshForAction() || !allowed())
            return@withLock rejected("插件已更新、权限已撤销或无法核验云端版本，请重新预览")
        val latest = catalog.completeTreeView(owner)
        if (latest == null || pluginSourceDigest(latest, plan.sourceIds) != plan.sourceDigest || !allowed())
            return@withLock rejected("文件目录已变化，请重新生成预览")
        tasks?.record(owner, Operation.PLUGIN, TaskLine("${plan.action.plugin} · ${plan.action.title}\n版本未提供 · 授权 ${access.permissions.joinToString()} · ${plan.total} 项", StepState.ACTIVE), fresh = true)
        val done = try { applyPluginPlan(context, plan, owner, ::allowed) }
        catch (e: CancellationException) {
            tasks?.record(owner, Operation.PLUGIN, TaskLine("执行中断", StepState.CANCEL), finishPrevious = true)
            throw e
        } catch (e: Exception) {
            tasks?.record(owner, Operation.PLUGIN, TaskLine("执行失败", StepState.FAILED, reason = context.reason(e)), finishPrevious = true)
            throw e
        }
        tasks?.record(owner, Operation.PLUGIN, TaskLine("完成 ${done.done} · 失败 ${done.failed}",
            when { done.failed == 0 -> StepState.DONE; done.done > 0 -> StepState.PARTIAL; else -> StepState.FAILED },
            reason = done.reason.orEmpty()), finishPrevious = true)
        PikoLog.i("ViewerPlugins", "Action ${plan.action.id}: ${done.done} done, ${done.failed} failed")
        refresh(atOnce = true)
        done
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
                pluginWrites.withLock {
                    installPluginFile(cloud, folders, folder, name) { uploadName ->
                        context.gate().permittingPlugin(folder, uploadName, bytes.size.toLong(), gcidOf(bytes)) {
                            context.repository().uploadBytes(folder, uploadName, bytes).getOrThrow()
                        }
                    }
                }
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
        casts ?: normalizeProcessedKeys(cacheStore.read(CASTS)?.let { runCatching { JSON.decodeFromString(CAST_TABLE, it) }.getOrNull() }.orEmpty()) { a, b ->
            if (a.cast.isNotEmpty() && b.cast.isEmpty()) a else if (b.cast.isNotEmpty() && a.cast.isEmpty()) b else if (a.at >= b.at) a else b
        }.also { casts = it }
    }

    /** 不依赖人物索引和整理规则。手动查时把新文件排在重试的文件前面。 */
    private suspend fun askTpdb(view: CatalogView, index: PeopleIndex?, retryMisses: Boolean = false): TpdbBatch = tpdbTurn.withLock {
        val owner = context.owner ?: return@withLock TpdbBatch()
        if (!tpdb.ready) return@withLock TpdbBatch()
        if (!context.processing.refresh(owner)) return@withLock TpdbBatch()
        context.processing.publish(owner, fingerprints.value.map { (key, value) -> ProcessingRecord("oshash", key, listOf(value)) })
        val known = loadCasts()
        val from = if (retryMisses) null else index?.let { dayBefore(it.updated) }
        val now = context.now()
        val todo = view.westernWithoutCast(index)
            .map { it.first }
            .filter { from == null || it.created.take(10) >= from }
            .filter { row ->
                val key = processedVideoKey(row.hash) ?: return@filter false
                val prior = known[key]
                prior == null || (prior.cast.isEmpty() && (retryMisses || !prior.confirmedMiss || now - prior.at > TPDB_RETRY))
            }
            .sortedWith(compareBy<CatalogRow> { processedVideoKey(it.hash)?.let { key -> known[key]?.at } ?: Long.MIN_VALUE }.thenByDescending { it.created })
            .distinctBy { processedVideoKey(it.hash) }
            .take(LOOKUPS)
            .toList()
        if (todo.isEmpty()) return@withLock TpdbBatch()
        val prints = mutableMapOf<String, String>()
        for (row in todo) {
            try {
                if (context.owner != owner) return@withLock TpdbBatch()
                val key = processedVideoKey(row.hash) ?: continue
                val print = fingerprints.value[key] ?: context.processing.get("oshash", key)?.values?.singleOrNull()
                    ?: known[key]?.fingerprint?.takeIf { it.isNotBlank() } ?: fingerprint(row)
                if (print != null) {
                    if (!fingerprints.changeFor(owner) { it + (key to print) }) return@withLock TpdbBatch()
                    prints[key] = print
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 个别视频读不到指纹，继续查其他视频。
            }
        }
        if (prints.isEmpty()) throw TpdbFailure("没能读取待查视频的文件指纹")
        context.processing.publish(owner, prints.map { (key, value) -> ProcessingRecord("oshash", key, listOf(value)) })
        if (context.owner != owner) return@withLock TpdbBatch()
        val found = tpdb.byHash(prints.values.distinct())
        if (context.owner != owner) return@withLock TpdbBatch()
        castLock.withLock {
            val at = context.now()
            val next = casts.orEmpty() + prints.mapValues { (_, print) ->
                val cast = found[print].orEmpty().map { SavedPerformer(it.name, it.gender, it.image) }
                SavedCast(at, cast, confirmedMiss = cast.isEmpty(), fingerprint = print)
            }
            casts = next
            cacheStore.write(CASTS, JSON.encodeToString(CAST_TABLE, next))
        }
        TpdbBatch(prints.size, prints.values.count { it in found })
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
