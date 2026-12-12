package dev.piko.shared.viewer

import dev.piko.shared.search.nfkcNormalize
import dev.piko.shared.viewer.imports.ImportProblem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A review concerns two cards, not merely a display name. All evidence stays in the local preview. */
data class PersonConflictMember(
    val id: String,
    val name: String,
    val aliases: List<String>,
    val sources: List<String>,
    val videos: Int,
    val historicalVideos: Int,
    val examples: List<String>,
)

data class PersonConflict(
    val id: String,
    val first: PersonConflictMember,
    val second: PersonConflictMember,
    val sameSource: Boolean,
    val differentSources: Boolean,
    val sharedSpellings: List<String>,
    val sharedVideos: Int,
    val historicalOverlap: Int,
)

internal const val CONFLICT_REVIEWS = "personConflictReviews"

internal fun conflictReviews(raw: String?): Set<String> {
    val root = raw?.let { runCatching { Json.parseToJsonElement(it.trimStart('\uFEFF')) as? JsonObject }.getOrNull() }
    return (root?.get(CONFLICT_REVIEWS) as? JsonArray).orEmpty().mapNotNull {
        (it as? JsonPrimitive)?.content?.takeIf { token -> token.length == 40 && token.all { c -> c in "0123456789abcdef" } }
    }.toSet()
}

private fun nameKey(name: String) = nfkcNormalize(name).trim().lowercase().replace(Regex("[\\s\\p{Z}]+"), " ")
private fun displayKey(name: String) = nameKey(japanesePersonDisplay(name, emptyMap()) ?: name)
private fun spellings(person: Person) = (listOf(person.name) + person.also + listOfNotNull(person.automaticNameSource))
    .map(::nameKey).filter { it.isNotBlank() }.toSet()
private fun identityStamp(person: Person) = listOf(person.id, person.name, person.automaticNameSource.orEmpty(),
    person.sourceIds.sorted().joinToString("|"), person.also.sorted().joinToString("|")).joinToString("\n")

/** A changed source ID or spelling invalidates a previous keep-separate decision. */
internal fun personConflicts(index: PeopleIndex, historical: PeopleIndex?): List<PersonConflict> {
    val people = index.people.filter { it.folderId == null }.distinctBy { it.id }
    val pairs = linkedSetOf<Pair<String, String>>()
    val groups = mutableMapOf<String, MutableList<String>>()
    val byId = people.associateBy { it.id }
    for (person in people) {
        val keys = (listOf("name:" + displayKey(person.name)) +
            spellings(person).map { "spelling:" + it } +
            person.sourceIds.map { "source:" + it }).distinct()
        for (key in keys) groups.getOrPut(key) { mutableListOf() }.add(person.id)
    }
    for (group in groups.values) {
        val ids = group.distinct().sorted()
        for (i in ids.indices) for (j in i + 1 until ids.size) pairs.add(ids[i] to ids[j])
    }
    fun member(person: Person): PersonConflictMember = PersonConflictMember(
        person.id, person.name, (person.also + listOfNotNull(person.automaticNameSource)).distinct(),
        person.sourceIds.sorted(), person.videoIds.size, historical?.person(person.id)?.videoIds?.size ?: 0,
        person.videoIds.mapNotNull { index.files[it]?.name }.take(3),
    )
    return pairs.map { (a, b) ->
        val first = byId.getValue(a)
        val second = byId.getValue(b)
        val oldA = historical?.person(a)?.videoIds.orEmpty().toSet()
        val oldB = historical?.person(b)?.videoIds.orEmpty().toSet()
        val sourcesA = first.sourceIds.filter { it.startsWith("avbase:") }.toSet()
        val sourcesB = second.sourceIds.filter { it.startsWith("avbase:") }.toSet()
        PersonConflict(
            textDigest(identityStamp(first) + "\n---\n" + identityStamp(second)), member(first), member(second),
            first.sourceIds.intersect(second.sourceIds).isNotEmpty(),
            sourcesA.isNotEmpty() && sourcesB.isNotEmpty() && sourcesA.intersect(sourcesB).isEmpty(),
            spellings(first).intersect(spellings(second)).sorted(),
            first.videoIds.toSet().intersect(second.videoIds.toSet()).size,
            (oldA.intersect(second.videoIds.toSet()) + oldB.intersect(first.videoIds.toSet())).size,
        )
    }.sortedWith(compareBy({ it.first.name }, { it.second.name }, { it.id }))
}

/** A merge is possible only for the exact pending pair after the user selected its surviving ID. */
internal fun reviewPhoneIndexDraft(draft: PhoneIndexDraft, newId: Long, conflictId: String, keepId: String?,
    nowSeconds: Long = kotlin.time.Clock.System.now().epochSeconds): PhoneIndexDraft {
    val conflict = draft.preview.conflicts.singleOrNull { it.id == conflictId }
        ?: throw ImportProblem("审核对象已变化，请重新查看预览")
    val index = parsePeopleIndex(draft.text) ?: throw ImportProblem("预览索引无法读取")
    val reviewed = conflictReviews(draft.text)
    if (keepId == null) {
        val next = makePhoneIndexDraft(newId, draft.owner, draft.base, index, draft.catalogDigest, reviewed + conflict.id)
        if (CLOUD_COMMANDS !in cloudRoot(draft.text)) return next
        val root = cloudRoot(draft.text)
        val merged = JsonObject(root + (CONFLICT_REVIEWS to cloudRoot(next.text).getValue(CONFLICT_REVIEWS)))
        return next.copy(text = merged.toString(), pendingCommands = draft.pendingCommands, preview = next.preview.copy(
            unchanged = !cloudProjectionChanged(draft.base, merged), bytes = merged.toString().encodeToByteArray().size))
    }
    if (keepId != conflict.first.id && keepId != conflict.second.id) throw ImportProblem("无效的合并目标")
    val keep = index.person(keepId) ?: throw ImportProblem("保留人物不存在")
    val dropId = if (keepId == conflict.first.id) conflict.second.id else conflict.first.id
    val drop = index.person(dropId) ?: throw ImportProblem("待合并人物不存在")
    if (CLOUD_COMMANDS in cloudRoot(draft.text)) {
        val stagedBase = draft.base.copy(raw = draft.text)
        val commands = cloudCommands(stagedBase.raw)
        val operation = PeopleEdit(textDigest(draft.base.signature + conflictId + keepId + newId).take(16),
            maxOf(nowSeconds, (commands.maxOfOrNull { it.at } ?: 0L) + 1), EditKind.JOIN,
            person = dropId, into = keepId, source = peopleIndexSource())
        val projected = projectCloudPeople(stagedBase, uneditedPeople(stagedBase)
            ?: throw ImportProblem("人物操作基线不可用"), listOf(operation))
        val nextIndex = parsePeopleIndex(projected.toString()) ?: throw ImportProblem("审核后的索引无法读取")
        val next = makePhoneIndexDraft(newId, draft.owner, draft.base, nextIndex, draft.catalogDigest, reviewed)
        val merged = JsonObject(projected + (CONFLICT_REVIEWS to cloudRoot(next.text).getValue(CONFLICT_REVIEWS)))
        return next.copy(text = merged.toString(), pendingCommands = draft.pendingCommands + operation,
            preview = next.preview.copy(unchanged = !cloudProjectionChanged(draft.base, merged),
                bytes = merged.toString().encodeToByteArray().size))
    }
    val merged = keep.changed(
        avatarHash = keep.avatarHash.ifBlank { drop.avatarHash },
        videoIds = (keep.videoIds + drop.videoIds).distinct(),
        kinds = keep.kinds + drop.kinds,
        latest = maxOf(keep.latest, drop.latest),
        also = (keep.also + drop.name + drop.also + listOfNotNull(drop.automaticNameSource)).filterNot { it == keep.name }.distinct(),
        sourceIds = keep.sourceIds + drop.sourceIds,
    )
    val next = index.changed(people = index.people.mapNotNull {
        when (it.id) { dropId -> null; keepId -> merged; else -> it }
    })
    return makePhoneIndexDraft(newId, draft.owner, draft.base, next, draft.catalogDigest, reviewed)
}
