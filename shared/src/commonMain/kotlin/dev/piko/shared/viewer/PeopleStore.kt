package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.log.PikoLog
import io.github.nihildigit.pikpak.FileStat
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

/** 人物墙要显示的东西。[index] 为 null 是还没有任何能显示的。 */
class PeopleState(
    /** 显示用的：网盘里的索引，加上电脑还没读到的手动改动。 */
    val index: PeopleIndex? = null,
    /** 这一份索引的文件名；按文件夹列的为空串。 */
    val fileName: String = "",
    /** 上一次从网盘核对的时间，毫秒；只是从手机上读出来的为 0。 */
    val checkedAt: Long = 0,
    val refreshing: Boolean = false,
    val problem: LoadProblem? = null,
    /** 网盘里的索引原样。 */
    internal val plain: PeopleIndex? = index,
)

/**
 * 人物索引：先给手机上存着的旧的，再在后台看网盘有没有新的；没网时照样能看旧的。
 * 索引原文存在缓存目录，系统清掉就重新下。一个人的视频列表看过也存一份。
 */
class PeopleStore(
    private val cache: PikoCacheStore,
    private val now: () -> Long,
    /** 读网盘：参数是手机上那一份的文件名，没有新的返回 null。 */
    private val load: suspend (knownFile: String) -> LoadedPeople?,
    private val videos: suspend (Person) -> List<FileStat>,
    /** 按文件 ID 取文件，没了的不在结果里。 */
    private val files: suspend (List<String>) -> List<FileStat> = { emptyList() },
    private val onProblem: (LoadProblem) -> Unit = {},
) {
    private val states = MutableStateFlow(PeopleState())
    private val covers = MutableStateFlow<Map<String, String>>(emptyMap())
    /** 改显示的东西时拿着，很快放开；去网盘取的时候不拿，不然删了一个视频要等索引下完才不列。 */
    private val turn = Mutex()

    /** 一次只取一份。 */
    private val loading = Mutex()
    private var account: String? = null
    internal fun indexFor(owner: String) = state.value.index.takeIf { account == owner }
    private var coversFor: PeopleIndex? = null
    private var pending: List<PeopleEdit> = emptyList()
    private var gone: Set<String> = emptySet()
    private var grow: (PeopleIndex) -> PeopleIndex = { it }
    private var displayOnly: (PeopleIndex) -> PeopleIndex = { it }
    private val checkedVideos = mutableMapOf<String, Long>()

    private fun shown(plain: PeopleIndex?, fileName: String, checkedAt: Long, refreshing: Boolean = false, problem: LoadProblem? = null) =
        PeopleState(plain?.let(grow)?.let(displayOnly)?.with(pending)?.without(gone), fileName, checkedAt, refreshing, problem, plain)

    /** 索引写成以后新来的视频加上去显示。[local] 只作用于显示，不进手机写回网盘的索引。 */
    suspend fun grow(local: (PeopleIndex) -> PeopleIndex = { it }, how: (PeopleIndex) -> PeopleIndex) = turn.withLock {
        grow = how
        displayOnly = local
        states.value = states.value.run { shown(plain, fileName, checkedAt, refreshing, problem) }
    }

    /** 电脑还没读到的改动变了：照着重新显示。 */
    suspend fun edited(edits: List<PeopleEdit>) = turn.withLock {
        if (edits == pending) return@withLock
        pending = edits
        states.value = states.value.run { shown(plain, fileName, checkedAt, refreshing, problem) }
    }

    /** 已经移到“_待删除”的视频：不再列。 */
    suspend fun dropped(ids: Set<String>) = turn.withLock {
        if (ids == gone) return@withLock
        gone = ids
        states.value = states.value.run { shown(plain, fileName, checkedAt, refreshing, problem) }
    }

    val state: StateFlow<PeopleState> = states.asStateFlow()

    /** 读到的那份加上手机补的（新视频、移走的、头像海报），不算还没交给电脑的改动：手机写回网盘用。 */
    suspend fun grown(): PeopleIndex? = turn.withLock { states.value.plain?.takeIf { !it.fromFolders }?.let(grow) }

    /** 读到的那份索引的原文；按文件夹列的、还没有的为 null。 */
    suspend fun baseText(): String? = account?.let { cache.read(indexKey(it)) }?.substringAfter('\n', "")?.ifEmpty { null }

    /** 没有头像的人物先用最新一个视频的画面：视频文件 ID → 缩略图地址。 */
    val coverLinks: StateFlow<Map<String, String>> = covers.asStateFlow()

    /** 打开人物页时叫一次。[force] 是用户要求刷新；不然十分钟内核对过就不再去。 */
    suspend fun open(account: String, force: Boolean = false, loader: suspend (String) -> LoadedPeople? = load) = loading.withLock {
        val before = begin(account, force) ?: return@withLock
        try {
            // After a failed read, matching the filename alone does not prove recovery.
            val reuse = !force && before.problem == null && before.index?.fromFolders == false
            val loaded = loader(if (reuse) before.fileName else "")
            // 已经有索引时，不让“网盘里暂时没有”或“读不懂”把它换成文件夹
            val keep = loaded == null || (loaded.raw == null && before.index != null && !before.index.fromFolders)
            turn.withLock {
                if (!keep && loaded.raw != null && loaded.index.cloudManaged) {
                    grow = { it }
                    displayOnly = { it }
                }
                states.value = if (keep) {
                    shown(before.plain, before.fileName, now(), problem = loaded?.problem)
                } else {
                    shown(loaded.index, loaded.fileName, now(), problem = loaded.problem)
                }
            }
            if (!keep && loaded.raw != null) save(account, loaded.fileName, loaded.raw)
            loaded?.problem?.takeIf { it != LoadProblem.NO_INDEX }?.let(onProblem)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { turn.withLock { states.value = shown(before.plain, before.fileName, before.checkedAt, problem = before.problem) } }
            throw e
        } catch (e: Exception) {
            val problem = problemOf(e)
            PikoLog.w("ViewerPeople", "Index refresh failed code=${problem.code} cached=${before.index != null} " +
                "error=${e::class.simpleName} cause=${e.cause?.let { it::class.simpleName }}")
            onProblem(problem)
            turn.withLock { states.value = shown(before.plain, before.fileName, before.checkedAt, problem = problem) }
        }
    }

    /** Restore once before background services start. A cache hit never advances checkedAt. */
    internal suspend fun preload(account: String, edits: List<PeopleEdit>, hidden: Set<String>) {
        if (this.account == account) return
        loading.withLock {
            turn.withLock {
                if (this.account != account) {
                    pending = edits
                    gone = hidden
                    restore(account)
                }
            }
        }
    }

    /** Called with both loading and turn held. Never expose the preceding account during IO. */
    private suspend fun restore(owner: String) {
        account = null
        states.value = PeopleState()
        covers.value = emptyMap()
        coversFor = null
        checkedVideos.clear()
        grow = { it }
        displayOnly = { it }
        val local = try {
            cached(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PikoLog.w("ViewerPeople", "Local index unavailable: ${e::class.simpleName}")
            null
        }
        account = owner
        if (local != null) states.value = local
        try {
            covers.value = cache.read(coversKey(owner))?.let(::parseCovers).orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PikoLog.w("ViewerPeople", "Local cover cache unavailable: ${e::class.simpleName}")
        }
    }

    /** 换账号、先给手机上存着的；刚核对过不用再去的为 null。 */
    private suspend fun begin(account: String, force: Boolean): PeopleState? = turn.withLock {
        if (account != this.account) restore(account)
        val known = states.value
        if (!force && known.problem?.retryIndexRead != true && known.index != null &&
            known.checkedAt > 0 && now() - known.checkedAt in 0 until FRESH
        ) return@withLock null
        states.value = shown(known.plain, known.fileName, known.checkedAt, refreshing = true)
        known
    }

    /** 给没有头像的人物找画面。认识的不再问，一次索引只做一遍；问不到就先没有画面。 */
    suspend fun loadCovers() {
        val index = states.value.index ?: return
        val owner = account ?: return
        if (coversFor === index || index.fromFolders) return
        // 索引里写着指纹的，封面地址直接拼得出来，不用问
        val wanted = index.people.asSequence().filter { person ->
            person.avatarHash.isBlank() && person.videoIds.none { !index.posters[it].isNullOrBlank() }
        }
            .mapNotNull { it.videoIds.firstOrNull() }
            .filter { it !in index.posters && it !in index.files }.distinct().toList()
        val known = covers.value
        val missing = wanted.filter { it !in known }
        try {
            val found = mutableMapOf<String, String>()
            var failed: Exception? = null
            for (batch in missing.chunked(COVER_BATCH)) {
                try {
                    files(batch).filter { it.thumbnailLink.isNotBlank() }.associateTo(found) { it.id to it.thumbnailLink }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed = e                          // 这一批没问到，别的批照样用
                }
            }
            if (owner != account) return
            if (failed == null) coversFor = index else onProblem(problemOf(failed))
            if (failed != null && found.isEmpty()) return
            if (missing.isEmpty() && known.size == wanted.size) return
            val now = wanted.mapNotNull { id -> (found[id] ?: known[id])?.let { id to it } }.toMap()
            covers.value = now
            cache.write(coversKey(owner), coversText(now))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onProblem(problemOf(e))
        }
    }

    /** 手机上存着的这个人的视频，没有为 null。已经不归这个人的不列。 */
    suspend fun savedVideos(person: Person): List<FileStat>? =
        cache.read(videosKey(person))?.let { text -> runCatching { Json.decodeFromString(FILES, text) }.getOrNull() }
            ?.filter { person.folderId != null || it.id in person.videoIds }

    /** 不问网盘就能摆出来的：索引里写着的，没有就用手机上存着的。都没有为 null。 */
    suspend fun knownVideos(person: Person): List<FileStat>? {
        val index = states.value.index
        val listed = if (person.folderId != null) emptyList() else person.videoIds.mapNotNull { index?.file(it) }
        return listed.ifEmpty { null } ?: savedVideos(person)
    }

    /** 索引里都写着、刚去核对过的，不用再问。 */
    fun needsCheck(person: Person): Boolean {
        val snapshot = states.value
        val index = snapshot.index
        val listed = person.folderId == null && person.videoIds.all { index?.files?.containsKey(it) == true }
        // Published indexes are refreshed by generation on the people page.
        if (listed && (index?.cloudManaged == true || peopleGeneration(snapshot.fileName) != null)) return false
        return !listed || now() - (checkedVideos[person.id] ?: 0) >= FRESH
    }

    suspend fun freshVideos(person: Person): List<FileStat> {
        val files = videos(person)
        checkedVideos[person.id] = now()
        try {
            cache.write(videosKey(person), Json.encodeToString(FILES, files))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 存不下不影响看
        }
        return files
    }

    private fun videosKey(person: Person) = "videos-${accountKey(account.orEmpty())}-${accountKey(person.id)}.json"

    private suspend fun cached(account: String): PeopleState? {
        val text = cache.read(indexKey(account)) ?: return null
        val fileName = text.substringBefore('\n')
        val index = parsePeopleIndex(text.substringAfter('\n', "")) ?: return null
        return shown(index, fileName, 0)
    }

    private suspend fun save(account: String, fileName: String, raw: String) {
        try {
            cache.write(indexKey(account), "$fileName\n$raw")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 存不下就下次再下载
        }
    }

    companion object {
        private const val FRESH = 10 * 60_000L
        private const val COVER_BATCH = 100
        private val FILES = ListSerializer(FileStat.serializer())

        internal fun indexKey(account: String) = "people-${accountKey(account)}.txt"
        internal fun coversKey(account: String) = "covers-${accountKey(account)}.txt"
    }
}

/** 一行一个：文件 ID、空格、地址。 */
internal fun coversText(covers: Map<String, String>): String = covers.entries.joinToString("\n") { "${it.key} ${it.value}" }

internal fun parseCovers(text: String): Map<String, String> = text.lineSequence()
    .map { it.substringBefore(' ') to it.substringAfter(' ', "") }
    .filter { (id, link) -> id.isNotBlank() && link.startsWith("https://") }
    .toMap()
