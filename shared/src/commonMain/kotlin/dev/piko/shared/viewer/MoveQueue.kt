package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.CloudItem
import dev.piko.shared.viewer.imports.ImportCloud
import dev.piko.shared.viewer.imports.ImportFolders
import dev.piko.shared.viewer.imports.ImportProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** 准备好的一组：移走哪几份、留下哪几份；[handled] 是照目录已经在 `/_待删除` 里或已经没了的，不用再移。 */
internal class Prepared(val gone: List<Copy>, val stay: List<Copy>, val handled: Int = 0)

/** 查重的一组要移的：[asked] 是要移几份，[prepare] 说移走哪几份、留下哪几份；[done] 说真移走了哪些（视频的 id），没全移是为什么。 */
internal class MoveJob(
    val asked: Int,
    val prepare: suspend () -> Prepared,
    val done: suspend (moved: List<String>, problem: String?) -> Unit,
)

/**
 * 查重的移动。攒在一起的一批做：目录一次看好，去同一个文件夹的一次移，发出去以后不占着，和下一批一起等。
 *
 * 每一份移之前都现看：自己还在原处、没变，要留的里至少有一份也在、没变。前面的组刚要走的当作已经不在，
 * 所以两组互相说“留另一份”时不会都移走。字幕先移，没移成的视频不动。
 */
internal class MoveQueue(
    private val scope: CoroutineScope,
    private val cloud: () -> ImportCloud?,
    private val reason: (Exception) -> String,
    /** 文件夹的路径，认不得为 null：用来看不在原处的是不是已经在 `/_待删除` 里。 */
    private val pathOf: suspend (String) -> String? = { null },
    private val onMoved: suspend (List<String>) -> Unit = {},
) {
    private val lock = Mutex()
    private val waiting = ArrayDeque<MoveJob>()
    private var running = false

    /** 发出去了、还没到的视频。 */
    private val leaving = HashSet<String>()

    fun add(jobs: List<MoveJob>) {
        if (jobs.isEmpty()) return
        scope.launch(Dispatchers.Default) {
            val mine = lock.withLock {
                waiting += jobs
                !running.also { running = true }
            }
            if (!mine) return@launch
            ViewerBusy.holding { drain() }
        }
    }

    private suspend fun drain() {
        while (true) {
            val batch = lock.withLock {
                val taken = waiting.take(BATCH)
                repeat(taken.size) { waiting.removeFirst() }
                running = taken.isNotEmpty()
                taken
            }
            if (batch.isEmpty()) return
            run(batch)
        }
    }

    private class Plan(val job: MoveJob, val gone: List<Copy>, val stay: List<Copy>, val handled: Int) {
        val going = mutableListOf<Copy>()
        var keeper: Copy? = null
        var problem: String? = null

        /** 要移的现在已经在 `/_待删除` 里，或者已经没了：之前处理过，不用再移，也不算出错。 */
        var absent = 0
    }

    private suspend fun run(batch: List<MoveJob>) {
        val plans = mutableListOf<Plan>()
        try {
            val drive = cloud() ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
            for (job in batch) plans += guarded({ Plan(job, emptyList(), emptyList(), 0).apply { problem = it } }) { job.prepare().let { Plan(job, it.gone, it.stay, it.handled) } }
            val seen = look(drive, plans)
            choose(plans, seen)
            val sent = send(drive, plans)
            lock.withLock { leaving += plans.flatMap { plan -> plan.going.map { it.row.id } } }
            scope.launch(Dispatchers.Default) { ViewerBusy.holding { finish(drive, plans, sent) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val why = reason(e)
            for (job in batch) job.done(emptyList(), plans.firstOrNull { it.job === job }?.problem ?: why)
        }
    }

    private suspend fun <T> guarded(failed: (String) -> T, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        failed(reason(e))
    }

    /** 现在看到的：[at] 是每个文件夹里有哪些；[now] 是按编号查到的每个文件现在在哪个文件夹，列文件夹时为 null。 */
    private class Seen(val at: Map<String, Map<String, CloudItem>>, val now: Map<String, String>?)

    /** 要移的、要留的现在都在不在：按编号一次查一批；网盘不会按编号查时，它们的文件夹各列一次。 */
    private suspend fun look(drive: ImportCloud, plans: List<Plan>): Seen = coroutineScope {
        val rows = plans.flatMap { plan -> (plan.gone + plan.stay).map { it.row } }
        val located = drive.locate(rows.mapTo(LinkedHashSet()) { it.id })
        // 查回来的没有指纹，比不了，还是列文件夹
        if (located != null && rows.none { row -> located[row.id]?.let { it.item.hash.isBlank() && row.hash.isNotBlank() } == true }) {
            val at = located.entries.groupBy({ it.value.parent }, { it.key to it.value.item }).mapValues { (_, items) -> items.toMap() }
            return@coroutineScope Seen(at, located.mapValues { it.value.parent })
        }
        val turn = Semaphore(LISTS)
        val at = rows.map { it.parent }.distinct()
            .map { id -> async { turn.withPermit { id to drive.list(id).associateBy { it.id } } } }.awaitAll().toMap()
        Seen(at, null)
    }

    private suspend fun choose(plans: List<Plan>, seen: Seen) {
        val away = lock.withLock { leaving.toHashSet() }
        val keepers = HashSet<String>()
        fun here(row: CatalogRow): Boolean {
            val item = seen.at[row.parent]?.get(row.id) ?: return false
            return row.id !in away && item.name == row.name && item.size == row.size && item.hash.uppercase() == row.hash.uppercase()
        }

        /** 不在原处的：没了（删了、进了回收站），或者已经在 `/_待删除` 里。挪到别处的不算，那是变了。 */
        suspend fun handled(row: CatalogRow): Boolean {
            if (seen.at[row.parent]?.get(row.id) != null || row.id in away) return false
            val now = seen.now ?: return false
            val parent = now[row.id] ?: return true
            return pathOf(parent)?.let(::isPendingPath) == true
        }
        for (plan in plans) {
            plan.keeper = plan.stay.firstOrNull { here(it.row) }
            for (copy in plan.gone) {
                if (handled(copy.row)) {
                    plan.absent++
                    continue
                }
                if (!here(copy.row) || copy.row.id in keepers || plan.keeper == null) continue
                plan.going += copy
                away += copy.row.id
            }
            if (plan.going.isNotEmpty()) plan.keeper?.let { keepers += it.row.id }
        }
    }

    private class Sent(val where: Map<String, String>, val doubtful: Set<String>)

    private suspend fun send(drive: ImportCloud, plans: List<Plan>): Sent {
        val folders = ImportFolders(drive)
        val where = LinkedHashMap<String, String>()
        val doubtful = HashSet<String>()
        val failed = HashMap<String, String>()

        suspend fun put(moves: List<Pair<String, String>>) {
            for ((path, list) in moves.distinctBy { it.first }.groupBy({ it.second }, { it.first })) {
                val why = guarded({ it }) {
                    if (!duplicateMayPutInto(path)) throw ImportProblem("不能放到 $path")
                    val folder = folders.ensure(path)
                    val refused = drive.send(list, folder)
                    list.forEach { where[it] = folder }
                    if (refused != null) doubtful += list
                    refused?.let(reason)
                }
                if (why != null) list.forEach { failed[it] = why }
            }
        }

        val inherited = HashSet<String>()
        for (plan in plans) {
            val keep = plan.keeper?.takeIf { it.subtitles.isEmpty() } ?: continue
            val donor = plan.going.firstOrNull { it.subtitles.isNotEmpty() && subtitleTransferSafe(it.row, keep.row) } ?: continue
            val why = guarded({ it }) {
                inherited += inheritSubtitles(drive, folders, donor, keep, plan.stay)
                null
            }
            if (why != null) {
                plan.problem = why
                plan.going.clear()
            }
        }
        fun stepsOf(copy: Copy, plan: Plan) = movesOf(copy, plan.stay).filter { it.first !in inherited }
        val steps = plans.flatMap { plan -> plan.going.map { it to stepsOf(it, plan) } }
        put(steps.flatMap { (copy, moves) -> moves.filter { it.first != copy.row.id } })
        // 字幕有没发成的，先看看到底到了没有
        val unsure = where.filterKeys { it in doubtful }
        if (unsure.isNotEmpty()) drive.arrived(unsure, unsure.keys).forEach { failed -= it }
        for (plan in plans) {
            plan.going.removeAll { copy ->
                val why = stepsOf(copy, plan).firstNotNullOfOrNull { (id, _) -> failed[id].takeIf { id != copy.row.id } }
                if (why != null) plan.problem = why
                why != null
            }
        }
        put(plans.flatMap { plan -> plan.going.flatMap { copy -> stepsOf(copy, plan).filter { it.first == copy.row.id } } })
        for (plan in plans) plan.going.firstNotNullOfOrNull { failed[it.row.id] }?.let { plan.problem = it }
        return Sent(where, doubtful)
    }

    private fun subtitleTransferSafe(a: CatalogRow, b: CatalogRow): Boolean =
        (a.hash.isNotBlank() && a.hash.equals(b.hash, true) && a.size > 0 && a.size == b.size) ||
            (a.duration.isFinite() && b.duration.isFinite() && a.duration > 0 && b.duration > 0 &&
                kotlin.math.abs(a.duration - b.duration) <= 2.0)

    private suspend fun inheritSubtitles(
        drive: ImportCloud,
        folders: ImportFolders,
        donor: Copy,
        keep: Copy,
        stay: List<Copy>,
    ): Set<String> {
        val otherOwners = stay.flatMapTo(HashSet()) { copy -> copy.subtitles.map { it.first.id } }
        val replacements = donor.subtitles.mapNotNull { (sub, _) ->
            if (sub.id in otherOwners) return@mapNotNull null
            relatedSubtitleName(sub.name, donor.row.name, keep.row.name)?.let { sub to it }
        }.distinctBy { it.second.lowercase() }
        if (replacements.isEmpty()) return emptySet()
        val target = folders.ensure("${keep.path}/字幕")
        val beside = drive.list(keep.row.parent)
        val inSubfolder = drive.list(target)
        val liveVideos = beside.filter { dev.piko.shared.viewer.imports.extOf(it.name) in dev.piko.shared.viewer.imports.VIDEO_EXT }
        if ((beside + inSubfolder).any { item ->
                dev.piko.shared.viewer.imports.extOf(item.name) in dev.piko.shared.viewer.imports.SUB_EXT &&
                    subtitleOwners(item.name, liveVideos) { it.name }.any { it.id == keep.row.id }
            }) return emptySet()
        val moved = LinkedHashSet<String>()
        for ((sub, name) in replacements) {
            if (inSubfolder.any { it.name.equals(name, true) && it.id != sub.id }) continue
            val original = drive.list(sub.parent)
            if (original.none { it.id == sub.id && it.name == sub.name }) continue
            if (original.any { it.id != sub.id && it.name.equals(name, true) }) {
                throw ImportProblem("保留视频的字幕名与源目录文件重名")
            }
            relocateCloudFile(drive, sub, target, name)
            moved += sub.id
        }
        return moved
    }

    private suspend fun finish(drive: ImportCloud, plans: List<Plan>, sent: Sent) {
        val wanted = plans.flatMapTo(HashSet()) { plan -> plan.going.map { it.row.id } }
        val where = sent.where.filterKeys { it in wanted }
        var trouble: String? = null
        val there = try {
            if (where.isEmpty()) emptySet() else guarded({ trouble = it; emptySet() }) { drive.arrived(where, sent.doubtful) }
        } finally {
            lock.withLock { leaving -= wanted }
        }
        if (there.isNotEmpty()) guarded({}) { onMoved(there.toList()) }
        for (plan in plans) {
            val moved = plan.going.map { it.row.id }.filter { it in there }
            val late = plan.going.size - moved.size
            // 之前已经移到 `/_待删除` 或已经没了的不算变了
            val changed = plan.job.asked - plan.handled - plan.absent - plan.going.size
            val problem = when {
                late > 0 -> plan.problem ?: trouble ?: "有 $late 个还没移到，过一会儿再看"
                plan.problem != null -> plan.problem
                changed > 0 -> "有 $changed 个已经变了，没有动"
                else -> null
            }
            guarded({}) { plan.job.done(moved, problem) }
        }
    }

    private companion object {
        const val BATCH = 100
        const val LISTS = 6
    }
}
