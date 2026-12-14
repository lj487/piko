package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.*
import dev.piko.shared.viewer.imports.JobState
import kotlinx.serialization.json.Json

@Serializable
data class CarouselPreferences(
    val automatic: Boolean = true, val pauseOnHover: Boolean = true,
    val wheel: Boolean = true, val drag: Boolean = true,
    val dots: Boolean = true, val arrows: Boolean = true,
    val seconds: Int = 5, val animation: String = "水平滑动",
)

@Serializable
data class TaskPreferences(
    val carousel: CarouselPreferences = CarouselPreferences(),
    val mode: String = "精简显示", val expanded: Set<String> = emptySet(),
    val duration: Boolean = true, val paths: Boolean = false, val errors: Boolean = true,
    val autoExpand: Boolean = true, val columns: Int = 0,
    val modules: List<String> = listOf("精选", "继续观看", "最近入库", "最近更新人物", "随机发现", "常看人物", "收藏"),
    val hidden: Set<String> = emptySet(),
    val badges: Boolean = true,
    val pairedPortraits: Boolean = false,
    val featuredTheme: FeaturedTheme = FeaturedTheme.SYSTEM,
    val hiddenPicks: Set<String> = emptySet(),
    val library: LibraryFilters = LibraryFilters(),
    val homeFilter: VideoFilter = VideoFilter.ALL,
)

enum class Operation(val page: String, val title: String, val guide: String) {
    SCAN("library", "片库扫描", "读取索引，核对网盘目录，分类并匹配资料。开启自动生成后才会写入索引。"),
    INDEX("index", "人物索引", "读取云端版本并生成本地草稿。审核同名冲突后，上传并核验云端版本。"),
    ORGANIZE("library", "文件整理", "先预览移动和改名计划。确认后保存恢复记录，逐项执行并核对结果。恢复前请勿手动移动文件。"),
    DUPLICATES("library", "重复检查", "比较文件指纹和番号，列出保留项及待确认文件。检查本身不会移走文件。"),
    IMPORT("library", "链接导入", "提交下载，识别完成的文件，按规则归档。遇到版本冲突时等待选择。"),
    SUBTITLES("index", "字幕处理", "按索引关联字幕。可在播放时选择可用字幕，索引没有提供的语言和下载信息不会推测。"),
    PICTURES("images", "视频封面", "复用已有图片或抽帧生成候选，保存至本机，再按同步状态上传并更新映射。"),
    PORTRAIT("images", "手动选择头像", "从候选中选择头像并在本机保存。有特征数据时同时保留样脸，云端同步进度单独显示。"),
    FACES("metadata", "人物头像", "检查模型和样脸，识别并匹配候选。手动指定的头像优先。"),
    SYNC("sync", "云端同步", "读取处理批次，合并有效记录。读取和写入分别记录，未通过校验的批次不会采用。"),
    JASNA("service", "Jasna 协作", "由电脑下载、处理、上传并核验替换。这里展示最近收到的快照，查看记录不会向电脑发出指令。"),
    PLUGIN("tools", "插件执行", "预览操作并核实授权，确认目录没有变化后执行。插件变更后需重新授权。"),
    WARM("tools", "文件保活", "按文件编号逐项检查可用性，分别统计冷文件和检查失败项。"),
}

enum class StepState(val label: String) {
    WAIT("○ 等待"), ACTIVE("● 进行中"), DONE("✓ 已完成"), SKIP("↷ 跳过"), FAILED("! 失败"),
    CANCEL("× 已取消"), PARTIAL("△ 部分完成"), INFO("· 记录"), OFFLINE("○ 最近状态");
    val error get() = this == FAILED || this == PARTIAL
}

private val privateField = Regex("""(?i)(authorization|bearer\s|cookie|token|password|passwd|secret|signature|api[-_ ]?key|(?:密码|令牌|密钥|凭据)\s*[:：=]|[?&](?:sign|key|auth)=)""")
private val links = Regex("""(?i)(?:[a-z][a-z0-9+.-]*://|magnet:\?|www\.)\S+|\beyJ[\w-]+\.[\w-]+\.[\w-]+""")
fun publicTaskText(value: String): String = if (privateField.containsMatchIn(value)) "已隐藏敏感内容"
    else links.replace(value, "[链接已隐藏]")

@Serializable
data class TaskLine(val text: String, val state: StepState = StepState.INFO, val path: String = "", val reason: String = "",
                    val start: Long = 0, val end: Long = 0) {
    internal fun clean() = copy(text = publicTaskText(text), path = publicTaskText(path), reason = publicTaskText(reason))
    fun display(prefs: TaskPreferences, time: Long): String = buildString {
        append(state.label).append("  ").append(text)
        if (prefs.duration && start > 0 && (end > 0 || state == StepState.ACTIVE)) {
            val seconds = (((end.takeIf { it > 0 } ?: time) - start) / 1000).coerceAtLeast(0)
            append("  ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}")
        }
        if (path.isNotBlank()) append("\n").append(if (prefs.paths) path else path.lines().joinToString("\n") { it.substringAfterLast('/').substringAfterLast('\\') })
        if (prefs.errors && reason.isNotBlank()) append("\n").append(reason)
    }
}

const val TASK_PAGE = 200
@Serializable
data class TaskHeader(val id: String, val summary: TaskLine, val count: Int, val failures: List<Int>, val stamp: Long)
data class TaskRun(val header: TaskHeader, internal val pages: List<List<TaskLine>> = emptyList())

private data class Ledger(val account: String = "", val runs: Map<Operation, TaskRun> = emptyMap())

/** Append in bounded chunks. Only completed snapshots publish a disk manifest, after all pages are written. */
class ViewerTasks internal constructor(private val kept: PikoCacheStore, private val scope: CoroutineScope,
                                       private val now: () -> Long, private val owner: () -> String?) {
    private val ledger = MutableStateFlow(Ledger())
    val runs = ledger.map { if (it.account == owner()) it.runs else emptyMap() }.distinctUntilChanged()
    fun current(): Map<Operation, TaskRun> = ledger.value.let { if (it.account == owner()) it.runs else emptyMap() }
    private val disk = Mutex()
    private var observers: Job? = null
    private fun key(account: String, op: Operation) = "task-${accountKey(account)}-${op.name}"
    private fun pageKey(key: String, h: TaskHeader, i: Int) = "$key-${h.id}-$i.json"

    internal suspend fun open(account: String) {
        if (ledger.value.account == account) return
        observers?.cancelAndJoin()
        observers = null
        ledger.value = Ledger()
        val loaded = disk.withLock {
            Operation.entries.mapNotNull { op ->
                val header = readHeader(key(account, op)) ?: return@mapNotNull null
                op to TaskRun(header)
            }.toMap()
        }
        ledger.value = Ledger(account, loaded)
    }

    internal fun observe(account: String, work: ViewerWork, people: PeopleStore) {
        if (observers?.isActive == true) return
        observers = scope.launch(Dispatchers.Default) {
            launch { observeProgress(account, work) }
            people.state.map { it.index }.distinctUntilChanged().collect { index ->
                if (index == null || index !== people.indexFor(account)) return@collect
                val ids = index.subtitled ?: return@collect
                val rows = ids.mapNotNull { id -> index.files[id]?.let { TaskLine("索引已关联", StepState.INFO, it.name) } }
                record(account, Operation.SUBTITLES, TaskLine("索引字幕 ${ids.size} 部 · 可查看 ${rows.size} 部 · 未提供下载分步记录"), rows = rows)
            }
        }
    }

    private suspend fun readHeader(key: String): TaskHeader? = try {
        kept.read("$key.json")?.let {
            val header = Json.decodeFromString<TaskHeader>(it)
            require(header.count > 0 && header.failures.all { i -> i in 0 until header.count })
            require(header.id.toLongOrNull(16) != null)
            header.copy(summary = header.summary.clean())
        }
    } catch (e: CancellationException) { throw e } catch (_: Exception) {
        TaskHeader("missing", TaskLine("历史记录不可用，无法还原步骤", StepState.OFFLINE), 0, emptyList(), 0)
    }

    suspend fun page(op: Operation, run: TaskRun, index: Int): List<TaskLine>? = withContext(Dispatchers.Default) {
        val current = ledger.value
        if (current.account != owner() || current.runs[op]?.header?.id != run.header.id) return@withContext null
        val rows = run.pages.getOrNull(index) ?: try {
            kept.read(pageKey(key(current.account, op), run.header, index))?.let { Json.decodeFromString<List<TaskLine>>(it).map(TaskLine::clean) }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        rows?.takeIf { current.account == owner() && ledger.value.runs[op]?.header?.id == run.header.id }
    }

    internal suspend fun remote(account: String, result: JasnaTaskList?) {
        val snapshots = result?.snapshots.orEmpty()
        if (snapshots.isEmpty()) {
            val old = ledger.value.takeIf { it.account == account }?.runs?.get(Operation.JASNA)
            val rows = if (old == null) emptyList() else buildList<TaskLine> {
                repeat((old.header.count + TASK_PAGE - 1) / TASK_PAGE) { i ->
                    addAll(page(Operation.JASNA, old, i) ?: return)
                }
            }.dropLast(1)
            record(account, Operation.JASNA, TaskLine(if (result == null || result.unreadable > 0) "无法读取电脑状态" else "未收到新快照",
                StepState.OFFLINE), rows = rows, stamp = old?.header?.stamp ?: 0L)
            return
        }
        val rows = snapshots.flatMapIndexed { n, snapshot ->
            snapshot.rows.mapIndexed { i, row ->
                val stage = when (row.stage) {
                    "download" -> "下载"
                    "render" -> "处理"
                    "upload" -> "上传"
                    "reconcile" -> "核验替换"
                    "done" -> "完成"
                    else -> row.stage
                }
                val progress = row.done?.let { " $it" + (row.total?.let { total -> " / $total" } ?: "") }.orEmpty()
                TaskLine("批次 ${n + 1} · 第 ${i + 1} 项 · $stage$progress · ${row.state}", when (row.state) {
                    "done" -> StepState.DONE
                    "active" -> StepState.ACTIVE
                    "failed" -> StepState.FAILED
                    else -> StepState.WAIT
                })
            }
        }
        record(account, Operation.JASNA, TaskLine("电脑回传 ${rows.size} 项 · 未读取 ${result?.unreadable} · 省略 ${result?.omitted}",
            if (rows.any { it.state.error } || result?.unreadable != 0) StepState.PARTIAL else StepState.INFO),
            rows = rows, stamp = snapshots.maxOf { it.updatedAt })
    }

    internal fun scanFiles(account: String, files: List<Pair<CatalogRow, String>>) {
        val current = ledger.value.runs[Operation.SCAN]?.header?.summary ?: return
        if (current.state != StepState.ACTIVE) return
        val lines = files.map { (row, path) -> TaskLine("目录中发现影片", path = "$path/${row.name}") }
        record(account, Operation.SCAN, TaskLine("已读取目录 · ${lines.size} 部", StepState.INFO),
            rows = lines, append = true, finishPrevious = true)
    }

    internal fun record(account: String, op: Operation, line: TaskLine, fresh: Boolean = false,
                        rows: List<TaskLine>? = null, stamp: Long = now(), finishPrevious: Boolean = false, persist: Boolean = true, append: Boolean = false) {
        if (account.isBlank() || account != owner()) return
        val safe = line.clean()
        val batch = rows?.map { it.clean() }
        val id = kotlin.random.Random.nextLong().toString(16)
        val next = ledger.updateAndGet { old ->
            if (old.account != account) return@updateAndGet old
            val prior = old.runs[op]?.takeIf { !fresh && (batch == null || append) && it.pages.isNotEmpty() }
            val last = prior?.header?.summary
            val t = now()
            val entry = if (!persist && op == Operation.ORGANIZE) TaskLine("整理中 · ${safe.text}", StepState.ACTIVE, start = t)
                else safe.copy(start = if (safe.state == StepState.ACTIVE && op != Operation.JASNA) t else safe.start)
            var pages = prior?.pages.orEmpty()
            if (op == Operation.ORGANIZE && prior != null && last?.state == StepState.ACTIVE && prior.header.count > 1) {
                pages = pages.dropLast(1) + listOf(pages.last().dropLast(1))
            } else if ((finishPrevious || op == Operation.ORGANIZE) && last?.state == StepState.ACTIVE) {
                val state = when {
                    entry.state == StepState.ACTIVE && op !in listOf(Operation.SCAN, Operation.INDEX, Operation.ORGANIZE) -> StepState.INFO
                    entry.state == StepState.ACTIVE || entry.state == StepState.DONE || (op == Operation.SCAN && entry.state == StepState.INFO) -> StepState.DONE
                    else -> entry.state
                }
                pages = pages.dropLast(1) + listOf(pages.last().dropLast(1) + last.copy(end = t, state = state))
            }
            val tail = pages.lastOrNull().orEmpty()
            val count = if (pages.isEmpty()) 0 else (pages.size - 1) * TASK_PAGE + tail.size
            val failures = prior?.header?.failures.orEmpty().toMutableList()
            if ((finishPrevious || op == Operation.ORGANIZE && prior?.header?.count == 1) && last?.state == StepState.ACTIVE && entry.state.error) failures.add(count - 1)
            val added = if (!persist && op == Operation.ORGANIZE) listOf(safe, entry) else batch.orEmpty() + entry
            added.forEachIndexed { i, item -> if (item.state.error) failures.add(count + i) }
            pages = pages.dropLast(if (pages.isEmpty()) 0 else 1) + (tail + added).chunked(TASK_PAGE)
            // A new disk generation never overwrites pages referenced by the previous manifest.
            val runId = prior?.header?.takeIf { it.summary.state == StepState.ACTIVE }?.id ?: id
            val header = TaskHeader(runId, entry, count + added.size, failures, stamp)
            old.copy(runs = old.runs + (op to TaskRun(header, pages)))
        }
        if (!persist || next.account != account || safe.state == StepState.ACTIVE) return
        val run = next.runs[op] ?: return
        scope.launch(Dispatchers.Default) {
            disk.withLock {
                if (ledger.value.runs[op] !== run) return@withLock
                val key = key(account, op)
                val previous = readHeader(key)
                val h = run.header
                try {
                    run.pages.forEachIndexed { i, lines -> kept.write(pageKey(key, h, i), Json.encodeToString(lines)) }
                    kept.write("$key.json", Json.encodeToString(h))
                    if (previous != null && previous.id != h.id)
                        repeat((previous.count + TASK_PAGE - 1) / TASK_PAGE) { kept.delete(pageKey(key, previous, it)) }
                } catch (e: CancellationException) { throw e } catch (_: Exception) {
                    ledger.update { state ->
                        if (state.runs[op] !== run) state else state.copy(runs = state.runs + (op to run.copy(
                            header = h.copy(summary = h.summary.copy(text = h.summary.text + "（历史保存异常）")))))
                    }
                }
            }
        }
    }
}

private suspend fun ViewerTasks.observeProgress(account: String, work: ViewerWork) = coroutineScope {
    fun status(running: Boolean, failed: Int, done: Int) = when {
        running -> StepState.ACTIVE
        failed > 0 && done > 0 -> StepState.PARTIAL
        failed > 0 -> StepState.FAILED
        else -> StepState.INFO
    }
    fun <T> watch(op: Operation, source: StateFlow<T>, snapshot: (T) -> TaskLine?) = launch {
        var active = false
        source.collect { value ->
            val line = snapshot(value) ?: return@collect
            record(account, op, line, fresh = !active, finishPrevious = active)
            active = line.state == StepState.ACTIVE
        }
    }
    watch(Operation.FACES, work.faces.state) { s ->
        if (s == FaceProgress()) null else TaskLine("样脸 ${s.known} · 检查 ${s.checked} · 匹配 ${s.found} · 未匹配 ${s.unmatched} · 失败 ${s.failed}" +
            if (s.missing) " · 缺少样脸或模型" else "", status(s.running, s.failed, s.checked - s.failed), reason = s.why)
    }
    watch(Operation.PICTURES, work.pictures.state) { s ->
        if (s == PictureProgress()) null else TaskLine("${s.stage} 复用 ${s.reused} · 生成 ${s.generated} · 保存封面 ${s.savedPosters} / 头像 ${s.savedHeads} · 待上传 ${s.pendingUpload} · 待索引 ${s.pendingIndex} · 失败 ${s.failed}",
            status(s.running, s.failed, s.made), reason = s.why)
    }
    watch(Operation.SYNC, work.processingStatus) { s ->
        val error = listOf(s.readError, s.writeError).filter { it.isNotBlank() }.joinToString("\n")
        if (s == ProcessingOverview()) null else TaskLine((if (s.reading) "读取" else if (s.writing) "写入" else "同步记录") +
            " · 批次 ${s.batches} · 无效 ${s.invalidBatches} · 封面 ${s.posters} · 头像 ${s.heads} · 指纹 ${s.fingerprints}",
            status(s.busy, s.invalidBatches + if (error.isBlank()) 0 else 1, s.batches), reason = error)
    }
    watch(Operation.WARM, work.warm.state) { state ->
        val r = state.record
        when {
            r.started > 0 -> TaskLine("已检查 ${r.checked}" + (if (r.total > 0) " / ${r.total}" else "") + " · 冷文件 ${r.cold} · 失败 ${r.failed}",
                if (state.running) StepState.ACTIVE else StepState.WAIT)
            r.finished > 0 -> TaskLine("检查 ${r.lastChecked} · 冷文件 ${r.lastCold} · 失败 ${r.lastFailed}",
                if (r.lastFailed == 0) StepState.DONE else status(false, r.lastFailed, r.lastChecked - r.lastFailed))
            else -> null
        }
    }
    launch {
        work.copies.duplicates.collect { s ->
            if (s == DuplicateProgress()) return@collect
            val lines = buildList<TaskLine> {
                s.report?.same?.forEach { group ->
                    add(TaskLine("相同内容 · 保留", path = group.keep.where))
                    group.extra.forEach { add(TaskLine("相同内容 · 关联字幕 ${it.subtitles.size}", path = it.where)) }
                }
                s.report?.unclear?.forEach { group ->
                    group.copies.forEach { add(TaskLine("同番号 ${group.code}", StepState.WAIT, it.where)) }
                }
            }
            record(account, Operation.DUPLICATES, TaskLine("相同 ${s.report?.same?.size ?: 0} 组 · 待确认 ${s.report?.unclear?.size ?: 0} 组 · 已移走 ${s.moved} · 剩余 ${s.left}",
                status(s.busy, if (s.problem == null) 0 else 1, s.moved), reason = s.problem.orEmpty()), rows = lines)
        }
    }
    launch {
        work.imports.flow.collect { jobs ->
            if (jobs.isEmpty()) return@collect
            val lines = buildList<TaskLine> {
                jobs.forEachIndexed { i, job ->
                    val (stage, state) = when (job.state) {
                        JobState.DOWNLOADING -> "下载 ${job.progress}%" to StepState.ACTIVE
                        JobState.ORGANIZING -> "识别归档" to StepState.ACTIVE
                        JobState.ASKING -> "等待选择" to StepState.WAIT
                        JobState.DONE -> "归档" to StepState.DONE
                        JobState.FAILED -> "导入" to StepState.FAILED
                        JobState.STOPPED -> "停止" to StepState.CANCEL
                    }
                    add(TaskLine("${i + 1} · $stage ${job.name}", state, reason = job.message))
                    val r = job.report
                    r.placed.forEach { add(TaskLine("已归档 ${it.name}", StepState.DONE, it.dest)) }
                    r.replaced.forEach { add(TaskLine("替换", StepState.DONE, (it.old + it.new).joinToString("\n"))) }
                    r.dups.forEach { add(TaskLine("重复文件", StepState.SKIP, it.name)) }
                    r.kept.forEach { add(TaskLine("保留旧版", StepState.SKIP, it.name)) }
                    r.extras.forEach { add(TaskLine("附带文件", StepState.SKIP, it.name)) }
                }
            }
            val failed = jobs.count { it.state == JobState.FAILED }
            val done = jobs.count { it.state == JobState.DONE }
            val state = when {
                lines.any { it.state == StepState.ACTIVE } -> StepState.ACTIVE
                failed > 0 -> status(false, failed, done)
                lines.any { it.state == StepState.WAIT } -> StepState.WAIT
                done == jobs.size -> StepState.DONE
                else -> StepState.CANCEL
            }
            record(account, Operation.IMPORT, TaskLine("共 ${jobs.size} 项 · 完成 $done · 失败 $failed · 跳过 ${lines.count { it.state == StepState.SKIP }}", state), rows = lines)
        }
    }
}
