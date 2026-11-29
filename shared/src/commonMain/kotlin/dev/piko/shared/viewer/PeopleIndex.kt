package dev.piko.shared.viewer

import dev.piko.data.repository.isPlayableVideo
import dev.piko.shared.data.PikoDriveRepository
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.batchGetFiles
import io.github.nihildigit.pikpak.listFiles
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 网盘根目录里放人物索引的文件夹，由电脑写，应用只读。 */
const val LIBRARY_FOLDER = "_片库"
private const val PEOPLE_ROOT = "按人物"
private const val MAX_INDEX_BYTES = 8L * 1024 * 1024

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
)

class PeopleIndex(
    val people: List<Person>,
    /** 视频文件 ID → 海报图片的 GCID。 */
    val posters: Map<String, String> = emptyMap(),
    val updated: String = "",
) {
    val fromFolders: Boolean get() = people.any { it.folderId != null }
    fun person(id: String): Person? = people.firstOrNull { it.id == id }
}

/**
 * 读索引。格式：
 * `{"version":1,"updated":"…","people":[{"id":"…","name":"…","avatar":"GCID","videos":["文件 ID",…]}],"posters":{"文件 ID":"GCID"}}`
 *
 * 不认识的字段略过；缺 id、缺名字或没有视频的人物略过。不是第 1 版或读不懂时返回 null。
 */
fun parsePeopleIndex(text: String): PeopleIndex? {
    val root = runCatching { Json.parseToJsonElement(text.removePrefix("﻿")) }.getOrNull() as? JsonObject ?: return null
    if ((root["version"] as? JsonPrimitive)?.content != "1") return null
    val people = (root["people"] as? JsonArray)?.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item["id"].text().trim()
        val name = item["name"].text().trim()
        val videos = (item["videos"] as? JsonArray).orEmpty().map { it.text() }.filter { it.isNotBlank() }.distinct()
        if (id.isEmpty() || name.isEmpty() || videos.isEmpty()) null else Person(id, name, item["avatar"].text(), videos)
    } ?: return null
    val posters = (root["posters"] as? JsonObject).orEmpty().mapValues { it.value.text() }.filterValues { it.isNotBlank() }
    return PeopleIndex(people.distinctBy { it.id }, posters, root["updated"].text())
}

private fun JsonElement?.text(): String = (this as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

/** 索引文件叫 `people-20261130-030000.json`，时间就在名字里，取最新的一份。 */
internal fun newestPeopleFile(files: List<FileStat>): FileStat? = files
    .filter { !it.isFolder && !it.trashed && it.name.startsWith("people-") && it.name.endsWith(".json") && it.sizeBytes in 1..MAX_INDEX_BYTES }
    .maxByOrNull { it.name }

/** 有索引用索引；还没有时，拿“按人物”下面的文件夹当人物。只读网盘。 */
suspend fun loadPeople(client: PikPakClient, repository: PikoDriveRepository): PeopleIndex {
    val root = client.listFiles("")
    val library = root.singleOrNull { it.isFolder && !it.trashed && it.name == LIBRARY_FOLDER }
    if (library != null) {
        val file = newestPeopleFile(client.listFiles(library.id))
        if (file != null) {
            parsePeopleIndex(repository.readBytes(file.id).getOrThrow().decodeToString())
                ?.takeIf { it.people.isNotEmpty() }
                ?.let { return it }
        }
    }
    val folders = root.firstOrNull { it.isFolder && !it.trashed && it.name == PEOPLE_ROOT } ?: return PeopleIndex(emptyList())
    return PeopleIndex(
        client.listFiles(folders.id)
            .filter { it.isFolder && !it.trashed && !it.name.startsWith("_") }
            .map { Person(id = it.id, name = it.name, folderId = it.id) },
    )
}

/** 这个人的视频。已经删掉、进了回收站的不列；按修改时间新的在前。 */
suspend fun loadVideos(client: PikPakClient, person: Person): List<FileStat> {
    val files = person.folderId?.let { client.listFiles(it) } ?: client.batchGetFiles(person.videoIds)
    return files.filter { !it.isFolder && !it.trashed && it.isPlayableVideo() }
        .sortedWith(compareByDescending<FileStat> { it.modifiedTime }.thenBy { it.name })
}
