package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.ImportJob
import dev.piko.shared.viewer.imports.JobState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * 正在做、不想做一半就停的活：提交和整理导入、查重的移动、删除、做海报、认脸。
 * 离开应用时有活在做，入口向系统多要一点时间，做完就还。
 */
object ViewerBusy {
    private val count = MutableStateFlow(0)

    /** 有几样在做。 */
    val working: StateFlow<Int> = count.asStateFlow()

    /** 先登记，再交给后台线程，避免提交任务后立即关窗时看见空闲。 */
    internal fun launch(scope: CoroutineScope, block: suspend () -> Unit) =
        scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            holding {
                yield()
                block()
            }
        }

    suspend fun <T> holding(block: suspend () -> T): T {
        count.update { it + 1 }
        try {
            return block()
        } finally {
            count.update { it - 1 }
        }
    }
}

/** 做完了说一声，由入口实现。只在应用不在前台时显示；锁屏上也看得到，所以不写片名、人名。 */
interface ViewerNotices {
    fun say(title: String, body: String)

    /** 问能不能发通知；[done] 说答应了没有。 */
    fun ask(done: (Boolean) -> Unit)
}

/** 导入有了要说的：整理好了、要人选、没做成。[before] 是上一次看到的样子，刚打开时为 null，不说。 */
internal fun importNotices(before: Map<String, JobState>?, now: List<ImportJob>): List<Pair<String, String>> {
    if (before == null) return emptyList()
    fun changedTo(state: JobState) = now.count { it.state == state && before[it.id] != null && before[it.id] != state }
    return listOfNotNull(
        changedTo(JobState.DONE).takeIf { it > 0 }?.let { "导入整理好了" to "$it 个已经放进库里" },
        changedTo(JobState.ASKING).takeIf { it > 0 }?.let { "导入要你选" to "有 $it 个和库里的同一集分不出留哪个，打开应用选" },
        changedTo(JobState.FAILED).takeIf { it > 0 }?.let { "导入没做成" to "有 $it 个没做成，打开应用看原因" },
    )
}
