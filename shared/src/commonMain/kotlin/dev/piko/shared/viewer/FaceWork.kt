package dev.piko.shared.viewer

import dev.piko.shared.viewer.faces.FACES_FOLDER
import dev.piko.shared.viewer.faces.FaceBook
import dev.piko.shared.viewer.faces.FaceFiles
import dev.piko.shared.viewer.faces.FaceKit
import dev.piko.shared.viewer.faces.FaceReader
import dev.piko.shared.viewer.faces.peopleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/** 认脸做到哪了。[model] 是模型下了几成（0 到 100），没下为 0，好了是 100；[known] 是认识几个人。 */
data class FaceProgress(
    val known: Int = 0,
    val model: Int = 0,
    val waiting: Int = 0,
    val checked: Int = 0,
    val found: Int = 0,
    val running: Boolean = false,
    /** 网盘里还没有样脸和模型。 */
    val missing: Boolean = false,
    val unmatched: Int = 0,
    val failed: Int = 0,
    val why: String = "",
)

/** 手机上选定的样脸。 */
@Serializable
internal data class SavedSample(val name: String, val vector: List<Float>)

@Serializable
internal data class SavedFace(
    val at: Long,
    /** 认出的人物 id。 */
    val people: List<String> = emptyList(),
    /** 告诉过电脑了。 */
    val sent: Boolean = false,
    /** 没看成：取不到画面。 */
    val failed: Boolean = false,
    /** 文件 ID → 已提交的人物 ID；旧版 sent 仅表示曾提交过一份，不能代表新的文件 ID。 */
    val delivered: Map<String, Set<String>> = emptyMap(),
)

/** 认脸：电脑没认过的新视频在手机上看几张画面，和已知人物的样脸比。 */
class FaceWork internal constructor(
    private val context: WorkContext,
    private val kit: FaceKit?,
    private val picker: ViewerFiles?,
    private val wantsFaces: () -> Boolean,
    /** 新来的、已经知道是谁的视频。 */
    private val fresh: () -> List<FreshVideo>,
    /** 认出来了新的。 */
    private val onFound: suspend () -> Unit,
) {
    private val faceState = MutableStateFlow(FaceProgress())
    val state: StateFlow<FaceProgress> = faceState.asStateFlow()
    val canRecognise: Boolean get() = kit != null && context.tools != null
    val canPickModels: Boolean get() = canRecognise && picker != null
    private val seen = KeptState(context.kept, MapSerializer(String.serializer(), SavedFace.serializer()), emptyMap(), "faces")
    private val looking = Mutex()
    private val recognising = Mutex()
    private var there: FaceFiles? = null
    private var book: FaceBook? = null
    private var bookName = ""
    private var lookedAt = 0L

    /** [again] 时以前没看成的都再看。 */
    /** 在换头像里选定的那张脸：人物 id → 名字和向量。电脑的样脸里没有这个人时用它认，只在这台手机上。 */
    private val samples = KeptState(context.kept, MapSerializer(String.serializer(), SavedSample.serializer()), emptyMap(), "samples")

    private fun extraSamples(): Map<String, Pair<String, FloatArray>> = samples.value.mapValues { (_, sample) -> sample.name to sample.vector.toFloatArray() }

    /** 记下选定的头像当这个人的样脸。 */
    fun remember(person: String, name: String, vector: FloatArray) {
        context.scope.launch { samples.change { it + (person to SavedSample(name, vector.toList())) } }
    }

    internal suspend fun open(account: String, again: Boolean) {
        samples.open(account)
        seen.open(account) { known ->
            val normalized = normalizeProcessedKeys(known) { a, b ->
                when {
                    a.failed != b.failed -> if (a.failed) b else a
                    else -> if (a.at >= b.at) a else b
                }
            }
            if (again) normalized.filterValues { !it.failed } else normalized
        }
        faceState.value = FaceProgress()
        recount()
        there = null
        book = null
        bookName = ""
        lookedAt = 0
    }

    private fun recount() {
        val records = seen.value.values
        faceState.update { it.copy(
            checked = records.count { r -> !r.failed },
            found = records.count { r -> !r.failed && r.people.isNotEmpty() },
            unmatched = records.count { r -> !r.failed && r.people.isEmpty() },
            failed = records.count { r -> r.failed },
        ) }
    }

    internal fun processingRecords(): List<ProcessingRecord> = seen.value.filterValues { !it.failed }.map { (key, result) ->
        ProcessingRecord("face", key, result.people)
    }

    /** 现在就做，不等充电。 */
    fun now() {
        context.scope.launch { ViewerBusy.holding { recognise(asked = true) } }
    }

    /** 电脑没认过的新视频：连 Wi-Fi、在充电、手机不烫时看几个。认出来的先在手机上显示，再告诉电脑。 */
    suspend fun recognise(asked: Boolean = false, most: Int = 5) {
        val kit = kit ?: return
        val tools = context.tools ?: return
        val owner = context.owner ?: return
        if (!wantsFaces() || !recognising.tryLock()) return
        fun go() = context.owner == owner && wantsFaces() && tools.onWifi && (asked || tools.resting)
        faceState.update { it.copy(running = true, why = "") }
        try {
            val index = context.people.state.value.plain?.takeIf { !it.fromFolders } ?: return
            val view = context.catalog.view(owner)
            if (!context.processing.refresh(owner)) return
            context.processing.publish(owner, processingRecords())
            // 已有处理结果的同步不依赖模型或样脸文件。
            if (go()) tell(index, view, owner)
            val files = files(asked) ?: return
            val book = (book ?: return).withSamples(extraSamples())
            val todo = strangers(index, view, book)
            faceState.update { it.copy(known = book.people.size, waiting = todo.size, missing = false) }
            recount()
            if (todo.isEmpty() || !go()) return
            if (kit.has(files)) faceState.update { it.copy(model = 100) } else if (!fetch(kit, files, ::go)) return
            if (!kit.has(files) || !go()) return
            var reader: FaceReader? = null
            var learned = false
            for (row in todo.take(most)) {
                if (!go()) break
                val read = reader ?: kit.open(files).also { reader = it }
                val found = tools.opened(row.id, { context.link(row.id) }) { url -> tools.peopleIn(url, read, book, ::go) }
                if (!go()) break
                learned = learned || !found.isNullOrEmpty()
                val key = processedVideoKey(row.hash) ?: continue
                if (!seen.changeFor(owner) { it + (key to SavedFace(context.now(), found.orEmpty().map { known -> known.id }.distinct(), failed = found == null)) }) break
                if (found != null) context.processing.publish(owner, listOf(ProcessingRecord("face", key, found.map { it.id }.distinct())))
                faceState.update { it.copy(waiting = (it.waiting - 1).coerceAtLeast(0)) }
                recount()
            }
            if (learned) {
                if (context.owner == owner) {
                    tell(index, context.catalog.view(owner), owner)
                    onFound()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.note(e)
            faceState.update { it.copy(why = context.reason(e)) }
        } finally {
            recount()
            faceState.update { it.copy(running = false) }
            recognising.unlock()
        }
    }

    /** 从手机的“文件”里挑模型来装：和网盘里的是同一份，大小和指纹都要对得上。返回说给人听的话；没挑为 null。 */
    suspend fun installModels(onBusy: (Boolean) -> Unit = {}): String? {
        val kit = kit ?: return null
        val picked = picker?.pick().orEmpty()
        if (picked.isEmpty()) return null
        onBusy(true)
        return try {
            withContext(Dispatchers.Default) {
                val wanted = files(asked = true) ?: return@withContext "电脑还没把样脸放到网盘，装了也用不上"
                val done = picked.mapNotNull { kit.install(it, wanted) }.distinctBy { it.id }
                val left = wanted.models.filter { !kit.has(it) }
                if (left.isEmpty()) {
                    kit.tidy(wanted)
                    faceState.update { it.copy(model = 100) }
                }
                when {
                    left.isEmpty() -> "装好了"
                    done.isEmpty() -> "不是要的文件：要 ${left.joinToString("、") { it.name }}，内容也要一样"
                    else -> "装了 ${done.joinToString("、") { it.name }}，还差 ${left.joinToString("、") { it.name }}"
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.reason(e)
        } finally {
            picker?.drop(picked)
            onBusy(false)
        }
    }

    private suspend fun fetch(kit: FaceKit, files: FaceFiles, go: () -> Boolean): Boolean {
        val total = files.models.sumOf { it.sizeBytes }
        var before = 0L
        for (file in files.models) {
            val done = kit.download(file, { context.link(file.id) }, go) { got -> faceState.update { it.copy(model = ((before + got) * 99 / total).toInt()) } }
            if (!done) return false
            before += file.sizeBytes
        }
        kit.tidy(files)
        faceState.update { it.copy(model = 100) }
        return true
    }

    /** 网盘里的样脸和模型；一天看一次有没有新的。 */
    private suspend fun files(asked: Boolean): FaceFiles? = looking.withLock {
        there?.takeIf { book != null && context.now() - lookedAt < if (asked) ASKED_FRESH else FACES_FRESH }?.let { return@withLock it }
        val files = context.shelf.files(FACES_FOLDER)?.let { FaceFiles.of(it) }
        if (files == null) {
            faceState.update { it.copy(missing = true) }
            return@withLock null
        }
        val revision = "${files.book.id}:${files.book.name}:${files.book.hash}:${files.book.sizeBytes}"
        if (revision != bookName || book == null) {
            book = FaceBook.parse(context.shelf.read(files.book))
            bookName = revision
        }
        there = files
        lookedAt = context.now()
        files.takeIf { book != null }
    }

    /** 装好了的模型；没装、网盘里没有为 null。 */
    internal suspend fun reader(): FaceReader? {
        val kit = kit ?: return null
        return files(asked = false)?.takeIf { kit.has(it) }?.let { kit.open(it) }
    }

    /** 电脑写的样脸；网盘里还没有为 null。 */
    internal suspend fun book(): FaceBook? = files(asked = false)?.let { book }?.withSamples(extraSamples())

    /** 认出来的：视频指纹 → 人物 id。 */
    internal fun recognised(hash: String): List<String> {
        val key = processedVideoKey(hash) ?: return emptyList()
        return seen.value[key]?.people?.takeIf { it.isNotEmpty() } ?: context.processing.get("face", key)?.values.orEmpty()
    }

    /** 电脑没认过、也不知道是谁的视频，新的在前。看过的不再看，没看成的过几天再试。 */
    private fun strangers(index: PeopleIndex, view: CatalogView, book: FaceBook): List<CatalogRow> {
        val known = fresh().filter { it.people.isNotEmpty() || it.identifiedPeople.isNotEmpty() }.mapTo(HashSet()) { it.row.id }
        return view.videos.filter { (row, path) ->
            val key = processedVideoKey(row.hash) ?: return@filter false
            row.created.take(10) >= book.since && row.id !in known && index.withVideo(row.id) == null && personOfFolder(path) == null &&
                context.processing.get("face", key) == null && shouldProcessFace(seen.value[key], context.now(), FACE_RETRY)
        }.map { it.first }.sortedByDescending { it.created }.distinctBy { processedVideoKey(it.hash) }
    }

    /** 认出来的告诉电脑，电脑写进索引以后别的设备也看得到。电脑上的程序还不会读就先只在手机上显示。 */
    private suspend fun tell(index: PeopleIndex, view: CatalogView, owner: String) {
        if (!index.can(EditKind.FACE)) return
        for ((row, _) in view.videos) {
            if (context.owner != owner) return
            val key = processedVideoKey(row.hash) ?: continue
            val mine = seen.value[key]?.takeIf { !it.failed && it.people.isNotEmpty() } ?: continue
            // 不覆盖电脑索引里已有的人工或元数据分类。
            if (index.withVideo(row.id) != null) continue
            for (person in pendingFacePeople(mine, row.id)) {
                if (context.owner != owner) return
                context.send(PeopleEdit(context.editId(), context.now() / 1000, EditKind.FACE, person = person, video = row.id))
                if (!seen.changeFor(owner) { records ->
                    val current = records[key] ?: mine
                    records + (key to current.copy(sent = true, delivered = current.delivered + (row.id to (current.delivered[row.id].orEmpty() + person))))
                }) return
            }
        }
    }

    private companion object {
        const val ASKED_FRESH = 10 * 60_000L
        const val FACES_FRESH = 24L * 3600 * 1000
        const val FACE_RETRY = 5L * 24 * 3600 * 1000
    }
}

/** 手机认出来的：加到那些人下面。索引里已经有主的不动，不认识的人不加。 */
internal fun PeopleIndex.recognised(found: List<Pair<CatalogRow, List<String>>>): PeopleIndex {
    val more = mutableMapOf<String, MutableList<CatalogRow>>()
    for ((row, ids) in found) if (withVideo(row.id) == null) ids.filter { person(it) != null }.forEach { more.getOrPut(it) { mutableListOf() } += row }
    if (more.isEmpty() || fromFolders) return this
    val shown = people.map { person ->
        val videos = more[person.id]?.sortedByDescending { it.created } ?: return@map person
        // 第一个是封面，电脑挑过的不换
        person.changed(videoIds = (person.videoIds.take(1) + videos.map { it.id } + person.videoIds.drop(1)).distinct(), latest = maxOf(person.latest, videos.first().created))
    }
    return changed(people = shown, files = files + more.values.flatten().filter { it.id !in files }.associate { it.id to IndexedVideo(it.name, it.size, it.created, it.hash) })
}
