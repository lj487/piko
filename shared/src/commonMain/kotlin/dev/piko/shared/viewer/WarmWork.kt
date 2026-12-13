package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.plugins.ViewerTuning
import io.github.nihildigit.pikpak.ApiRequestPriority
import io.github.nihildigit.pikpak.FileReactivatingException
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.batchGetFileDetails
import io.github.nihildigit.pikpak.streamRangeFromUrl
import io.github.nihildigit.pikpak.withApiPriority
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/*
 * 唤醒长期没看的视频（用户 2026-12-03：长期没打开的播放要等很久，要一键查、定期查、打开人物页就唤醒）。
 *
 * PikPak 把长期没访问的文件转成归档存储，下载地址回的头里带 `X-Xos-Storage-Class: archive`，
 * SDK 遇到就抛 FileReactivatingException。唤醒是对下载地址发一次不带 Range 的 GET（SDK 的
 * FileReactivationCoordinator 就是这样做的），之后网盘自己恢复，播放时要等的就少了。
 * 这里每个视频取一次下载地址（一百个一批）、读 1 字节；冷的发一次唤醒就接着查下一个，不等它醒。
 * 只读不写，不经过只看闸门。多久会变冷、醒了能热多久没有实测，查完一轮记下冷了几个，以后照这个调间隔。
 */

/** 查一个视频的结果。 */
enum class Warmth { WARM, COLD, FAILED }

/** 查冷热的办法；测试换成假的。 */
internal interface WarmProbe {
    /** 这些视频现取的下载地址；取不到的（删了、没有链接）不在里面。 */
    suspend fun links(ids: List<String>): Map<String, String>

    /** 读 1 字节：热的是 [Warmth.WARM]；冷的发一次唤醒，是 [Warmth.COLD]；别的错是 [Warmth.FAILED]。 */
    suspend fun check(url: String): Warmth
}

internal class PikPakWarmProbe(private val drive: () -> PikPakClient) : WarmProbe {
    override suspend fun links(ids: List<String>): Map<String, String> = withApiPriority(ApiRequestPriority.BACKGROUND) {
        // FETCH 不带转码列表，比 PLAY 省；下载地址照样有
        drive().batchGetFileDetails(ids, usage = "FETCH").mapNotNull { detail -> detail.downloadUrl?.let { detail.id to it } }.toMap()
    }

    override suspend fun check(url: String): Warmth {
        val client = drive()
        return try {
            val read = withTimeoutOrNull(PROBE_MS) { client.streamRangeFromUrl(url, 0, 1) { } }
            if (read == null) Warmth.FAILED else Warmth.WARM
        } catch (_: FileReactivatingException) {
            wake(client, url)
            Warmth.COLD
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Warmth.FAILED
        }
    }

    /** 不带 Range 的 GET。冷的回的还是“冷”（SDK 抛 FileReactivatingException）；已经醒了的回 200，SDK 当错，正文不读。 */
    private suspend fun wake(client: PikPakClient, url: String) {
        try {
            withTimeoutOrNull(PROBE_MS) {
                client.streamRangeFromUrl(url, 0, null, configure = { headers.remove(HttpHeaders.Range) }) { }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 发出去了就行
        }
    }

    private companion object {
        const val PROBE_MS = 20_000L
    }
}

/** 一轮的进度和上一轮的结果；存在手机上，查到一半被系统挂起，下次接着查。 */
@Serializable
data class WarmRecord(
    /** 这一轮什么时候开始的；0 是没在查。 */
    val started: Long = 0,
    /** 这一轮查到哪个编号（按编号排着查）。 */
    val after: String = "",
    val total: Int = 0,
    val checked: Int = 0,
    val cold: Int = 0,
    val failed: Int = 0,
    /** 上一轮什么时候查完、查了几个、冷了几个、没查成几个。 */
    val finished: Long = 0,
    val lastChecked: Int = 0,
    val lastCold: Int = 0,
    val lastFailed: Int = 0,
)

data class WarmState(val running: Boolean = false, val record: WarmRecord = WarmRecord())

/** 查片库里哪些视频冷了，冷的提前唤醒（见文件头）。[videos] 给登录着的账号片库里所有视频的编号；没登录为 null。 */
class WarmWork internal constructor(
    kept: PikoCacheStore,
    private val now: () -> Long,
    private val videos: suspend () -> List<String>?,
    private val probe: WarmProbe,
) {
    private val saved = KeptState(kept, WarmRecord.serializer(), WarmRecord(), "warm")
    private val states = MutableStateFlow(WarmState())
    val state: StateFlow<WarmState> = states.asStateFlow()
    private val round = Mutex()
    private val person = Mutex()

    /** 什么时候查过，只在内存里：人物页不重复查。 */
    private val seen = HashMap<String, Long>()
    private val seenLock = Mutex()

    suspend fun open(account: String) {
        saved.open(account)
        seenLock.withLock { seen.clear() }
        states.value = WarmState(round.isLocked, saved.value)
    }

    /** 把整个片库查一遍：有一轮没查完就接着查，没有就从头开一轮。[go] 返回 false 就先停，下次接着。 */
    suspend fun all(go: () -> Boolean = { true }) {
        if (!round.tryLock()) return
        try {
            val ids = videos()?.sorted() ?: return
            if (ids.isEmpty()) return
            if (saved.value.started == 0L) {
                saved.change { WarmRecord(started = now(), total = ids.size, finished = it.finished, lastChecked = it.lastChecked, lastCold = it.lastCold, lastFailed = it.lastFailed) }
            }
            states.value = WarmState(true, saved.value)
            val after = saved.value.after
            for (batch in ids.filter { it > after }.chunked(BATCH)) {
                if (!go()) return
                val got = run(batch)
                // 一批全没查成多半是断网：不往前走，下次从这里接着
                if (got.values.all { it == Warmth.FAILED }) return
                saved.change { record ->
                    record.copy(
                        after = batch.last(),
                        total = ids.size,
                        checked = record.checked + got.size,
                        cold = record.cold + got.values.count { it == Warmth.COLD },
                        failed = record.failed + got.values.count { it == Warmth.FAILED },
                    )
                }
                states.value = WarmState(true, saved.value)
            }
            saved.change { it.copy(started = 0, after = "", finished = now(), lastChecked = it.checked, lastCold = it.cold, lastFailed = it.failed) }
            val done = saved.value
            PikoLog.i(TAG, "Warm round done: ${done.lastChecked} checked, ${done.lastCold} cold, ${done.lastFailed} failed")
        } finally {
            round.unlock()
            states.value = WarmState(false, saved.value)
        }
    }

    /** 充电连 Wi-Fi 时：有一轮没查完就接着查；上一轮查完满一周就再来一轮。 */
    suspend fun periodic(go: () -> Boolean) {
        val record = saved.value
        if (record.started == 0L && record.finished > 0 && now() - record.finished < ViewerTuning.config.warmEveryDays * DAY) return
        all(go)
    }

    /** 打开人物页：这个人的视频先查，设置的小时数以内查过的不再查。别的人物页正在查就不另开。 */
    suspend fun soon(ids: List<String>) {
        val at = now()
        val recheck = ViewerTuning.config.warmRecheckHours * HOUR
        val todo = seenLock.withLock { ids.distinct().filter { id -> seen[id]?.let { at - it < recheck } != true } }.take(ViewerTuning.config.warmPersonMost)
        if (todo.isEmpty() || !person.tryLock()) return
        try {
            var cold = 0
            for (batch in todo.chunked(BATCH)) cold += run(batch).values.count { it == Warmth.COLD }
            if (cold > 0) PikoLog.i(TAG, "Warm person: ${todo.size} checked, $cold cold")
        } finally {
            person.unlock()
        }
    }

    private suspend fun run(ids: List<String>): Map<String, Warmth> {
        val links = probe.links(ids)
        val gate = Semaphore(PARALLEL)
        val got = coroutineScope {
            ids.map { id -> async { id to (links[id]?.let { url -> gate.withPermit { probe.check(url) } } ?: Warmth.FAILED) } }.awaitAll().toMap()
        }
        val at = now()
        seenLock.withLock { got.forEach { (id, warmth) -> if (warmth != Warmth.FAILED) seen[id] = at } }
        return got
    }

    internal companion object {
        const val TAG = "ViewerWarm"
        const val BATCH = 100
        const val PARALLEL = 4
        const val HOUR = 3600_000L
        const val DAY = 24 * HOUR
    }
}
