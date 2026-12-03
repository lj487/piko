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
    /** 插件说的：视频 id → 人名（见 plugins/Plugins.kt 的 classify）。写了的照它，没写的照原来的规则。 */
    assigned: Map<String, List<String>> = emptyMap(),
): List<FreshVideo> {
    val known = index.people.flatMapTo(HashSet()) { it.videoIds }.also { it += index.recent }
    val from = dayBefore(index.updated) ?: return emptyList()
    val ids = index.people.mapTo(HashSet()) { it.id }
    val names = index.people.mapTo(HashSet()) { it.name }
    // 电脑去掉了的人：新视频也不再把他认回来
    val hidden = index.edits.orEmpty().filter { it.kind == EditKind.HIDE && it.state == DoneEdit.State.OK }.mapTo(HashSet()) { it.from }
    val subs by lazy { catalog.subtitles.groupBy({ it.second }, { it.first.name.lowercase() }) }
    return catalog.videos.filter { (row, _) -> row.id !in known }.mapNotNull { (row, path) ->
        val recent = row.created.take(10) >= from
        val owner = personOfFolder(path)
        val root = "/" + path.split('/')[1]
        val plugin = assigned[row.id]
        // 旧的只要归不到已有的人就不用算番号：大多是没有人物、本来就不在索引里的
        if (plugin == null && !recent && owner == null && root != JAV_ROOT && root != STUDIO_ROOT) return@mapNotNull null
        val code = if (root == JAV_ROOT) rules?.javName(stemOf(row.name))?.code else null
        val found = (plugin ?: (listOfNotNull(owner) + code?.let(actorsOf).orEmpty() + (if (root == STUDIO_ROOT) performersOf(row).orEmpty() else emptyList()))).distinct().filter { it !in hidden }
        // 电脑不开时挪进来的旧视频也算：只归到已有的人，去掉了、并走了的人不会被它认回来，没人物的旧视频照旧不算
        val people = if (recent) found else found.filter { personIdOf(it) in ids || it in names }
        if (!recent && people.isEmpty()) return@mapNotNull null
        val kind = when (root) {
            JAV_ROOT -> PersonKind.CODE
            STUDIO_ROOT -> PersonKind.WESTERN
            else -> PersonKind.PERSON
        }
        val prefix = stemOf(row.name).lowercase() + "."
        val subtitled = listOf(path, "$path/字幕").any { subs[it].orEmpty().any { name -> name.startsWith(prefix) } }
        FreshVideo(row, path, people, kind, subtitled)
    }
}

/**
 * 照网盘现在的目录：索引里已经不在片库里的视频（删了、移到 _待删除、移出片库）不列，没剩视频的人不列。
 * 电脑多久没重新整理都对，不靠手机记的那几天。目录还是空的（没列出来）就不动。
 */
fun PeopleIndex.present(catalog: CatalogView): PeopleIndex {
    if (fromFolders) return this
    val here = catalog.videos.mapTo(HashSet()) { it.first.id }
    if (here.isEmpty()) return this
    val gone = HashSet<String>()
    for (person in people) person.videoIds.filterTo(gone) { it !in here }
    recent.filterTo(gone) { it !in here }
    if (gone.isEmpty()) return this
    return without(gone).changed(files = files - gone, subtitled = subtitled?.minus(gone))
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
        person.changed(videoIds = (person.videoIds.take(1) + videos.map { it.row.id } + person.videoIds.drop(1)).distinct(), latest = maxOf(person.latest, videos.first().row.created))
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
