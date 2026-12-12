package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex

enum class LibraryScanPhase { IDLE, RUNNING, WAITING_DIRECTORY, WAITING_INDEX, COMPLETED, FAILED }

enum class LibraryScanStage { READ_INDEX, SYNC_DIRECTORY, CLASSIFY, LOOKUP, WRITE_INDEX }

data class LibraryScanState(
    val phase: LibraryScanPhase = LibraryScanPhase.IDLE,
    val lastSuccess: Long? = null,
    internal val account: String = "",
    val stage: LibraryScanStage = LibraryScanStage.READ_INDEX,
    val stageTotal: Int = 4,
    val videoCount: Int? = null,
) {
    /** Completed stages, not elapsed time or processed file percentage. */
    val completedStages: Int get() = if (phase == LibraryScanPhase.COMPLETED) stageTotal else stage.ordinal.coerceAtMost(stageTotal)
}

/** Status and last successful run are local to the current account. */
internal class LibraryScan(private val store: PikoCacheStore, private val now: () -> Long) {
    var tasks: ViewerTasks? = null
    private val running = Mutex()
    private val state = MutableStateFlow(LibraryScanState())
    val flow = state.asStateFlow()

    suspend fun open(account: String) {
        if (state.value.account == account) return
        val saved = store.read(key(account))?.toLongOrNull()
        state.value = LibraryScanState(lastSuccess = saved, account = account)
    }

    suspend fun run(account: String, hours: Int, manual: Boolean, writeIndex: Boolean = false, scan: suspend () -> LibraryScanPhase) {
        if (!manual && (hours == 0 || hours !in LIBRARY_SCAN_HOURS)) return
        if (!running.tryLock()) return
        try {
            val current = state.value
            if (current.account != account) return
            if (!manual && current.lastSuccess?.let { now() - it in 0 until hours * 3_600_000L } == true) return
            state.update { if (it.account == account) it.copy(phase = LibraryScanPhase.RUNNING, stage = LibraryScanStage.READ_INDEX, stageTotal = if (writeIndex) 5 else 4, videoCount = null) else it }
            tasks?.record(account, Operation.SCAN, TaskLine("读取已有索引", StepState.ACTIVE), fresh = true)
            val result = scan()
            if (result == LibraryScanPhase.COMPLETED) {
                val completedAt = now()
                store.write(key(account), completedAt.toString())
                update(account, result, completedAt)
            } else {
                update(account, result)
            }
        } catch (e: CancellationException) {
            update(account, LibraryScanPhase.FAILED, cancelled = true)
            throw e
        } catch (_: Exception) {
            update(account, LibraryScanPhase.FAILED)
        } finally {
            running.unlock()
        }
    }

    fun report(account: String, stage: LibraryScanStage, videoCount: Int? = null) {
        val previous = state.value
        state.update {
            if (it.account == account && it.phase == LibraryScanPhase.RUNNING && stage.ordinal >= it.stage.ordinal && stage.ordinal < it.stageTotal)
                it.copy(stage = stage, videoCount = videoCount ?: it.videoCount)
            else it
        }
        val current = state.value
        if (previous != current && current.account == account) {
            val title = when (stage) {
                LibraryScanStage.READ_INDEX -> "读取已有索引"
                LibraryScanStage.SYNC_DIRECTORY -> "同步网盘目录"
                LibraryScanStage.CLASSIFY -> "分类影片"
                LibraryScanStage.LOOKUP -> "匹配人物资料"
                LibraryScanStage.WRITE_INDEX -> "生成索引"
            }
            tasks?.record(account, Operation.SCAN, TaskLine(title + (current.videoCount?.let { " · $it 部" } ?: ""),
                StepState.ACTIVE), finishPrevious = true)
        }
    }

    private fun update(account: String, phase: LibraryScanPhase, success: Long? = null, cancelled: Boolean = false) {
        val result = when {
            cancelled -> TaskLine("扫描已取消", StepState.CANCEL)
            phase == LibraryScanPhase.COMPLETED -> TaskLine("扫描完成" + (state.value.videoCount?.let { " · $it 部" } ?: ""), StepState.DONE)
            phase == LibraryScanPhase.WAITING_DIRECTORY -> TaskLine("等待完整目录", StepState.WAIT)
            phase == LibraryScanPhase.WAITING_INDEX -> TaskLine("等待人物索引", StepState.WAIT)
            else -> TaskLine("扫描未完成", StepState.FAILED)
        }
        tasks?.record(account, Operation.SCAN, result, finishPrevious = true)
        state.update { if (it.account == account) it.copy(phase = phase, lastSuccess = success ?: it.lastSuccess) else it }
    }

    private fun key(account: String) = "library-scan-${accountKey(account)}.txt"
}
