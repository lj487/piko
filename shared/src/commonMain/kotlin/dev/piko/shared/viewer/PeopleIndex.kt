package dev.piko.shared.viewer

import dev.piko.data.repository.isPlayableVideo
import dev.piko.shared.data.PikoDriveRepository
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.batchGetFiles
import io.github.nihildigit.pikpak.listFiles
import io.github.nihildigit.pikpak.videoThumbnailUrlOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 网盘根目录里放人物索引的文件夹，由电脑写，应用只读。 */
const val LIBRARY_FOLDER = "_片库"
private const val PEOPLE_ROOT = "按人物"
private const val MAX_INDEX_BYTES = 8L * 1024 * 1024
private const val BYTE_ORDER_MARK = '\uFEFF'
private val STAMP = Regex("[0-9]{8}-[0-9]{6}")

/** 人物的分类，一个人可以占几类。索引里没写的归 [OTHER]，只在“全部”里出现。 */
enum class PersonKind(val wire: String) {
    PERSON("person"),
    CODE("code"),
    WESTERN("western"),
    UNNAMED("unnamed"),
    OTHER(""),
    ;

    companion object {
        fun of(wire: String): PersonKind? = entries.firstOrNull { it != OTHER && it.wire == wire }
    }
}

/**
 * 一个人物。[videoIds] 是属于这个人的视频，文件实际在哪个文件夹都行；
 * [folderId] 不为 null 时是没有索引、直接拿文件夹当人物。
 */
class Person(
    val id: String,
    val name: String,
    /** 头像图片的 GCID，没有为空串。 */
    val avatarHash: String = "",
    val videoIds: List<String> = emptyList(),
    val folderId: String? = null,
    val kinds: Set<PersonKind> = setOf(PersonKind.OTHER),
    /** 最近一个视频的时间（ISO 8601，只拿来比先后），不知道为空串。 */
    val latest: String = "",
    /** 还叫什么：并过来的人、归过来的文件名。只给搜索用。 */
    val also: List<String> = emptyList(),
) {
    /** 换掉一部分，别的照旧。 */
    internal fun changed(
        name: String = this.name,
        avatarHash: String = this.avatarHash,
        videoIds: List<String> = this.videoIds,
        kinds: Set<PersonKind> = this.kinds,
        latest: String = this.latest,
        also: List<String> = this.also,
    ) = Person(id, name, avatarHash, videoIds, folderId, kinds, latest, also)
}

/** 索引里写着的一个视频，够摆出来，不用先问网盘。[hash] 是 GCID。 */
class IndexedVideo(val name: String, val size: Long, val created: String, val hash: String)

class PeopleIndex(
    val people: List<Person>,
    /** 视频文件 ID → 海报图片的 GCID。 */
    val posters: Map<String, String> = emptyMap(),
    val updated: String = "",
    /** 最近添加的视频，新的在前。 */
    val recent: List<String> = emptyList(),
    /** 有字幕的视频；null 是索引里没有这一项。 */
    val subtitled: Set<String>? = null,
    /** 电脑读到过的手动改动，新的在前；null 是电脑上的程序还不会读。 */
    val edits: List<DoneEdit>? = null,
    /** 视频文件 ID → 片名、大小这些；旧的索引没有。 */
    val files: Map<String, IndexedVideo> = emptyMap(),
    /** 电脑上的程序会读哪几种改动；旧的索引没有这一项。 */
    val ops: Set<String> = emptySet(),
) {
    private val byId: Map<String, Person> by lazy { people.associateBy { it.id } }
    private val owners: Map<String, Person> by lazy {
        buildMap { people.forEach { person -> person.videoIds.forEach { if (it !in this) put(it, person) } } }
    }

    val fromFolders: Boolean get() = people.any { it.folderId != null }
    val kinds: Set<PersonKind> get() = people.flatMapTo(mutableSetOf()) { it.kinds } - PersonKind.OTHER

    /** 索引写成的时间，`20261130-030000` 显示成 `2026-11-30 03:00`。认不出的原样。 */
    val updatedText: String
        get() = if (STAMP.matches(updated)) {
            updated.run { "${substring(0, 4)}-${substring(4, 6)}-${substring(6, 8)} ${substring(9, 11)}:${substring(11, 13)}" }
        } else {
            updated.take(16)
        }

    fun person(id: String): Person? = byId[id]

    fun withVideo(fileId: String): Person? = owners[fileId]

    fun can(kind: EditKind): Boolean = edits != null && kind.wire in ops

    /** 照索引里写的摆出一个视频，缩略图地址按指纹拼，不用问网盘。索引里没写为 null。 */
    fun file(id: String): FileStat? = files[id]?.let {
        FileStat(
            kind = FileKind.FILE,
            id = id,
            name = it.name,
            size = it.size.toString(),
            mimeType = "video/mp4",
            createdTime = it.created,
            modifiedTime = it.created,
            thumbnailLink = if (it.hash.isNotBlank()) videoThumbnailUrlOf(it.hash, large = true) else "",
            hash = it.hash,
            phase = "PHASE_TYPE_COMPLETE",
        )
    }

    /** 换掉一部分，别的照旧。 */
    fun changed(
        people: List<Person> = this.people,
        posters: Map<String, String> = this.posters,
        recent: List<String> = this.recent,
        subtitled: Set<String>? = this.subtitled,
        files: Map<String, IndexedVideo> = this.files,
    ) = PeopleIndex(people, posters, updated, recent, subtitled, edits, files, ops)

    /** 去掉 [gone] 这些视频；没有视频了的人也去掉。 */
    fun without(gone: Set<String>): PeopleIndex {
        if (gone.isEmpty() || fromFolders) return this
        val left = people.mapNotNull { person ->
            if (person.videoIds.none { it in gone }) return@mapNotNull person
            val videos = person.videoIds.filter { it !in gone }
            if (videos.isEmpty()) null else person.changed(videoIds = videos)
        }
        return changed(people = left, recent = recent.filter { it !in gone })
    }
}

/**
 * 读索引。格式：
 * `{"version":1,"updated":"…","people":[{"id":"…","name":"…","avatar":"GCID","kinds":["person"],"latest":"…","videos":["文件 ID",…],"also":["还叫什么",…]}],
 *  "posters":{"文件 ID":"GCID"},"recent":["文件 ID",…],"subtitled":["文件 ID",…],"edits":[…],"ops":["name",…],
 *  "files":{"文件 ID":["片名",大小,"存的时间","GCID"]}}`
 *
 * 第 1 版以内只加字段：不认识的略过，缺的当没有，新旧应用都能读；要改已有字段的意思才升版本。
 * 缺 id、缺名字或没有视频的人物略过。不是第 1 版或读不懂时返回 null。
 */
fun parsePeopleIndex(text: String): PeopleIndex? {
    val root = indexRoot(text) ?: return null
    if (root["version"].number() != 1) return null
    val people = (root["people"] as? JsonArray)?.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item["id"].text().trim()
        val name = item["name"].text().trim()
        val videos = item["videos"].ids()
        if (id.isEmpty() || name.isEmpty() || videos.isEmpty()) return@mapNotNull null
        val kinds = (item["kinds"] as? JsonArray).orEmpty().mapNotNull { PersonKind.of(it.text()) }.toSet()
        Person(id, name, item["avatar"].text(), videos, kinds = kinds.ifEmpty { setOf(PersonKind.OTHER) }, latest = item["latest"].text(), also = item["also"].ids())
    } ?: return null
    val posters = (root["posters"] as? JsonObject).orEmpty().mapValues { it.value.text() }.filterValues { it.isNotBlank() }
    return PeopleIndex(
        people = people.distinctBy { it.id },
        posters = posters,
        updated = root["updated"].text(),
        recent = root["recent"].ids(),
        subtitled = (root["subtitled"] as? JsonArray)?.ids()?.toSet(),
        edits = doneEdits(root["edits"]),
        files = (root["files"] as? JsonObject).orEmpty().mapNotNull { (id, value) -> indexedVideo(value)?.let { id to it } }.toMap(),
        ops = root["ops"].ids().toSet(),
    )
}

private fun indexedVideo(element: JsonElement): IndexedVideo? {
    val item = element as? JsonArray ?: return null
    val name = item.getOrNull(0).text()
    val size = (item.getOrNull(1) as? JsonPrimitive)?.content?.toLongOrNull() ?: return null
    return if (name.isEmpty()) null else IndexedVideo(name, size, item.getOrNull(2).text(), item.getOrNull(3).text())
}

/** 是索引，但版本比这个应用认得的新：要更新应用。 */
fun isNewerIndex(text: String): Boolean = (indexRoot(text)?.get("version").number() ?: 0) > 1

private fun indexRoot(text: String): JsonObject? =
    runCatching { Json.parseToJsonElement(text.trimStart(BYTE_ORDER_MARK)) }.getOrNull() as? JsonObject

private fun JsonElement?.text(): String = (this as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

private fun JsonElement?.number(): Int? = (this as? JsonPrimitive)?.content?.toIntOrNull()

private fun JsonElement?.ids(): List<String> =
    (this as? JsonArray).orEmpty().map { it.text() }.filter { it.isNotBlank() }.distinct()

/** 索引文件叫 `people-20261130-030000.json`，时间就在名字里，取最新的一份。 */
internal fun newestPeopleFile(files: List<FileStat>, preferFormal: Boolean = false): FileStat? {
    val valid = files.filter { !it.isFolder && !it.trashed && it.name.startsWith("people-") && it.name.endsWith(".json") && it.sizeBytes in 1..MAX_INDEX_BYTES }
    return if (preferFormal) valid.maxWithOrNull(compareBy<FileStat> { !it.name.endsWith("-phone.json") }.thenBy { it.name })
    else valid.maxByOrNull { it.name }
}

/** 读到的人物和来历。[raw] 是索引原文，拿去存在手机上；按文件夹列的没有原文，[problem] 说明为什么没用索引。 */
class LoadedPeople(val index: PeopleIndex, val fileName: String = "", val raw: String? = null, val problem: LoadProblem? = null)

/**
 * 有索引用索引；还没有时，拿“按人物”下面的文件夹当人物。只读网盘。
 *
 * [knownFile] 是手机上存着的那一份的文件名：网盘里最新的还是它就不再下载，返回 null。
 */
suspend fun loadPeople(client: PikPakClient, repository: PikoDriveRepository, knownFile: String = "", preferFormal: Boolean = false): LoadedPeople? {
    val root = client.listFiles("")
    val library = root.singleOrNull { it.isFolder && !it.trashed && it.name == LIBRARY_FOLDER }
    val file = library?.let { newestPeopleFile(client.listFiles(it.id), preferFormal) }
    var problem = LoadProblem.NO_INDEX
    if (file != null) {
        if (file.name == knownFile) return null
        val text = repository.readBytes(file.id).getOrThrow().decodeToString()
        val index = parsePeopleIndex(text)
        if (index != null && index.people.isNotEmpty()) return LoadedPeople(index, file.name, text)
        problem = if (isNewerIndex(text)) LoadProblem.NEWER_INDEX else LoadProblem.BAD_INDEX
    }
    val folders = root.firstOrNull { it.isFolder && !it.trashed && it.name == PEOPLE_ROOT }
        ?: return LoadedPeople(PeopleIndex(emptyList()), problem = problem)
    val people = client.listFiles(folders.id)
        .filter { it.isFolder && !it.trashed && !it.name.startsWith("_") }
        .map { Person(id = it.id, name = it.name, folderId = it.id, kinds = setOf(PersonKind.PERSON), latest = it.modifiedTime) }
    return LoadedPeople(PeopleIndex(people), problem = problem)
}

/** 这个人的视频。已经删掉、进了回收站的不列；按修改时间新的在前。 */
suspend fun loadVideos(client: PikPakClient, person: Person): List<FileStat> {
    val files = person.folderId?.let { client.listFiles(it) } ?: client.batchGetFiles(person.videoIds)
    return files.filter { it.isWatchable() }
        .sortedWith(compareByDescending<FileStat> { it.modifiedTime }.thenBy { it.name })
}

/** 按给的先后列出这些视频，已经没了的略过。 */
suspend fun loadVideosById(client: PikPakClient, ids: List<String>): List<FileStat> {
    if (ids.isEmpty()) return emptyList()
    val found = client.batchGetFiles(ids).filter { it.isWatchable() }.associateBy { it.id }
    return ids.mapNotNull { found[it] }
}

private fun FileStat.isWatchable(): Boolean = !isFolder && !trashed && isPlayableVideo()
