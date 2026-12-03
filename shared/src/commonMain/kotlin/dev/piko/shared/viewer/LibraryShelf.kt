package dev.piko.shared.viewer

import dev.piko.shared.data.PikoDriveRepository
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.listFiles
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 网盘 `/_片库`：电脑和手机互相放东西的地方。
 *
 * 文件夹的 id 记十分钟，不用每次从根目录找起；列出来是空的（可能是删了重建的）就重新找一遍。
 */
internal class LibraryShelf(private val drive: () -> PikPakClient, private val repository: () -> PikoDriveRepository, private val now: () -> Long) {
    private val turn = Mutex()
    private var owner = ""
    private var foundAt = 0L
    private val ids = mutableMapOf<String, String>()

    /** `/_片库` 里的文件夹 [name]（空串是 `/_片库` 自己）的 id；没有、有重名为 null。 */
    suspend fun folder(name: String = ""): String? = turn.withLock { find(name) }

    /** `/_片库/<[name]>` 里的东西；文件夹不在为 null。 */
    suspend fun files(name: String = ""): List<FileStat>? = turn.withLock {
        val listed = find(name)?.let { drive().listFiles(it) }
        if (!listed.isNullOrEmpty()) return@withLock listed
        ids.clear()
        find(name)?.let { drive().listFiles(it) }
    }

    private suspend fun find(name: String): String? {
        val client = drive()
        if (owner != client.account || now() - foundAt >= FRESH) {
            ids.clear()
            owner = client.account
            foundAt = now()
        }
        ids[name]?.let { return it }
        val parent = if (name.isEmpty()) "" else find("") ?: return null
        val wanted = name.ifEmpty { LIBRARY_FOLDER }
        return client.listFiles(parent).singleOrNull { it.isFolder && !it.trashed && it.name == wanted }?.id?.also { ids[name] = it }
    }

    /** `/_片库` 里最新的一份 `<kind>-<时间>.json`。 */
    suspend fun newest(kind: String, most: Long): FileStat? {
        val name = Regex("$kind-[0-9]{8}-[0-9]{6}\\.json")
        return files()?.filter { !it.isFolder && !it.trashed && name.matches(it.name) && it.sizeBytes in 1..most }?.maxByOrNull { it.name }
    }

    suspend fun read(file: FileStat): String = repository().readBytes(file.id).getOrThrow().decodeToString()

    /** 一种文件最新的一份，读好了留着；十分钟内不再去看有没有更新的。 */
    inner class Latest<T : Any>(private val kind: String, private val most: Long, private val parse: (String) -> T?) {
        private val mine = Mutex()
        private var file = ""
        private var value: T? = null
        private var at = 0L

        /** 还没有为 null。[anyway] 时不管刚看过没有；读不懂用 [unreadable]。 */
        suspend fun get(anyway: Boolean = false, unreadable: () -> Nothing? = { null }): T? = mine.withLock {
            value?.takeIf { !anyway && now() - at < FRESH }?.let { return@withLock it }
            val newest = newest(kind, most) ?: return@withLock null
            if (newest.name != file || value == null) {
                value = parse(read(newest)) ?: return@withLock unreadable()
                file = newest.name
            }
            at = now()
            value
        }

        suspend fun forget() = mine.withLock {
            file = ""
            value = null
            at = 0
        }
    }

    private companion object {
        const val FRESH = 10 * 60_000L
    }
}
