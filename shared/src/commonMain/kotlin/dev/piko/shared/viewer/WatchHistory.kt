package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 看过的一个视频。[person] 是从哪个人物页点开的，不是从人物页点开的为空串。 */
data class Watched(
    val fileId: String,
    val name: String,
    /** 最后一次看到这里的时间，毫秒。 */
    val at: Long,
    val position: Long,
    val duration: Long,
    val person: String = "",
) {
    /** 看到了头：看过九成半，长片剩不到一分钟也算。 */
    val finished: Boolean get() = duration > 0 && (position >= duration * 0.95 || (duration > 600_000 && duration - position <= 60_000))
    val progress: Float get() = if (duration <= 0) 0f else (position.toFloat() / duration).coerceIn(0f, 1f)

    /** 值得接着看：开了一分钟以上、没看完。 */
    val resumable: Boolean get() = !finished && position >= 60_000
}

/**
 * 观看记录，只在这台手机上：不上传、不同步、不写日志。最多 [MAX] 条，老的丢掉。
 * 按账号分开存，换账号时 [open] 一次。
 */
class WatchHistory(private val store: PikoCacheStore, private val scope: CoroutineScope, private val now: () -> Long) {
    private val entries = MutableStateFlow<List<Watched>>(emptyList())
    private val saving = Mutex()
    private var account = ""
    private var context = "" to emptySet<String>()
    private var savedAt = 0L

    /** 新的在前。 */
    val flow: StateFlow<List<Watched>> = entries.asStateFlow()

    suspend fun open(account: String) {
        if (account == this.account) return
        val loaded = store.read(key(account))?.let(::parseHistory).orEmpty()
        this.account = account
        entries.value = loaded
    }

    /** 从这个人物页开始放：接下来看的要是在这些视频里，就记成是这个人的。 */
    fun playingFrom(person: String, fileIds: Collection<String>) {
        context = person to fileIds.toSet()
    }

    /** 看到了哪。[last] 是暂停、退出、看完：马上存；平时十秒存一次。 */
    fun record(fileId: String, name: String, position: Long, duration: Long, last: Boolean) {
        if (account.isEmpty() || fileId.isBlank() || duration <= 0 || position < MIN_POSITION) return
        val time = now()
        val person = context.first.takeIf { fileId in context.second }.orEmpty()
        entries.update { list ->
            (listOf(Watched(fileId, name, time, position, duration, person)) + list.filter { it.fileId != fileId }).take(MAX)
        }
        if (last || time - savedAt >= SAVE_EVERY) {
            savedAt = time
            save()
        }
    }

    fun forget(fileId: String) {
        entries.update { list -> list.filter { it.fileId != fileId } }
        save()
    }

    fun clear() {
        entries.value = emptyList()
        save()
    }

    private fun save() {
        val target = account
        if (target.isEmpty()) return
        scope.launch {
            saving.withLock {
                if (target != account) return@withLock
                try {
                    store.write(key(target), historyText(entries.value))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 存不进去就下次再存，不影响播放
                }
            }
        }
    }

    companion object {
        const val MAX = 300
        private const val MIN_POSITION = 5_000L
        private const val SAVE_EVERY = 10_000L

        internal fun key(account: String) = "history-${accountKey(account)}.json"
    }
}

/** 存在文件名里的账号代号：看不出是哪个账号。 */
internal fun accountKey(account: String): String =
    account.fold(-3750763034362895579L) { hash, c -> (hash xor c.code.toLong()) * 1099511628211L }.toULong().toString(16)

internal fun historyText(entries: List<Watched>): String = buildJsonObject {
    put("version", 1)
    put(
        "items",
        buildJsonArray {
            entries.forEach {
                add(
                    buildJsonObject {
                        put("id", it.fileId)
                        put("name", it.name)
                        put("at", it.at)
                        put("position", it.position)
                        put("duration", it.duration)
                        if (it.person.isNotEmpty()) put("person", it.person)
                    },
                )
            }
        },
    )
}.toString()

internal fun parseHistory(text: String): List<Watched> {
    val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return emptyList()
    return (root["items"] as? JsonArray).orEmpty().mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        fun text(key: String) = (item[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        fun number(key: String) = (item[key] as? JsonPrimitive)?.content?.toLongOrNull()
        val id = text("id")
        val at = number("at") ?: return@mapNotNull null
        val position = number("position") ?: return@mapNotNull null
        val duration = number("duration") ?: return@mapNotNull null
        if (id.isBlank() || position < 0 || duration <= 0) null else Watched(id, text("name"), at, position, duration, text("person"))
    }.distinctBy { it.fileId }.sortedByDescending { it.at }.take(WatchHistory.MAX)
}
