package dev.piko.shared.viewer.imports

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.viewer.ViewOnlyException
import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.accountKey
import dev.piko.shared.viewer.awaitMoved
import dev.piko.shared.viewer.moveSurely
import dev.piko.shared.viewer.sendMove
import io.github.nihildigit.pikpak.CreateUrlResult
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.PikPakException
import io.github.nihildigit.pikpak.TaskPhase
import io.github.nihildigit.pikpak.batchGetFiles
import io.github.nihildigit.pikpak.createFolder
import io.github.nihildigit.pikpak.createUrlFile
import io.github.nihildigit.pikpak.deleteOfflineTasks
import io.github.nihildigit.pikpak.getTask
import io.github.nihildigit.pikpak.getTasks
import io.github.nihildigit.pikpak.listFiles
import io.github.nihildigit.pikpak.rename
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** 真的网盘。每个写操作只放行它自己那一个请求。 */
class PikPakImportCloud(private val client: PikPakClient, private val gate: ViewOnlyGate) : ImportCloud {
    override suspend fun list(folderId: String): List<CloudItem> = client.listFiles(folderId).filter { !it.trashed }.map(::cloudItem)

    override suspend fun mkdir(parentId: String, name: String): String =
        gate.permittingNewFolder(parentId, name) {
            // This adapter also creates vetted library metadata and artwork directories.
            if (parentId.isEmpty() && name == IMPORT_ROOT.removePrefix("/") && gate.writes == dev.piko.shared.viewer.ViewerWrites.VIEW) {
                throw dev.piko.shared.viewer.ViewOnlyException()
            }
            client.createFolder(parentId, name)
        }

    override suspend fun move(ids: List<String>, folderId: String) {
        client.moveSurely(gate, ids, folderId)
    }

    override suspend fun send(ids: List<String>, folderId: String): Exception? = client.sendMove(gate, ids, folderId)

    override suspend fun arrived(where: Map<String, String>, doubtful: Set<String>): Set<String> = client.awaitMoved(where, doubtful)

    override suspend fun locate(ids: Collection<String>): Map<String, Located> =
        ids.distinct().chunked(LOCATE_BATCH).flatMap { client.batchGetFiles(it) }.filter { !it.trashed }.associate { it.id to Located(it.parentId, cloudItem(it)) }

    override suspend fun rename(id: String, name: String) {
        try {
            gate.permittingRename(id, name) { client.rename(id, name) }
        } catch (e: PikPakException) {
            // 上次其实改成了，只是没来得及记下
            if (e is ViewOnlyException || client.batchGetFiles(listOf(id)).singleOrNull()?.name != name) throw e
        }
    }

    override suspend fun add(magnet: String, folderId: String): AddedTask =
        when (val made = gate.permittingOffline(folderId, magnet) {
            if (gate.writes == dev.piko.shared.viewer.ViewerWrites.VIEW) throw dev.piko.shared.viewer.ViewOnlyException()
            client.createUrlFile(folderId, magnet)
        }) {
            is CreateUrlResult.Queued -> AddedTask(made.task.id, made.task.fileId, made.task.fileName.ifEmpty { made.task.name })
            is CreateUrlResult.InstantComplete -> AddedTask("", made.file?.id.orEmpty(), made.file?.name.orEmpty())
        }

    override suspend fun stop(taskId: String) =
        gate.permittingOfflineStop(taskId) { client.deleteOfflineTasks(listOf(taskId), deleteFiles = false) }

    override suspend fun tasks(ids: List<String>): Map<String, TaskState> = client.getTasks(ids).associate { listed ->
        // 列表会把“做完以后文件被移走”的任务说成出错，单独问才是任务自己的状态
        val task = if (listed.phase == TaskPhase.ERROR) client.getTask(listed.id) else listed
        task.id to TaskState(task.phase, task.progress, task.message, task.fileId, task.fileName.ifEmpty { task.name })
    }
}

private const val LOCATE_BATCH = 100

internal fun cloudItem(file: FileStat): CloudItem {
    fun number(key: String) = file.params[key]?.toDoubleOrNull() ?: 0.0
    return CloudItem(file.id, file.name, file.isFolder, file.sizeBytes, file.hash, number("duration"), number("width").toInt(), number("height").toInt())
}

/** 手机提交的导入。下载是 PikPak 做的；整理在打开应用时做（[tick]）。存在应用私有目录，按账号分开。 */
class ImportJobs(
    private val store: PikoCacheStore,
    private val now: () -> Long,
    private val cloud: (String) -> ImportCloud?,
    /** 规则；网盘里还没有为 null。 */
    private val rules: suspend () -> RuleData?,
    /** 新下的视频和库里的哪些像是同一个。 */
    private val similar: suspend (CloudItem) -> List<ExistingItem> = { emptyList() },
    /** Require a confirmed title/cast before physical code placement. */
    private val verifiedCode: suspend (String) -> Boolean = { false },
    /** 放好了东西：人物那边要重新看一遍。 */
    private val onPlaced: suspend () -> Unit = {},
) {
    private val shown = MutableStateFlow<List<ImportJob>>(emptyList())

    /** 改列表时拿着，很快放开：整理要几分钟，不挡着提交和回答。 */
    private val turn = Mutex()

    /** 一次只看一遍进度、整理一轮。 */
    private val ticking = Mutex()

    /** 一次只提交一批。 */
    private val adding = Mutex()
    private val jobs = mutableListOf<ImportJob>()

    /** 每个任务上一次记下时的样子，拿去显示和存：正在整理的任务边做边变，不能直接读。 */
    private val copies = mutableMapOf<String, ImportJob>()
    private var account = ""
    private var organizingId: String? = null

    /** 新的在前。 */
    val flow: StateFlow<List<ImportJob>> = shown.asStateFlow()
    val waiting: Boolean get() = shown.value.any { it.state == JobState.DOWNLOADING || it.state == JobState.ORGANIZING }

    enum class SubmissionStatus { ADDED, FAILED }

    class LinkSubmission(val link: String, val status: SubmissionStatus, val error: Exception? = null)

    class Submitted(val outcomes: List<LinkSubmission>) {
        val added = outcomes.count { it.status == SubmissionStatus.ADDED }
        val failed = outcomes.filter { it.status == SubmissionStatus.FAILED }
    }

    suspend fun open(account: String) {
        if (account == this.account) return
        ticking.withLock {
            turn.withLock {
                if (account == this.account) return
                val saved = readJobs(account)
                this.account = account
                jobs.clear()
                copies.clear()
                jobs += saved
                jobs.forEach { copies[it.id] = copyOf(it) }
                publish()
            }
        }
    }

    /** 每次确认都提交到网盘的导入目录。 */
    suspend fun submit(links: List<String>): Submitted = adding.withLock {
        if (links.isEmpty()) return@withLock Submitted(emptyList())
        val (owner, drive) = turn.withLock {
            val owner = account
            val drive = cloud(owner) ?: throw ImportProblem("没有登录")
            owner to drive
        }
        val folder = ImportFolders(drive).ensure(IMPORT_ROOT)
        val outcomes = links.map { link ->
            val made = try {
                drive.add(link, folder).also {
                    if (it.taskId.isBlank() && it.fileId.isBlank()) {
                        throw ImportProblem("网盘未返回任务或文件，请核对后重试")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@map LinkSubmission(link, SubmissionStatus.FAILED, e)
            }
            withContext(NonCancellable) { recordSubmission(owner, link, made) }
            LinkSubmission(link, SubmissionStatus.ADDED)
        }
        Submitted(outcomes)
    }

    private suspend fun recordSubmission(owner: String, link: String, made: AddedTask) = turn.withLock {
        val current = owner == account
        val records = if (current) jobs else readJobs(owner).toMutableList()
        // PikPak 可能返回已有的任务或文件，只整理同一份云端内容一次。
        val recorded = if (current) copies.values else records
        if (recorded.any {
            it.state != JobState.FAILED && it.state != JobState.STOPPED &&
                ((made.taskId.isNotEmpty() && it.taskId == made.taskId) ||
                    (made.fileId.isNotEmpty() && it.fileId == made.fileId))
        }) return@withLock
        val time = now()
        val key = importLinkKey(link)
        val suffix = if (key == link) "-${records.size}" else key.takeLast(8)
        val baseId = time.toString(36) + suffix
        var id = baseId
        var serial = 2
        while (records.any { it.id == id }) id = "$baseId-${serial++}"
        val job = ImportJob(id, link, time / 1000, name = made.name.ifEmpty { importLinkName(link) }, taskId = made.taskId, fileId = made.fileId)
        if (made.taskId.isEmpty()) job.state = JobState.ORGANIZING
        records.add(0, job)
        if (current) save(job) else writeJobs(owner, records)
    }

    /** 看一遍进度，下好的整理。出错的隔一会儿再试，不往外抛（除了取消）。 */
    suspend fun tick() {
        // 正在做的那一轮会做到，不用排着再来一轮
        if (!ticking.tryLock()) return
        try {
            round()
        } finally {
            ticking.unlock()
        }
    }

    private suspend fun round() {
        val drive = turn.withLock { cloud(account) } ?: return
        val loading = turn.withLock { jobs.filter { it.state == JobState.DOWNLOADING } }
        if (loading.isNotEmpty()) {
            val states = try {
                drive.tasks(loading.map { it.taskId })
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyMap()
            }
            turn.withLock {
                loading.forEach { progress(it, states[it.taskId]) }
                save(*loading.toTypedArray())
            }
        }
        // 整理时又有新下好的、刚回答了的，接着做
        val done = mutableSetOf<String>()
        while (true) {
            val job = turn.withLock {
                jobs.firstOrNull { it.state == JobState.ORGANIZING && (it.stopRequested || now() >= it.nextTry) && it.id !in done }
                    ?.also { organizingId = it.id }
            } ?: break
            done += job.id
            try {
                organize(drive, job)
            } finally {
                withContext(NonCancellable) { turn.withLock { organizingId = null } }
            }
        }
    }

    private fun progress(job: ImportJob, task: TaskState?) {
        if (task == null) {
            if (now() / 1000 - job.created > DOWNLOAD_DAYS * 86400) fail(job, "找不到这个下载任务")
            return
        }
        if (task.name.isNotEmpty()) job.name = task.name
        if (task.fileId.isNotEmpty()) job.fileId = task.fileId
        job.progress = task.progress
        job.message = task.message
        when {
            task.phase == TaskPhase.COMPLETE -> {
                job.state = JobState.ORGANIZING
                notSaved(task.message)?.let { if (it !in job.report.confirm) job.report.confirm += it }
            }
            task.phase == TaskPhase.ERROR -> fail(job, task.message.ifEmpty { "PikPak 没下成" })
            now() / 1000 - job.created > DOWNLOAD_DAYS * 86400 -> fail(job, "$DOWNLOAD_DAYS 天还没下完")
        }
    }

    private fun fail(job: ImportJob, why: String) {
        job.state = JobState.FAILED
        job.message = why
    }

    private suspend fun organize(drive: ImportCloud, job: ImportJob) {
        try {
            turn.withLock { if (job.stopRequested && job.pending.isEmpty()) throw StopOrganization() }
            val table = rules()
            if (table == null) {
                turn.withLock {
                    if (job.stopRequested) return@withLock markStopped(job)
                    val waiting = "已保存到网盘，等待整理规则"
                    if (job.message != waiting) {
                        job.message = waiting
                        save(job)
                    }
                }
                return
            }
            ImportOrganizer(drive, ImportRules(table), similar, verifiedCode = verifiedCode, beforeBatch = {
                turn.withLock { if (job.stopRequested) throw StopOrganization() }
            }) { turn.withLock { save(it) } }.run(job)
            turn.withLock {
                job.state = JobState.DONE
                job.stopRequested = false
                job.message = ""
                job.question = null
                save(job)
            }
            onPlaced()
        } catch (e: CancellationException) {
            throw e
        } catch (_: StopOrganization) {
            turn.withLock { markStopped(job) }
            if (job.report.placed.isNotEmpty()) onPlaced()
        } catch (e: AskUser) {
            turn.withLock {
                if (job.stopRequested) return@withLock markStopped(job)
                job.state = JobState.ASKING
                job.question = e.question
                save(job)
            }
        } catch (e: Exception) {
            turn.withLock {
                if (job.stopRequested) return@withLock markStopped(job)
                job.errors++
                job.message = (e as? ImportProblem)?.message ?: (e as? ViewOnlyException)?.errorDescription ?: "整理时出错，稍后再试"
                if (job.errors >= ERROR_LIMIT) job.state = JobState.FAILED
                job.nextTry = now() + 60_000L * (1L shl (job.errors - 1).coerceIn(0, 4))
                save(job)
            }
        }
    }

    private class StopOrganization : Exception()

    suspend fun stop(jobId: String) {
        val owner = turn.withLock {
            val job = jobs.firstOrNull { it.id == jobId } ?: return
            if (job.state != JobState.DOWNLOADING) {
                stopOrganization(job)
                return
            }
            account
        }
        ticking.withLock {
            val (job, drive) = turn.withLock {
                if (owner != account) return
                val job = jobs.firstOrNull { it.id == jobId } ?: return
                if (job.state != JobState.DOWNLOADING) {
                    stopOrganization(job)
                    return
                }
                job to (cloud(owner) ?: throw ImportProblem("没有登录"))
            }
            drive.stop(job.taskId)
            withContext(NonCancellable) { turn.withLock { markStopped(job) } }
        }
    }

    /** 拿着 [turn] 时调用。正在整理时用上一个已存的快照，等当前步骤结算。 */
    private suspend fun stopOrganization(job: ImportJob) {
        if (job.state != JobState.ORGANIZING && job.state != JobState.ASKING) return
        if (job.id != organizingId) {
            markStopped(job)
            return
        }
        job.stopRequested = true
        val snapshot = copyOf(copies.getValue(job.id)).also { it.stopRequested = true }
        copies[job.id] = snapshot
        publish()
        writeJobs(account, shown.value)
    }

    private suspend fun markStopped(job: ImportJob) {
        job.state = JobState.STOPPED
        job.stopRequested = false
        job.question = null
        job.message = ""
        save(job)
    }

    suspend fun answer(jobId: String, answer: Answer) = turn.withLock {
        val job = jobs.firstOrNull { it.id == jobId } ?: return@withLock
        val asked = job.question ?: return@withLock
        job.answers[asked.videoId] = answer
        job.question = null
        job.state = JobState.ORGANIZING
        job.nextTry = 0
        save(job)
    }

    /** 失败的再来一次：下好了的从没做完的那一步接着整理，没下好的重新看进度。 */
    suspend fun retry(jobId: String) = turn.withLock {
        val job = jobs.firstOrNull { it.id == jobId && it.state == JobState.FAILED } ?: return@withLock
        job.errors = 0
        job.nextTry = 0
        job.message = ""
        job.state = if (job.taskId.isEmpty() || job.progress >= 100) JobState.ORGANIZING else JobState.DOWNLOADING
        save(job)
    }

    /** 从列表里去掉。不动网盘里的东西。 */
    suspend fun forget(jobId: String) = turn.withLock {
        if (jobs.removeAll { it.id == jobId && it.state in setOf(JobState.DONE, JobState.FAILED, JobState.STOPPED) }) {
            copies -= jobId
            save()
        }
    }

    /** 记下这几个变了的，存起来。拿着 [turn] 时叫；正在整理的任务只由整理它的那边叫。 */
    private suspend fun save(vararg changed: ImportJob) {
        changed.forEach { copies[it.id] = copyOf(it) }
        publish()
        writeJobs(account, shown.value)
    }

    private suspend fun readJobs(owner: String): List<ImportJob> =
        store.read(key(owner))?.let { runCatching { JSON.decodeFromString(LIST, it) }.getOrNull() }.orEmpty()

    private suspend fun writeJobs(owner: String, records: List<ImportJob>) {
        if (owner.isNotEmpty()) store.write(key(owner), JSON.encodeToString(LIST, records.take(KEPT)))
    }

    private fun publish() {
        shown.value = jobs.mapNotNull { copies[it.id] }
    }

    private fun copyOf(job: ImportJob): ImportJob = JSON.decodeFromString(ImportJob.serializer(), JSON.encodeToString(ImportJob.serializer(), job))

    companion object {
        private const val DOWNLOAD_DAYS = 7
        private const val ERROR_LIMIT = 5
        private const val KEPT = 100
        private val LIST = ListSerializer(ImportJob.serializer())
        private val JSON = Json { ignoreUnknownKeys = true }
        private val NOT_SAVED = Regex("not saved|未保存|保存失败", RegexOption.IGNORE_CASE)
        private val AMOUNT = Regex("([0-9.]+)\\s*([KMGT]?)B\\b", RegexOption.IGNORE_CASE)

        internal fun key(account: String) = "imports-${accountKey(account)}.json"

        /** PikPak 说有内容没存成：要提醒的话；没有、或少得不用提为 null。 */
        internal fun notSaved(message: String): String? {
            if (!NOT_SAVED.containsMatchIn(message)) return null
            val m = AMOUNT.find(message)
            val value = m?.groupValues?.get(1)?.toDoubleOrNull()
            if (m == null || value == null) return "PikPak 说有内容没存成：$message"
            var bytes: Double = value
            repeat(" KMGT".indexOf(m.groupValues[2].uppercase().ifEmpty { " " })) { bytes *= 1024 }
            return if (bytes < 20_000_000) null else "PikPak 说有 ${ImportOrganizer.sizeText(bytes.toLong())} 没存成，可能不全"
        }
    }
}
