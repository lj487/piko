package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.ImportRules
import dev.piko.shared.viewer.imports.JAV_ROOT
import dev.piko.shared.viewer.imports.NO_CENSOR
import dev.piko.shared.viewer.imports.PERSON_ROOT
import dev.piko.shared.viewer.imports.STUDIO_ROOT
import dev.piko.shared.viewer.imports.sha1
import dev.piko.shared.viewer.imports.stemOf

/** 索引里的人物 id，和电脑上的算法一样。 */
fun personIdOf(name: String): String =
    "p" + sha1(name.encodeToByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }.take(16)

/** 这个文件夹是谁的：/按人物 下的一级文件夹、/日本番号 下的主演文件夹；厂牌、无码、片商都不是人物。 */
internal fun personOfFolder(path: String): String? {
    val parts = path.split('/').drop(1)
    val name = parts.getOrNull(1)?.ifEmpty { null } ?: return null
    return when ("/" + parts[0]) {
        PERSON_ROOT -> name
        JAV_ROOT -> name.takeIf { it != NO_CENSOR && !ImportRules.isLabel(it) }
        else -> null
    }
}

/** 一个还没进索引的视频，和它该算谁的。 */
class FreshVideo(val row: CatalogRow, val path: String, val people: List<String>, val kind: PersonKind, val subtitled: Boolean)

/**
 * 索引写成以后新来的视频。索引里没有人物的视频不列在里面，所以只看最近几天的，不然会把那些也当成新来的。
 *
 * [actorsOf] 按番号、[performersOf] 按视频查出演者；还不知道为 null。名字是索引里的叫法。
 */
fun freshVideos(
    index: PeopleIndex,
    catalog: CatalogView,
    rules: ImportRules?,
    actorsOf: (String) -> List<String>?,
    performersOf: (CatalogRow) -> List<String>?,
): List<FreshVideo> {
    val known = index.people.flatMapTo(HashSet()) { it.videoIds }.also { it += index.recent }
    val from = dayBefore(index.updated) ?: return emptyList()
    val subs by lazy { catalog.subtitles.groupBy({ it.second }, { it.first.name.lowercase() }) }
    return catalog.videos.filter { (row, _) -> row.id !in known && row.created.take(10) >= from }.map { (row, path) ->
        val owner = personOfFolder(path)
        val root = "/" + path.split('/')[1]
        val code = if (root == JAV_ROOT) rules?.javName(stemOf(row.name))?.code else null
        val people = listOfNotNull(owner) + code?.let(actorsOf).orEmpty() + (if (root == STUDIO_ROOT) performersOf(row).orEmpty() else emptyList())
        val kind = when (root) {
            JAV_ROOT -> PersonKind.CODE
            STUDIO_ROOT -> PersonKind.WESTERN
            else -> PersonKind.PERSON
        }
        val prefix = stemOf(row.name).lowercase() + "."
        val subtitled = listOf(path, "$path/字幕").any { subs[it].orEmpty().any { name -> name.startsWith(prefix) } }
        FreshVideo(row, path, people.distinct(), kind, subtitled)
    }
}

/** 还要去查出演者的番号。 */
fun unknownCodes(fresh: List<FreshVideo>, rules: ImportRules): List<String> =
    fresh.filter { it.people.isEmpty() && it.path.startsWith("$JAV_ROOT/") }.mapNotNull { rules.javName(stemOf(it.row.name))?.code }.distinct()

/** 索引加上新来的视频。没有新来的就是原来那个。 */
fun PeopleIndex.growing(fresh: List<FreshVideo>): PeopleIndex {
    if (fresh.isEmpty() || fromFolders) return this
    val added = linkedMapOf<String, MutableList<FreshVideo>>()
    for (video in fresh) video.people.forEach { added.getOrPut(it) { mutableListOf() } += video }
    val byId = people.associateBy { it.id }
    val byName = people.associateBy { it.name }
    val more = mutableMapOf<String, MutableList<FreshVideo>>()
    val new = mutableListOf<Person>()
    for ((name, videos) in added) {
        val person = byId[personIdOf(name)] ?: byName[name]
        if (person != null) {
            more.getOrPut(person.id) { mutableListOf() } += videos
        } else {
            val sorted = videos.sortedByDescending { it.row.created }
            new += Person(personIdOf(name), name, videoIds = sorted.map { it.row.id }, kinds = sorted.mapTo(mutableSetOf()) { it.kind }, latest = sorted.first().row.created)
        }
    }
    val grown = people.map { person ->
        val videos = more[person.id]?.sortedByDescending { it.row.created } ?: return@map person
        // 第一个是封面，电脑挑过的不换
        Person(person.id, person.name, person.avatarHash, (person.videoIds.take(1) + videos.map { it.row.id } + person.videoIds.drop(1)).distinct(), person.folderId, person.kinds, maxOf(person.latest, videos.first().row.created))
    }
    val latest = fresh.sortedByDescending { it.row.created }.map { it.row.id }
    return changed(
        people = grown + new,
        recent = (latest + recent).distinct().take(RECENT),
        subtitled = subtitled?.plus(fresh.filter { it.subtitled }.map { it.row.id }),
        files = files + fresh.associate { it.row.id to IndexedVideo(it.row.name, it.row.size, it.row.created, it.row.hash) },
    )
}

private const val RECENT = 120

/** 索引时间 `20261201-102155` 往前三天的日期 `2026-11-28`。 */
internal fun dayBefore(updated: String): String? {
    if (!Regex("[0-9]{8}-[0-9]{6}").matches(updated)) return null
    val date = runCatching { kotlinx.datetime.LocalDate(updated.substring(0, 4).toInt(), updated.substring(4, 6).toInt(), updated.substring(6, 8).toInt()) }.getOrNull() ?: return null
    return kotlinx.datetime.LocalDate.fromEpochDays(date.toEpochDays() - 3).toString()
}
