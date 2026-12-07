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
class FreshVideo(
    val row: CatalogRow,
    val path: String,
    val people: List<String>,
    val kind: PersonKind,
    val subtitled: Boolean,
    internal val sourceNames: Map<String, List<String>> = emptyMap(),
    internal val automaticDisplayNames: Map<String, String> = emptyMap(),
    internal val identifiedPeople: List<Person> = emptyList(),
)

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
    identifiedActorsOf: (String) -> List<AvbaseActor> = { emptyList() },
): List<FreshVideo> = scanFreshPeople(index, catalog, rules, actorsOf, performersOf, assigned, identifiedActorsOf = identifiedActorsOf).videos

internal data class FreshPeopleScan(val index: PeopleIndex, val videos: List<FreshVideo>)

internal fun scanFreshPeople(
    base: PeopleIndex,
    catalog: CatalogView,
    rules: ImportRules?,
    actorsOf: (String) -> List<String>?,
    performersOf: (CatalogRow) -> List<String>?,
    assigned: Map<String, List<String>>,
    identifiedWesternOf: (CatalogRow) -> List<Pair<String, String>> = { emptyList() },
    codeOf: (CatalogRow) -> String? = { rules?.javName(stemOf(it.name))?.code },
    identifiedActorsOf: (String) -> List<AvbaseActor>,
): FreshPeopleScan {
    val casts = buildMap {
        for ((row, path) in catalog.videos) {
            if (!path.startsWith("$JAV_ROOT/") || row.id in assigned) continue
            val code = codeOf(row) ?: continue
            val cast = identifiedActorsOf(code)
            if (cast.isNotEmpty()) put(row.id, cast)
        }
    }
    val sourceCasts = casts.mapValues { (_, cast) ->
        cast.mapNotNull { actor -> actor.talentId?.let { actor.name to "avbase:$it" } }
    }.toMutableMap()
    for ((row, path) in catalog.videos) {
        if (path.startsWith("$STUDIO_ROOT/") && row.id !in assigned) {
            val cast = identifiedWesternOf(row)
            if (cast.isNotEmpty()) sourceCasts[row.id] = cast
        }
    }
    val index = base.reconcileSourcePeople(sourceCasts, rules?.data)
    val known = index.people.flatMapTo(HashSet()) { it.videoIds }.also { it += index.recent }
    val from = dayBefore(index.updated) ?: return FreshPeopleScan(index, emptyList())
    val ids = index.people.mapTo(HashSet()) { it.id }
    val names = index.people.mapTo(HashSet()) { it.name }
    val personNames = PersonNames(index, rules?.data)
    val subs by lazy { catalog.subtitlesByPath() }
    val videos = catalog.videos.filter { (row, _) -> row.id !in known }.mapNotNull { (row, path) ->
        val recent = row.created.take(10) >= from
        val owner = personOfFolder(path)
        val root = "/" + path.split('/')[1]
        val plugin = assigned[row.id]
        // 旧的只要归不到已有的人就不用算番号：大多是没有人物、本来就不在索引里的
        if (plugin == null && !recent && owner == null && root != JAV_ROOT && root != STUDIO_ROOT) return@mapNotNull null
        val code = if (root == JAV_ROOT) codeOf(row) else null
        val cast = casts[row.id].orEmpty()
        val sourceCast = sourceCasts[row.id].orEmpty()
        val identified = sourceCast.mapNotNull { (name, source) ->
            personNames.identified(AvbaseActor(name), source)
        }.distinctBy { it.id }.filter { recent || it.id in ids }
        val identifiedNames = sourceCast.flatMap { personNames.spellings(it.first) }.toSet()
        fun identifiedName(name: String) = personNames.spellings(name).any { it in identifiedNames }
        val actors = when {
            plugin != null -> emptyList()
            cast.isEmpty() -> code?.let(actorsOf).orEmpty()
            else -> cast.filter { it.talentId == null && !identifiedName(it.name) }.map { it.name }
        }
        val folderOwner = owner?.takeUnless(::identifiedName)
        val sources = personNames.resolveAll(plugin ?: (listOfNotNull(folderOwner) + actors +
            (if (root == STUDIO_ROOT) performersOf(row).orEmpty().filterNot(::identifiedName) else emptyList())))
        val found = sources.keys.toList()
        // 电脑不开时挪进来的旧视频也算：只归到已有的人，去掉了、并走了的人不会被它认回来，没人物的旧视频照旧不算
        val people = if (recent) found else found.filter { personIdOf(it) in ids || it in names }
        if (!recent && people.isEmpty() && identified.isEmpty()) return@mapNotNull null
        val kind = when (root) {
            JAV_ROOT -> PersonKind.CODE
            STUDIO_ROOT -> PersonKind.WESTERN
            else -> PersonKind.PERSON
        }
        val automaticNames = if (actors.isEmpty()) emptyMap() else people.mapNotNull { name ->
            personNames.automaticDisplay(name, actors)?.let { name to it }
        }.toMap()
        FreshVideo(row, path, people, kind, hasSubtitles(row, path, subs), sources, automaticNames, identified)
    }
    return FreshPeopleScan(index, videos)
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
    fresh.filter { it.people.isEmpty() && it.identifiedPeople.isEmpty() && it.path.startsWith("$JAV_ROOT/") }.mapNotNull { rules.javName(stemOf(it.row.name))?.code }.distinct()

/** 索引加上新来的视频。没有新来的就是原来那个。 */
fun PeopleIndex.growing(fresh: List<FreshVideo>): PeopleIndex {
    if (fromFolders) return this
    return addingPeopleVideos(fresh, updateRecent = true)
}

/** TPDB 只补有指纹、尚未归到人物的欧美片，文件夹模式也能拿到候选。 */
internal fun CatalogView.westernWithoutCast(index: PeopleIndex?): Sequence<Pair<CatalogRow, String>> =
    videos.asSequence().filter { (row, path) ->
        (path == STUDIO_ROOT || path.startsWith("$STUDIO_ROOT/")) &&
            row.hash.isNotBlank() && row.size > 2L * Tpdb.CHUNK && index?.withVideo(row.id) == null
    }

/** 人物索引里已有的归属优先，TPDB 补出来的人也能跟按文件夹列的人一起显示。 */
internal fun PeopleIndex.growingWestern(
    catalog: CatalogView,
    performersOf: (CatalogRow) -> List<String>?,
    assigned: Set<String> = emptySet(),
    rules: ImportRules? = null,
): PeopleIndex {
    val personNames = PersonNames(this, rules?.data)
    val subtitles by lazy { catalog.subtitlesByPath() }
    val matches = catalog.westernWithoutCast(this).mapNotNull { (row, path) ->
        if (row.id in assigned) return@mapNotNull null
        val sources = personNames.resolveAll(performersOf(row).orEmpty())
        val names = sources.keys.toList()
        if (names.isEmpty()) return@mapNotNull null
        FreshVideo(row, path, names, PersonKind.WESTERN, hasSubtitles(row, path, subtitles), sources)
    }.toList()
    return addingPeopleVideos(matches, updateRecent = false)
}

private fun CatalogView.subtitlesByPath() = subtitles.groupBy({ it.second }, { it.first.name.lowercase() })

private fun hasSubtitles(row: CatalogRow, path: String, subtitles: Map<String, List<String>>): Boolean {
    val prefix = stemOf(row.name).lowercase() + "."
    return listOf(path, "$path/字幕").any { subtitles[it].orEmpty().any { name -> name.startsWith(prefix) } }
}

private fun PeopleIndex.addingPeopleVideos(fresh: List<FreshVideo>, updateRecent: Boolean): PeopleIndex {
    if (fresh.isEmpty()) return this
    val added = linkedMapOf<String, MutableList<FreshVideo>>()
    for (video in fresh) video.people.forEach { added.getOrPut(it) { mutableListOf() } += video }
    val indexed = people.filter { it.folderId == null }
    val byId = indexed.associateBy { it.id }
    val byName = indexed.filter { it.automaticNameSource == null }.associateBy { it.name }
    val more = mutableMapOf<String, MutableList<FreshVideo>>()
    val aliases = mutableMapOf<String, MutableSet<String>>()
    val new = mutableListOf<Person>()
    for ((name, videos) in added) {
        val person = byName[name] ?: byId[personIdOf(name)]
        val sourceNames = videos.flatMap { it.sourceNames[name].orEmpty() }.toSet()
        if (person != null) {
            more.getOrPut(person.id) { mutableListOf() } += videos
            aliases.getOrPut(person.id) { mutableSetOf() }.addAll(sourceNames - person.name)
        } else {
            val sorted = videos.sortedByDescending { it.row.created }
            val display = videos.firstNotNullOfOrNull { it.automaticDisplayNames[name] }
            new += Person(personIdOf(name), display ?: name, videoIds = sorted.map { it.row.id },
                kinds = sorted.mapTo(mutableSetOf()) { it.kind }, latest = sorted.first().row.created,
                also = (sourceNames + name - (display ?: name)).toList(), automaticNameSource = name.takeIf { display != null })
        }
    }
    val grown = people.map { person ->
        val videos = more[person.id]?.sortedByDescending { it.row.created } ?: return@map person
        // 第一个是封面，电脑挑过的不换
        person.changed(
            videoIds = (person.videoIds.take(1) + videos.map { it.row.id } + person.videoIds.drop(1)).distinct(),
            latest = maxOf(person.latest, videos.first().row.created),
            kinds = person.kinds + videos.map { it.kind },
            also = (person.also + aliases[person.id].orEmpty()).distinct(),
        )
    }
    val withSources = (grown + new).associateByTo(linkedMapOf()) { it.id }
    val fromSources = fresh.flatMap { video -> video.identifiedPeople.map { it to video } }.groupBy { it.first.id }
    for ((id, pairs) in fromSources) {
        val base = withSources[id] ?: pairs.first().first
        val videos = pairs.map { it.second }.sortedByDescending { it.row.created }
        withSources[id] = base.changed(
            videoIds = (base.videoIds.take(1) + videos.map { it.row.id } + base.videoIds.drop(1)).distinct(),
            latest = maxOf(base.latest, videos.first().row.created),
            kinds = (base.kinds.takeIf { base.videoIds.isNotEmpty() }.orEmpty() + videos.map { it.kind }).toSet(),
            also = (base.also + pairs.flatMap { it.first.also }).distinct(),
            sourceIds = base.sourceIds + pairs.flatMap { it.first.sourceIds },
        )
    }
    return changed(
        people = withSources.values.toList(),
        recent = if (updateRecent) (fresh.sortedByDescending { it.row.created }.map { it.row.id } + recent).distinct().take(RECENT) else recent,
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
