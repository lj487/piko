package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 在这台手机上移到“_待删除”、索引还没来得及更新的视频：先不列。存在应用私有目录，按账号分开。 */
class GoneVideos(private val store: PikoCacheStore, private val now: () -> Long) {
    private val entries = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val turn = Mutex()
    private var account = ""

    val flow: StateFlow<Map<String, Long>> = entries.asStateFlow()

    suspend fun open(account: String) = turn.withLock {
        if (account == this.account) return@withLock
        val loaded = store.read(key(account))?.let(::parseGone).orEmpty()
        this.account = account
        entries.value = loaded.filterValues { now() - it < KEEP }
    }

    suspend fun add(ids: Collection<String>) = turn.withLock {
        if (ids.isEmpty()) return@withLock
        entries.value = entries.value + ids.associateWith { now() }
        save()
    }

    /** 索引里已经没有的不用再记；太久的也不记：文件可能又移回来了。 */
    suspend fun settle(index: PeopleIndex) = turn.withLock {
        val left = entries.value.filter { (id, at) -> now() - at < KEEP && (index.withVideo(id) != null || id in index.recent) }
        if (left.size == entries.value.size) return@withLock
        entries.value = left
        save()
    }

    private suspend fun save() {
        if (account.isEmpty()) return
        try {
            store.write(key(account), entries.value.entries.joinToString("\n") { "${it.key} ${it.value}" })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 存不下只是重开应用以后先多列几个
        }
    }

    companion object {
        private const val KEEP = 3L * 24 * 3600 * 1000
        internal fun key(account: String) = "gone-${accountKey(account)}.txt"
    }
}

internal fun parseGone(text: String): Map<String, Long> = text.lineSequence().mapNotNull { line ->
    val id = line.substringBefore(' ')
    val at = line.substringAfter(' ', "").toLongOrNull()
    if (id.isBlank() || at == null) null else id to at
}.toMap()
