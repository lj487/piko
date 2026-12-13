package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.viewer.imports.SUB_EXT
import dev.piko.shared.viewer.imports.VIDEO_EXT
import dev.piko.shared.viewer.imports.extOf
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.FileSyncVersionOutdatedException
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.consumeFileChanges
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 网盘里的一个文件夹、视频或字幕。 */
class CatalogRow(
    val id: String,
    val parent: String,
    val name: String,
    val isFolder: Boolean,
    val size: Long = 0,
    val hash: String = "",
    val created: String = "",
    val duration: Double = 0.0,
    val width: Int = 0,
    val height: Int = 0,
) {
    val isVideo: Boolean get() = !isFolder && extOf(name) in VIDEO_EXT
    val isSubtitle: Boolean get() = !isFolder && extOf(name) in SUB_EXT
}

/** 一份目录，读的时候不变。 */
class CatalogView(val rows: Map<String, CatalogRow>) {
    private val paths = mutableMapOf<String, String?>()

    /** 文件夹的路径，`/按人物/某人`；根目录是空串；不在树上（上级没了）为 null。 */
    fun pathOf(folderId: String): String? {
        if (folderId.isEmpty()) return ""
        if (folderId in paths) return paths[folderId]
        paths[folderId] = null                  // 万一绕成圈
        val row = rows[folderId]?.takeIf { it.isFolder } ?: return null
        return pathOf(row.parent)?.let { "$it/${row.name}" }.also { paths[folderId] = it }
    }

    /** 片库四个文件夹里的视频和它所在的文件夹；路上有 `_` 开头的不算。 */
    val videos: List<Pair<CatalogRow, String>> by lazy { inLibrary { it.isVideo } }
    val subtitles: List<Pair<CatalogRow, String>> by lazy { inLibrary { it.isSubtitle } }

    private fun inLibrary(wanted: (CatalogRow) -> Boolean): List<Pair<CatalogRow, String>> = rows.values.filter(wanted).mapNotNull { row ->
        val path = pathOf(row.parent) ?: return@mapNotNull null
        val parts = path.split('/').drop(1)
        if (row.name.startsWith("_") || parts.isEmpty() || parts[0] !in LIBRARY_ROOTS || parts.any { it.startsWith("_") }) null else row to path
    }
}

private val LIBRARY_ROOTS = setOf("按人物", "日本番号", "欧美片商", "其他")

/**
 * 全盘目录，只留文件夹、视频和字幕。[tree] 列全了就用它；还没列全时自己列一遍（一页五百个），以后只取变化，
 * 存在缓存目录，丢了就再列一遍。
 */
class DriveCatalog(
    private val cache: PikoCacheStore,
    private val now: () -> Long,
    /** 取 since 之后的变化，一页一页给，返回下次从哪里取。since 为空是整个列一遍。 */
    private val changes: suspend (since: String, onPage: suspend (List<FileStat>) -> Unit) -> String,
    private val tree: TreeSource? = null,
) {
    private val turn = Mutex()
    private var account = ""
    private var rows: Map<String, CatalogRow>? = null
    private var since = ""
    private var checkedAt = 0L
    private var treeVersion: String? = null
    private var treeRows: Map<String, CatalogRow>? = null
    private var read = false

    /** 最新的目录。[fresh] 以内核对过的不再去网盘；还没列过、又取不到时抛出来。 */
    internal suspend fun localView(owner: String): CatalogView? = turn.withLock {
        if (account == owner) (treeRows ?: rows)?.let(::CatalogView) else null
    }

    suspend fun view(account: String, fresh: Long = FRESH): CatalogView = turn.withLock {
        selectAccount(account)
        fromTree(account, fresh)?.let { return@withLock CatalogView(it) }
        if (!read) {
            read = true
            cache.read(key(account))?.let(::parseCatalog)?.let { (time, saved) ->
                since = time
                rows = saved
            }
        }
        val known = rows
        if (known == null || now() - checkedAt >= fresh) {
            try {
                update(known)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (known == null) throw e          // 有旧的就先用旧的
            }
        }
        CatalogView(rows.orEmpty())
    }

    /** Scheduled scans wait for the app's existing complete directory snapshot. */
    internal suspend fun completeTreeView(account: String): CatalogView? = turn.withLock {
        selectAccount(account)
        fromTree(account, fresh = 0, incrementalOnly = true)?.let(::CatalogView)
    }

    private fun selectAccount(account: String) {
        if (account == this.account) return
        this.account = account
        rows = null
        since = ""
        checkedAt = 0
        read = false
        treeVersion = null
        treeRows = null
    }

    private suspend fun fromTree(account: String, fresh: Long, incrementalOnly: Boolean = false): Map<String, CatalogRow>? {
        val source = tree ?: return null
        val version = source.sync(account, force = fresh <= 0, incrementalOnly = incrementalOnly) ?: return null
        treeRows?.takeIf { version == treeVersion && (incrementalOnly || it.isNotEmpty()) }?.let { return it }
        val found = withContext(Dispatchers.Default) { source.rows(account)?.associateBy { it.id } } ?: return null
        if (found.isEmpty() && !incrementalOnly) return null
        treeRows = found
        treeVersion = version
        // 自己那份不用了，不占内存
        rows = null
        since = ""
        read = false
        return found
    }

    private suspend fun update(known: Map<String, CatalogRow>?) {
        var next: String
        var found: MutableMap<String, CatalogRow>
        try {
            found = known?.toMutableMap() ?: mutableMapOf()
            next = changes(if (known == null) "" else since) { page -> apply(found, page) }
        } catch (_: FileSyncVersionOutdatedException) {
            found = mutableMapOf()
            next = changes("") { page -> apply(found, page) }
        }
        val changed = known == null || next != since
        rows = found
        since = next
        checkedAt = now()
        if (!changed) return
        try {
            cache.write(key(account), catalogText(next, found.values))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 存不下就下次再列
        }
    }

    private fun apply(found: MutableMap<String, CatalogRow>, page: List<FileStat>) {
        for (file in page) {
            val row = rowOf(file)
            if (file.trashed || !(row.isFolder || row.isVideo || row.isSubtitle)) found.remove(file.id) else found[file.id] = row
        }
    }

    companion object {
        private const val FRESH = 60_000L
        internal fun key(account: String) = "catalog-${accountKey(account)}.txt"

        fun of(client: () -> PikPakClient?, cache: PikoCacheStore, tree: TreeSource?, now: () -> Long) = DriveCatalog(cache, now, { since, onPage ->
            val drive = client() ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
            drive.consumeFileChanges(since) { onPage(it.files) }.syncTime
        }, tree)
    }
}

internal fun rowOf(file: FileStat): CatalogRow {
    fun number(key: String) = file.params[key]?.toDoubleOrNull() ?: 0.0
    return CatalogRow(file.id, file.parentId, file.name, file.isFolder, file.sizeBytes, file.hash.uppercase(), file.createdTime, number("duration"), number("width").toInt(), number("height").toInt())
}

private const val FIELD = '\u0001'

internal fun catalogText(since: String, rows: Collection<CatalogRow>): String = buildString {
    append("1").append(FIELD).append(since)
    for (r in rows) {
        append('\n')
        listOf(r.id, r.parent, r.name.map { if (it == FIELD || it == '\n' || it == '\r') ' ' else it }.joinToString(""), if (r.isFolder) "d" else "f", r.size, r.hash, r.created, r.duration, r.width, r.height)
            .joinTo(this, FIELD.toString())
    }
}

internal fun parseCatalog(text: String): Pair<String, Map<String, CatalogRow>>? {
    val lines = text.split('\n')
    val head = lines.first().split(FIELD)
    if (head.size != 2 || head[0] != "1" || head[1].isBlank()) return null
    val rows = mutableMapOf<String, CatalogRow>()
    for (line in lines.drop(1)) {
        val f = line.split(FIELD)
        if (f.size != 10) return null
        rows[f[0]] = CatalogRow(f[0], f[1], f[2], f[3] == "d", f[4].toLongOrNull() ?: return null, f[5], f[6], f[7].toDoubleOrNull() ?: 0.0, f[8].toIntOrNull() ?: 0, f[9].toIntOrNull() ?: 0)
    }
    return head[1] to rows
}
