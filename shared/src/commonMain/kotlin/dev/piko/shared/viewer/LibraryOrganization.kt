package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.CloudItem
import dev.piko.shared.viewer.imports.Located
import dev.piko.shared.viewer.imports.IMPORT_ROOT
import dev.piko.shared.viewer.imports.ImportCloud
import dev.piko.shared.viewer.imports.ImportFolders
import dev.piko.shared.viewer.imports.ImportProblem
import dev.piko.shared.viewer.imports.ImportRules
import dev.piko.shared.viewer.imports.JAV_ROOT
import dev.piko.shared.viewer.imports.NO_CENSOR
import dev.piko.shared.viewer.imports.OTHER_DIR
import dev.piko.shared.viewer.imports.PERSON_ROOT
import dev.piko.shared.viewer.imports.RuleData
import dev.piko.shared.viewer.imports.STUDIO_ROOT
import dev.piko.shared.viewer.imports.SUB_DIR
import dev.piko.shared.viewer.imports.beforeVersionSuffix
import dev.piko.shared.viewer.imports.extOf
import dev.piko.shared.viewer.imports.normalizeVersionSuffix
import dev.piko.shared.viewer.imports.normalizedVersionMark
import dev.piko.shared.viewer.imports.stemOf
import dev.piko.shared.viewer.plugins.ViewerTuning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

internal val organizationRules: RuleData by lazy {
    checkNotNull(RuleData.parse("""
        {
          "version":1,
          "watermarks":["hhd800.com@","guochan2048.com","2048.cc/vip","7d68.xyz","98t.la","thz.la","44x.me","laopao.vip","489155.com","4k688.com","[rarbg]","[xc]","[xvx]","[磁力链接 pikpak]","- pornhub.com","x2twitter.com_"],
          "useless":["国产极品","极品国产","强烈推荐","全网最全","超人气","高人气","高颜值","无水印","超高清","国产伪娘","国产TS系列","国产CD系列","精品推荐","重磅","最新","原档","原版","无水","超清","高清","合集","精华","付费","福利","门槛","群福利","订阅","推特","网红","新档","强档","推荐","必看","补档","完整版","极品","精品"],
          "junk_ext":[".url",".torrent",".nfo",".pad",".sfv"],
          "code_stop":["aac","avc","clip","chapter","disc","dsc","dts","dvd","fhd","hevc","img","mov","part","photo","ppv","pt","rarbg","scene","track","uhd","vid","video","vol","web","yts"],
          "uncensored":{"carib":"Carib","caribbean":"Carib","caribbeancom":"Carib","1pondo":"1Pondo","10musume":"10musume","pacopacomama":"Pacopacomama","muramura":"Muramura"},
          "studio_aliases":{"tspussyhunters":"TSPussyHunters","tsph":"TSPussyHunters"}
        }
    """.trimIndent()))
}

@Serializable
data class OrganizationChange(
    val id: String,
    val originalParent: String,
    val originalPath: String,
    val originalName: String,
    val destination: String,
    val name: String,
    val size: Long,
    val hash: String,
    val subtitle: Boolean = false,
    val destinationParent: String? = null,
) {
    val before: String get() = "$originalPath/$originalName"
    val after: String get() = "$destination/$name"
}

@Serializable
data class OrganizationBatch(val changes: List<OrganizationChange>)

data class OrganizationPlan(
    val id: Long,
    val scanned: Int,
    val batches: List<OrganizationBatch>,
    val reviews: List<List<String>>,
    val skipped: List<String>,
) {
    val changes: List<OrganizationChange> = batches.flatMap { it.changes }
}

@Serializable
internal data class OrganizationRecovery(val id: Long, val batches: List<OrganizationBatch>)

data class OrganizationProgress(
    val running: Boolean = false,
    val finished: Int = 0,
    val total: Int = 0,
    val changed: Int = 0,
    val groups: Int = 0,
    val failed: Int = 0,
    val message: String = "",
    val preview: OrganizationPlan? = null,
    val hasRecovery: Boolean = false,
    val recoverable: Int = 0,
    val recoveryBlocked: Boolean = false,
)

class LibraryOrganization internal constructor(
    private val context: WorkContext,
    private val duplicates: DuplicateWork,
    private val verifiedCodes: suspend (List<String>) -> Set<String>,
    private val onChanged: suspend () -> Unit,
) {
    private val status = MutableStateFlow(OrganizationProgress())
    val progress = status.asStateFlow()
    private val turn = Mutex()
    internal var tasks: ViewerTasks? = null
    @Volatile private var account = ""
    private var recovery: OrganizationRecovery? = null
    private var attempted = 0
    private var sequence = 0L
    private fun backupKey(owner: String) = "organization-recovery-${accountKey(owner)}.json"
    private fun cursorKey(owner: String, id: Long) = "organization-recovery-${accountKey(owner)}-$id.cursor"

    internal suspend fun open(owner: String) = turn.withLock {
        account = owner
        recovery = null
        attempted = 0
        try {
            val saved = context.kept.read(backupKey(owner))
            if (!saved.isNullOrBlank()) {
                val decoded = Json.decodeFromString(OrganizationRecovery.serializer(), saved)
                val cursor = context.kept.read(cursorKey(owner, decoded.id))?.toIntOrNull()
                    ?: throw ImportProblem("恢复记录不完整，请先核对本机备份")
                require(cursor in 0..decoded.batches.size)
                recovery = decoded
                attempted = cursor
            }
            status.value = OrganizationProgress(hasRecovery = recovery != null, recoverable = countRecoverable())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status.value = OrganizationProgress(recoveryBlocked = true, message = "恢复记录无法读取，已禁止继续整理：${context.reason(e)}")
        }
    }

    private fun countRecoverable(): Int = recovery?.batches.orEmpty().take(attempted).sumOf { it.changes.size }

    /** Scan only: no mkdir, rename, move, or duplicate staging is allowed here. */
    fun start() = launch("正在同步完整网盘目录并生成预览") { owner ->
        if (recovery != null || status.value.recoveryBlocked) throw ImportProblem("请先恢复或确认保留上一批整理结果")
        status.value = OrganizationProgress(running = true, message = "正在同步完整网盘目录并生成预览")
        val index = context.people.grown() ?: throw ImportProblem("请先扫描并生成人物索引")
        val view = context.catalog.completeTreeView(owner) ?: throw ImportProblem("请等待完整网盘目录同步完成")
        val rules = context.bookOf(context.rules() ?: organizationRules)
        checkOwner(owner)
        val candidates = planLibraryOrganization(view, index, rules).flatMap { it.files }.mapNotNull {
            rules.uncensoredCode(stemOf(it.row.name)) ?: rules.javName(stemOf(it.row.name))?.code
        }.distinct()
        val verified = verifiedCodes(candidates)
        checkOwner(owner)
        val plan = buildOrganizationPreview(++sequence, view, planLibraryOrganization(view, index, rules, verified))
        status.value = OrganizationProgress(running = true, preview = plan,
            message = "扫描完成，请核对全部整理信息后确认；尚未改动任何文件")
    }

    /** A stale dialog cannot execute a different preview. */
    fun confirm(planId: Long) = launch("正在保存原始位置与名称") { owner ->
        val plan = status.value.preview?.takeIf { it.id == planId } ?: throw ImportProblem("预览已失效，请重新扫描")
        if (recovery != null || status.value.recoveryBlocked) throw ImportProblem("上一批恢复记录尚未处理")
        val drive = context.importCloud(owner) ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        val fresh = context.catalog.completeTreeView(owner) ?: throw ImportProblem("目录未同步完成，请重新扫描")
        checkOwner(owner)
        // Abort the entire plan before any write if a planned source or original directory has changed.
        for (change in plan.changes) {
            val row = fresh.rows[change.id]
            if (row == null || row.isFolder || row.parent != change.originalParent || row.name != change.originalName ||
                row.size != change.size || !row.hash.equals(change.hash, true) ||
                fresh.pathOf(row.parent) != change.originalPath) {
                status.value = status.value.copy(preview = null)
                throw ImportProblem("扫描后有文件发生变化，请重新扫描确认：${change.before}")
            }
        }
        status.value = OrganizationProgress(running = true, total = plan.changes.size, message = "正在保存恢复记录")
        if (plan.batches.isNotEmpty()) {
            val record = OrganizationRecovery(context.now(), plan.batches)
            // The entire immutable plan must be durably written and read back before the first cloud mutation.
            persist(cursorKey(owner, record.id), "0")
            try {
                persist(backupKey(owner), Json.encodeToString(OrganizationRecovery.serializer(), record))
            } catch (e: Exception) {
                status.value = status.value.copy(recoveryBlocked = true)
                throw e
            }
            recovery = record
            attempted = 0
            status.value = status.value.copy(hasRecovery = true)
        }
        try {
            for ((index, batch) in plan.batches.withIndex()) {
                checkOwner(owner)
                // Write-ahead cursor includes the currently attempted group, even after process termination.
                persist(cursorKey(owner, checkNotNull(recovery).id), (index + 1).toString())
                attempted = index + 1
                status.value = status.value.copy(recoverable = countRecoverable())
                val locations = preflightOrganizationBatch(drive, batch)
                checkOwner(owner)
                withContext(NonCancellable) {
                    for ((change, destination) in locations) {
                        checkOwner(owner)
                        val row = CatalogRow(change.id, change.originalParent, change.originalName, false, change.size, change.hash)
                        relocateCloudFile(drive, row, destination, change.name)
                        val current = drive.locate(listOf(change.id))?.get(change.id)
                        if (current == null || current.parent != destination || current.item.name != change.name || !matchesOrganizationFile(change, current.item))
                            throw ImportProblem("整理结果未能核验：${change.after}")
                        status.value = status.value.copy(finished = status.value.finished + 1, changed = status.value.changed + 1)
                        tasks?.record(owner, Operation.ORGANIZE, TaskLine("已核验 ${status.value.finished} / ${plan.changes.size}", StepState.DONE, "${change.before}\n${change.after}"), persist = false)
                    }
                }
            }
            checkOwner(owner)
            if (plan.reviews.isNotEmpty()) duplicates.stageGroups(owner, plan.reviews)
            status.value = status.value.copy(groups = plan.reviews.size, message = "整理完成，已保留一键恢复记录")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status.value = status.value.copy(failed = 1)
            throw e
        } finally {
            if (context.owner == owner && attempted > 0) refreshAfterChange(owner)
        }
    }

    fun restore() = launch("正在恢复本批文件原始位置和名称") { owner ->
        val record = recovery ?: throw ImportProblem("没有可恢复的整理记录")
        if (status.value.recoveryBlocked) throw ImportProblem("恢复记录不完整")
        val drive = context.importCloud(owner) ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        val batches = record.batches.take(attempted).asReversed()
        status.value = OrganizationProgress(running = true, total = countRecoverable(), hasRecovery = true,
            recoverable = countRecoverable(), message = "正在恢复原始位置和名称")
        var failed = 0
        try {
            for (batch in batches) {
                for (change in batch.changes.asReversed()) {
                    checkOwner(owner)
                    try {
                        withContext(NonCancellable) { restoreOrganizationChange(drive, change) { checkOwner(owner) } }
                        status.value = status.value.copy(changed = status.value.changed + 1)
                        tasks?.record(owner, Operation.ORGANIZE, TaskLine("恢复原位置", StepState.DONE, change.before), persist = false)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed++
                        tasks?.record(owner, Operation.ORGANIZE, TaskLine("恢复失败", StepState.FAILED, change.before, context.reason(e)), persist = false)
                        status.value = status.value.copy(failed = failed, message = "${change.before}：${context.reason(e)}")
                    }
                    status.value = status.value.copy(finished = status.value.finished + 1)
                }
            }
            checkOwner(owner)
            if (failed == 0) {
                clearRecovery(owner)
                status.value = status.value.copy(message = "已恢复本批文件原始位置和名称（新建的空目录保留）")
            } else {
                status.value = status.value.copy(message = "有 $failed 项无法安全恢复，未覆盖文件，恢复记录保留，可重试。最近错误：${status.value.message}")
            }
        } finally {
            if (context.owner == owner && batches.isNotEmpty()) refreshAfterChange(owner)
        }
    }

    /** Only after an explicit separate user confirmation; never overwrite a recovery point silently. */
    fun keepChanges() = launch("正在结束本批恢复保护") { owner ->
        if (recovery == null || status.value.recoveryBlocked) throw ImportProblem("没有可结束的恢复记录")
        clearRecovery(owner)
        status.value = OrganizationProgress(running = true, message = "已保留整理结果，可以重新扫描")
    }

    private fun refreshAfterChange(owner: String) {
        // ViewerWork.refresh may need the lock held by ViewerWork.open during account switching.
        context.scope.launch {
            if (context.owner == owner) onChanged()
        }
    }

    private suspend fun persist(key: String, value: String) {
        context.kept.write(key, value)
        if (context.kept.read(key) != value) throw ImportProblem("本机恢复记录写入核验失败，已停止整理")
    }

    private suspend fun clearRecovery(owner: String) {
        checkOwner(owner)
        persist(backupKey(owner), "")
        recovery = null
        attempted = 0
        status.value = status.value.copy(hasRecovery = false, recoverable = 0)
    }

    private fun launch(message: String, task: suspend (String) -> Unit) {
        val owner = context.owner ?: return
        if (account != owner || !turn.tryLock()) return
        tasks?.record(owner, Operation.ORGANIZE, TaskLine(message, StepState.ACTIVE), fresh = true)
        status.value = status.value.copy(running = true, message = message, failed = 0)
        context.scope.launch(Dispatchers.Default) {
            try {
                ViewerBusy.holding { task(owner) }
                val result = status.value
                result.preview?.let { plan ->
                    plan.changes.forEach { tasks?.record(owner, Operation.ORGANIZE, TaskLine("预览 · 原位置 → 目标位置", StepState.WAIT, "${it.before}\n${it.after}"), persist = false) }
                    plan.skipped.forEach { tasks?.record(owner, Operation.ORGANIZE, TaskLine("未整理", StepState.SKIP, it), persist = false) }
                    plan.reviews.forEach { tasks?.record(owner, Operation.ORGANIZE, TaskLine("待审核", StepState.WAIT, it.joinToString("\n")), persist = false) }
                }
                tasks?.record(owner, Operation.ORGANIZE, TaskLine("${result.message}\n变更 ${result.changed} · 失败 ${result.failed} · 可恢复 ${result.recoverable}",
                    when { result.failed > 0 && result.changed > 0 -> StepState.PARTIAL; result.failed > 0 -> StepState.FAILED
                        result.preview != null -> StepState.WAIT; else -> StepState.DONE }))
            } catch (e: CancellationException) {
                tasks?.record(owner, Operation.ORGANIZE, TaskLine("整理中断", StepState.CANCEL))
                throw e
            } catch (e: Exception) {
                if (account == owner) {
                    status.value = status.value.copy(message = context.reason(e), failed = 1)
                    tasks?.record(owner, Operation.ORGANIZE, TaskLine("已变更 ${status.value.changed} · 可恢复 ${status.value.recoverable}",
                        if (status.value.changed > 0) StepState.PARTIAL else StepState.FAILED, reason = context.reason(e)))
                }
            } finally {
                if (account == owner) status.value = status.value.copy(running = false)
                turn.unlock()
            }
        }
    }

    private fun checkOwner(owner: String) {
        if (account != owner || context.owner != owner) throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
    }
}

/** Produce exact moves and names, including subtitles, without touching the cloud. Conflicts are skipped, never silently suffixed. */
internal fun buildOrganizationPreview(id: Long, view: CatalogView, placements: List<LibraryPlacementBatch>): OrganizationPlan {
    val byParent = view.rows.values.groupBy { it.parent }
    val directories = view.rows.values.filter { it.isFolder }.mapNotNull { row -> view.pathOf(row.id)?.let { it to row } }
        .groupBy({ it.first.lowercase() }, { it.second })
    val occupied = mutableMapOf<Pair<String, String>, MutableSet<String>>()
    for (row in view.rows.values) {
        val path = view.pathOf(row.parent) ?: continue
        occupied.getOrPut(path.lowercase() to row.name.lowercase()) { mutableSetOf() } += row.id
    }
    val reserved = mutableSetOf<Pair<String, String>>()
    val batches = mutableListOf<OrganizationBatch>()
    val skipped = mutableListOf<String>()
    val reviews = mutableListOf<List<String>>()
    fun change(row: CatalogRow, from: String, destination: String, name: String): OrganizationChange? {
        if (from == destination && row.name == name) return null
        return OrganizationChange(row.id, row.parent, from, row.name, destination, name, row.size, row.hash, row.isSubtitle,
            directories[destination.lowercase()]?.singleOrNull()?.id)
    }
    fun invalid(change: OrganizationChange): Boolean {
        if (change.originalParent.isBlank() || change.name.isBlank() || '/' in change.name || '\\' in change.name) return true
        val source = change.originalPath.lowercase()
        val dest = change.destination.lowercase()
        if (directories[source]?.size != 1 || directories[dest].orEmpty().size > 1) return true
        var prefix = ""
        for (part in change.destination.split('/').filter { it.isNotBlank() }) {
            val occupants = occupied[prefix.lowercase() to part.lowercase()].orEmpty()
            prefix += "/$part"
            val folders = directories[prefix.lowercase()].orEmpty()
            if (folders.size > 1 || occupants.any { found -> folders.none { it.id == found } } ||
                folders.any { view.pathOf(it.id) != prefix }) return true
        }
        val key = dest to change.name.lowercase()
        return key in reserved ||
            occupied[key].orEmpty().any { it != change.id } ||
            occupied[source to change.name.lowercase()].orEmpty().any { it != change.id }
    }
    for (batch in placements) {
        val accepted = mutableListOf<String>()
        for (file in batch.files) {
            val row = file.row
            val changes = buildList {
                val siblings = byParent[row.parent].orEmpty()
                val children = siblings.filter { it.isFolder && it.name == SUB_DIR }
                val subtitles = siblings.filter { it.isSubtitle } +
                    children.flatMap { byParent[it.id].orEmpty().filter { sub -> sub.isSubtitle } }
                for (sub in subtitles.distinctBy { it.id }) {
                    val owners = subtitleOwners(sub.name, siblings.filter { it.isVideo }) { it.name }
                    if (owners.singleOrNull()?.id != row.id) continue
                    val name = relatedSubtitleName(sub.name, row.name, file.name) ?: continue
                    val path = view.pathOf(sub.parent) ?: continue
                    change(sub, path, "${file.destination}/$SUB_DIR", name)?.let { add(it) }
                }
                change(row, file.path, file.destination, file.name)?.let { add(it) }
            }
            val targets = changes.map { it.destination.lowercase() to it.name.lowercase() }
            if (changes.any(::invalid) || targets.distinct().size != targets.size) {
                skipped += "${file.path}/${row.name}：重名、目录不明确或原位置无法安全恢复"
                continue
            }
            reserved += targets
            if (changes.isNotEmpty()) batches += OrganizationBatch(changes)
            accepted += row.id
        }
        if (batch.review && accepted.size > 1) reviews += accepted
    }
    return OrganizationPlan(id, view.rows.values.count { it.isVideo }, batches, reviews, skipped)
}

private fun matchesOrganizationFile(change: OrganizationChange, item: CloudItem): Boolean =
    item.id == change.id && !item.isFolder && item.size == change.size && item.hash.equals(change.hash, true)

/** Verify the approved names/locations using live listings, before any member of the video/subtitle group changes. */
private suspend fun exactOrganizationFolder(drive: ImportCloud, path: String): String? {
    var parent = ""
    for (part in path.split('/').filter { it.isNotEmpty() }) {
        val matches = drive.list(parent).filter { it.name.equals(part, true) }
        if (matches.isEmpty()) return null
        val folder = matches.singleOrNull()?.takeIf { it.isFolder && it.name == part }
            ?: throw ImportProblem("目录重名或类型冲突：$path")
        parent = folder.id
    }
    return parent
}

internal suspend fun preflightOrganizationBatch(drive: ImportCloud, batch: OrganizationBatch): List<Pair<OrganizationChange, String>> {
    val folders = ImportFolders(drive)
    for (change in batch.changes) {
        if (exactOrganizationFolder(drive, change.originalPath) != change.originalParent) throw ImportProblem("原目录已变化：${change.originalPath}")
        val source = drive.list(change.originalParent)
        if (source.none { matchesOrganizationFile(change, it) && it.name == change.originalName } ||
            source.any { it.id != change.id && it.name.equals(change.name, true) })
            throw ImportProblem("来源文件变化或重名：${change.before}")
        val target = exactOrganizationFolder(drive, change.destination)
        if (change.destinationParent != null && target != change.destinationParent)
            throw ImportProblem("目标目录已变化：${change.destination}")
        if (target != null && drive.list(target).any { it.id != change.id && it.name.equals(change.name, true) })
            throw ImportProblem("目标已有同名文件：${change.after}")
    }
    // Folder creation is allowed only after the recovery plan has been saved by the caller.
    return batch.changes.map { change ->
        val target = exactOrganizationFolder(drive, change.destination) ?: folders.ensure(change.destination)
        if (target.isBlank() || exactOrganizationFolder(drive, change.destination) != target ||
            drive.list(target).any { it.id != change.id && it.name.equals(change.name, true) })
            throw ImportProblem("目标目录变化或重名：${change.after}")
        change to target
    }
}

/** Recover by stable ID, never guess or overwrite; tolerate a crash after rename but before move. */
internal suspend fun restoreOrganizationChange(drive: ImportCloud, change: OrganizationChange, checkOwner: () -> Unit = {}) {
    if (change.originalParent.isBlank() || exactOrganizationFolder(drive, change.originalPath) != change.originalParent)
        throw ImportProblem("原目录不存在或已变化，需人工核对")
    val target = exactOrganizationFolder(drive, change.destination)
    val original = drive.list(change.originalParent)
    val located = drive.locate(listOf(change.id))?.get(change.id)
        ?: original.singleOrNull { it.id == change.id }?.let { Located(change.originalParent, it) }
        ?: target?.let { parent -> drive.list(parent).singleOrNull { it.id == change.id }?.let { Located(parent, it) } }
        ?: throw ImportProblem("找不到原文件 ID")
    if (!matchesOrganizationFile(change, located.item)) throw ImportProblem("文件内容已变化")
    if (located.parent == change.originalParent && located.item.name == change.originalName) return
    // An interrupted restore may have renamed at the approved destination but not yet moved.
    if (located.item.name !in setOf(change.name, change.originalName) ||
        (located.parent != change.originalParent && located.parent != target) ||
        (located.parent != change.originalParent && change.destinationParent != null && target != change.destinationParent))
        throw ImportProblem("文件已被其他操作移动或改名")
    if (original.any { it.id != change.id && it.name.equals(change.originalName, true) } ||
        drive.list(located.parent).any { it.id != change.id && it.name.equals(change.originalName, true) })
        throw ImportProblem("恢复名称与现有文件冲突")
    checkOwner()
    val row = CatalogRow(change.id, located.parent, located.item.name, false, change.size, change.hash)
    relocateCloudFile(drive, row, change.originalParent, change.originalName)
    if (drive.list(change.originalParent).none { matchesOrganizationFile(change, it) && it.name == change.originalName })
        throw ImportProblem("恢复结果未能核验")
}

internal data class LibraryPlacement(val row: CatalogRow, val path: String, val destination: String, val name: String, val key: String)
internal data class LibraryPlacementBatch(val files: List<LibraryPlacement>, val review: Boolean)

internal fun planLibraryOrganization(view: CatalogView, index: PeopleIndex, rules: ImportRules, verifiedCodes: Set<String> = emptySet()): List<LibraryPlacementBatch> {
    fun inRoot(path: String, root: String) = path == root || path.startsWith("$root/")
    val library = setOf(PERSON_ROOT, JAV_ROOT, STUDIO_ROOT, "/其他")
    val inboxes = ViewerTuning.config.unsortedFolders.filterNot { inRoot(it, IMPORT_ROOT) }
    fun allowed(path: String) = path.split('/').none { it.startsWith("_") } &&
        (library.any { inRoot(path, it) } || inboxes.any { if (it.isEmpty()) path.isEmpty() else inRoot(path, it) })
    val paths = view.rows.values.filter { it.isFolder }.mapNotNull { view.pathOf(it.id) }
    fun directories(root: String) = paths.filter { it.substringBeforeLast('/') == root }.map { it.substringAfterLast('/') }
    val cast = mutableMapOf<String, MutableList<Person>>()
    for (person in index.people) for (id in person.videoIds) cast.getOrPut(id) { mutableListOf() } += person
    // Existing folders, not virtual index entries, are the physical classification framework.
    val names = rules.personAliases(directories(PERSON_ROOT).distinct())
    val studios = directories(STUDIO_ROOT).distinct()
    val planned = view.rows.values.mapNotNull { row ->
        if (!row.isVideo || row.name.startsWith("_")) return@mapNotNull null
        val path = view.pathOf(row.parent)?.takeIf(::allowed) ?: return@mapNotNull null
        val raw = stemOf(row.name)
        val context = "$raw ${path.substringAfterLast('/')}"
        val studio = if (inRoot(path, STUDIO_ROOT)) path.split('/').getOrNull(2) else rules.matchStudio(context, studios)?.takeIf { it in studios }
        // 明确番号优先于人物与片商标签；旧片库文件只移动，不改原文件名。
        val candidateUnc = rules.uncensoredCode(raw)
        val uncensored = candidateUnc?.takeIf { it in verifiedCodes }
        val candidate = if (candidateUnc == null) rules.javName(raw) else null
        val code = candidate?.takeIf { it.code in verifiedCodes }
        val people = cast[row.id].orEmpty()
        val existing = libraryPath(path)
        val folder = when {
            uncensored != null -> "$JAV_ROOT/$NO_CENSOR"
            code != null -> "$JAV_ROOT/${code.code.substringBefore('-')}"
            existing -> path
            else -> {
                val person = if (inRoot(path, PERSON_ROOT)) path.split('/').getOrNull(2) else
                    people.firstOrNull { it.name in names }?.name ?: rules.matchPerson(context, names)
                when {
                    person != null && safeLibraryFolder(person) -> "$PERSON_ROOT/$person"
                    studio != null && safeLibraryFolder(studio) -> "$STUDIO_ROOT/$studio"
                    else -> OTHER_DIR
                }
            }
        }
        var stem = rules.cleanName(raw)
        if (path.isNotEmpty() && rules.meaningless(stem)) stem = rules.prefixed(stem, path.split('/').filter { it.isNotEmpty() })
        stem = when {
            uncensored != null -> uncensored + normalizedVersionMark(raw)
            code != null -> code.code + rules.partLabel(code.part) + rules.nameSuffix(code)
            else -> normalizeVersionSuffix(stem.ifEmpty { raw })
        }
        val identity = when {
            uncensored != null -> uncensored
            code != null -> "${code.code}:${code.part}"
            else -> "$folder/${rules.simple(stem).lowercase()}"
        }
        val multi = if (uncensored != null || code != null) MULTI_VERSION.find(raw)?.value else null
        val name = if (multi != null) beforeVersionSuffix(stem, " $multi") else stem
        LibraryPlacement(row, path, folder, if (existing) row.name else name + extOf(row.name), identity)
    }.sortedWith(compareBy({ it.row.created }, { it.row.id }))

    val batches = mutableListOf<LibraryPlacementBatch>()
    val hashKeys = planned.filter { it.row.hash.isNotBlank() && it.row.size > 0 }
        .groupBy { it.row.hash.uppercase() to it.row.size }.mapValues { it.value.first().key }
    for ((_, group) in planned.groupBy { hashKeys[it.row.hash.uppercase() to it.row.size] ?: it.key }) {
        val variants = mutableListOf<MutableList<LibraryPlacement>>()
        for (item in group) {
            val near = variants.firstOrNull { similarVersions(it.first().row, item.row) }
            if (near == null) variants += mutableListOf(item) else near += item
        }
        for ((position, items) in variants.withIndex()) {
            val members = items.map { item ->
                val name = if (libraryPath(item.path) || position == 0 || "多版本" in item.row.name) item.name else
                    beforeVersionSuffix(stemOf(item.name), " [多版本-${position + 1}]") + extOf(item.name)
                item.copy(name = name)
            }
            batches += LibraryPlacementBatch(members, items.size > 1)
        }
    }
    return batches
}

private fun similarVersions(first: CatalogRow, other: CatalogRow): Boolean {
    if (first.hash.isNotBlank() && first.hash.equals(other.hash, true) && first.size > 0 && first.size == other.size) return true
    return dev.piko.shared.viewer.imports.ImportOrganizer.sameLength(first.duration, other.duration)
}

private fun libraryPath(path: String): Boolean =
    listOf(PERSON_ROOT, JAV_ROOT, STUDIO_ROOT, "/其他").any { path == it || path.startsWith("$it/") }

private fun safeLibraryFolder(name: String) = name.isNotBlank() && !name.startsWith("_") && '/' !in name && name !in setOf(".", "..")

private val knownStudios = listOf("TransAngels", "Transfixed", "GenderX", "TSPussyHunters", "Grooby", "Evil Angel")
private val MULTI_VERSION = Regex("\\[多版本-[1-9][0-9]*]")

internal fun relatedSubtitleName(subtitle: String, oldVideo: String, keptVideo: String): String? {
    val old = stemOf(oldVideo)
    if (!subtitle.startsWith("$old.", ignoreCase = true)) return null
    return stemOf(keptVideo) + subtitle.drop(old.length)
}

internal suspend fun relocateCloudFile(drive: ImportCloud, row: CatalogRow, destination: String, name: String) {
    if (row.parent == destination && row.name == name) return
    if (row.name != name) drive.rename(row.id, name)
    if (row.parent == destination) return
    try {
        drive.move(listOf(row.id), destination)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (drive.list(destination).any { it.id == row.id && it.name == name }) return
        if (row.name != name && drive.list(row.parent).any { it.id == row.id && it.name == name }) drive.rename(row.id, row.name)
        throw e
    }
}
