package dev.piko.shared.viewer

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

data class OrganizationProgress(
    val running: Boolean = false,
    val finished: Int = 0,
    val total: Int = 0,
    val changed: Int = 0,
    val groups: Int = 0,
    val failed: Int = 0,
    val message: String = "",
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
    @Volatile private var account = ""

    internal fun open(owner: String) {
        account = owner
        status.value = OrganizationProgress()
    }

    fun start() {
        val owner = context.owner ?: return
        if (account != owner || !turn.tryLock()) return
        status.value = OrganizationProgress(running = true, message = "正在核对网盘目录与人物索引")
        context.scope.launch(Dispatchers.Default) {
            try {
                ViewerBusy.holding { organize(owner) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (account == owner) status.value = status.value.copy(message = context.reason(e))
            } finally {
                if (account == owner) status.value = status.value.copy(running = false)
                turn.unlock()
            }
        }
    }

    private fun checkOwner(owner: String) {
        if (account != owner || context.owner != owner) throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
    }

    private suspend fun organize(owner: String) {
        val index = context.people.grown() ?: throw ImportProblem("请先扫描并生成人物索引")
        val view = context.catalog.completeTreeView(owner) ?: throw ImportProblem("请等待网盘目录同步完成")
        val rules = context.bookOf(context.rules() ?: organizationRules)
        val drive = context.importCloud(owner) ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        checkOwner(owner)
        // Only send candidate codes, never file names or paths, to the existing metadata lookup.
        val candidates = view.videos.mapNotNull { (row, path) ->
            if (path.split('/').any { it.startsWith("_") }) null else
                rules.uncensoredCode(stemOf(row.name)) ?: rules.javName(stemOf(row.name))?.code
        }.distinct()
        val verified = verifiedCodes(candidates)
        checkOwner(owner)
        val work = planLibraryOrganization(view, index, rules, verified)
        val folders = ImportFolders(drive)
        val byParent = view.rows.values.groupBy { it.parent }
        val childFolders = view.rows.values.filter { it.isFolder }.groupBy { it.parent }
        var updated = 0
        var failed = 0
        var finished = 0
        val reviews = mutableListOf<List<String>>()
        status.value = OrganizationProgress(running = true, total = work.sumOf { it.files.size })
        for (batch in work) {
            checkOwner(owner)
            val moved = mutableListOf<String>()
            for (file in batch.files) {
                checkOwner(owner)
                try {
                    val subtitles = buildList {
                        addAll(byParent[file.row.parent].orEmpty().filter { it.isSubtitle })
                        val child = childFolders[file.row.parent].orEmpty().singleOrNull { it.name == SUB_DIR }
                        if (child != null) addAll(byParent[child.id].orEmpty().filter { it.isSubtitle })
                    }.filter { sub ->
                        val owners = subtitleOwners(sub.name, byParent[file.row.parent].orEmpty().filter { it.isVideo }) { it.name }
                        owners.singleOrNull()?.id == file.row.id
                    }
                    if (place(drive, folders, file, subtitles)) updated++
                    moved += file.row.id
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed++
                    status.value = status.value.copy(message = context.reason(e))
                }
                finished++
                status.value = status.value.copy(finished = finished, changed = updated, failed = failed)
            }
            if (batch.review && moved.size > 1) {
                reviews += moved
                duplicates.stageGroups(owner, listOf(moved))
            }
        }
        checkOwner(owner)
        status.value = status.value.copy(groups = reviews.size)
        // Staged review groups are not an instruction to remove or replace files.
        // The separate duplicate review action remains available.
        if (updated > 0) onChanged()
    }

    private suspend fun place(drive: ImportCloud, folders: ImportFolders, file: LibraryPlacement, subtitles: List<CatalogRow>): Boolean {
        val row = file.row
        val existing = libraryPath(file.path)
        if (file.path == file.destination && row.name == file.name &&
            (existing || subtitles.all { it.parent != row.parent })) return false
        val original = drive.list(row.parent)
        if (original.none { it.id == row.id && it.name == row.name && it.size == row.size && it.hash.equals(row.hash, true) }) {
            throw ImportProblem("文件已变化，请重新扫描后整理")
        }
        val destination = folders.ensure(file.destination)
        val used = (original + drive.list(destination)).filter { it.id != row.id }.mapTo(HashSet()) { it.name.lowercase() }
        var target = file.name
        var n = 2
        while (target.lowercase() in used) {
            if (existing) throw ImportProblem("目标已有同名文件，保留原文件等待查重确认")
            target = beforeVersionSuffix(stemOf(file.name), " (${n++})") + extOf(file.name)
        }
        val subtitleFolder = if (subtitles.isEmpty()) null else folders.ensure("${file.destination}/$SUB_DIR")
        val changes = if (subtitleFolder == null) emptyList() else {
            val taken = drive.list(subtitleFolder).associate { it.name.lowercase() to it.id }.toMutableMap()
            subtitles.mapNotNull { sub ->
                val name = relatedSubtitleName(sub.name, row.name, target) ?: return@mapNotNull null
                if (taken[name.lowercase()]?.let { it != sub.id } == true) throw ImportProblem("目标字幕与已有文件重名")
                taken[name.lowercase()] = sub.id
                val source = drive.list(sub.parent)
                if (source.none { it.id == sub.id && it.name == sub.name } ||
                    source.any { it.id != sub.id && it.name.equals(name, true) }
                ) throw ImportProblem("来源字幕已变化或重名，请重新扫描")
                (sub to name).takeIf { sub.parent != subtitleFolder || sub.name != name }
            }
        }
        withContext(NonCancellable) {
            val done = mutableListOf<Pair<CatalogRow, String>>()
            try {
                if (subtitleFolder != null) {
                    for ((sub, name) in changes) {
                        relocateCloudFile(drive, sub, subtitleFolder, name)
                        done += sub to name
                    }
                }
                relocateCloudFile(drive, row, destination, target)
            } catch (e: Exception) {
                if (subtitleFolder != null) {
                    for ((sub, name) in done.asReversed()) {
                        val current = CatalogRow(sub.id, subtitleFolder, name, false, sub.size, sub.hash)
                        try {
                            relocateCloudFile(drive, current, sub.parent, sub.name)
                        } catch (rollback: Exception) {
                            e.addSuppressed(rollback)
                            throw ImportProblem("整理中断，部分字幕未能退回原目录")
                        }
                    }
                }
                throw e
            }
        }
        return destination != row.parent || target != row.name || changes.isNotEmpty()
    }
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
