package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.ImportRules
import dev.piko.shared.viewer.imports.JAV_ROOT
import dev.piko.shared.viewer.imports.RuleData
import dev.piko.shared.viewer.imports.stemOf

/** Only look up old titles when a generated card might duplicate a legacy card. */
internal fun historicalAvbaseCodes(index: PeopleIndex, catalog: CatalogView, rules: ImportRules): List<String> {
    val names = PersonNames(index, rules.data)
    val candidates = index.people.asSequence().filter { person ->
        val source = person.sourceIds.singleOrNull()
        source != null && source.startsWith("avbase:") && person.id == personIdOf(source)
    }.flatMap { person -> (listOf(person.name) + person.also).asSequence().mapNotNull(names::legacyMatch) }
        .flatMap { it.videoIds.asSequence() }.toSet()
    if (candidates.isEmpty()) return emptyList()
    return catalog.videos.asSequence()
        .filter { (row, path) -> row.id in candidates && path.startsWith("$JAV_ROOT/") }
        .mapNotNull { (row, _) -> rules.javName(stemOf(row.name))?.code }
        .distinct().toList()
}

/** Reuse legacy IDs when existing video ownership or an indexed alias proves the source identity. */
internal fun PeopleIndex.reconcileAvbasePeople(casts: Map<String, List<AvbaseActor>>, rules: RuleData?): PeopleIndex {
    if (fromFolders || casts.isEmpty()) return this
    val names = PersonNames(this, rules)
    val owners = people.flatMap { person -> person.videoIds.map { it to person.id } }.groupBy({ it.first }, { it.second })
    val fromVideos = mutableSetOf<Pair<String, String>>()
    val fromAliases = mutableSetOf<Pair<String, String>>()
    val observedSources = mutableMapOf<String, MutableSet<String>>()
    for ((video, actors) in casts) {
        val keyed = actors.mapNotNull { actor -> names.legacyMatch(actor.name)?.let { it.id to actor } }
        for ((legacyId, matches) in keyed.groupBy({ it.first }, { it.second })) {
            matches.mapNotNullTo(observedSources.getOrPut(legacyId) { mutableSetOf() }) { it.talentId }
            val actor = matches.singleOrNull() ?: continue
            val source = actor.talentId?.let { "avbase:$it" } ?: continue
            if (legacyId in owners[video].orEmpty()) fromVideos += source to legacyId
            if (names.confirmedLegacyMatch(actor.name)?.id == legacyId) fromAliases += source to legacyId
        }
    }

    val reservedSources = fromVideos.mapTo(mutableSetOf()) { it.first }
    val reservedPeople = fromVideos.mapTo(mutableSetOf()) { it.second }
    val aliases = fromAliases.filter { (source, person) ->
        source !in reservedSources && person !in reservedPeople && observedSources[person]?.size == 1
    }
    val bySource = people.flatMap { person -> person.sourceIds.map { it to person } }.groupBy({ it.first }, { it.second })
    val direct = bySource.mapNotNull { (source, members) ->
        if (!source.startsWith("avbase:") || members.size != 2) return@mapNotNull null
        val generatedId = personIdOf(source)
        if (members.none { it.id == generatedId && it.sourceIds == setOf(source) }) return@mapNotNull null
        members.singleOrNull { it.id != generatedId }?.let { source to it.id }
    }
    val assignments = distinctBindings(fromVideos) + distinctBindings(aliases) + direct
    if (assignments.isEmpty()) return this

    val updated = people.associateByTo(linkedMapOf()) { it.id }
    for ((source, stableId) in assignments) {
        val stable = updated[stableId] ?: continue
        val generatedId = personIdOf(source)
        val duplicate = updated[generatedId]?.takeIf { it.id != stable.id && it.sourceIds == setOf(source) }
        if (bySource[source].orEmpty().any { it.id != stable.id && it.id != duplicate?.id }) continue
        if (duplicate != null) {
            updated.remove(duplicate.id)
            updated[stable.id] = stable.changed(
                avatarHash = stable.avatarHash.ifEmpty { duplicate.avatarHash },
                videoIds = (stable.videoIds + duplicate.videoIds).distinct(),
                kinds = stable.kinds + duplicate.kinds,
                latest = maxOf(stable.latest, duplicate.latest),
                also = (stable.also + duplicate.name + duplicate.also).filterNot { it == stable.name }.distinct(),
                sourceIds = stable.sourceIds + source,
            )
        } else if (source !in stable.sourceIds) {
            updated[stable.id] = stable.changed(sourceIds = stable.sourceIds + source)
        }
    }
    val result = updated.values.toList()
    return if (result == people) this else changed(people = result)
}

private fun distinctBindings(evidence: Collection<Pair<String, String>>): List<Pair<String, String>> {
    val sourceCounts = evidence.groupingBy { it.first }.eachCount()
    val personCounts = evidence.groupingBy { it.second }.eachCount()
    return evidence.filter { sourceCounts[it.first] == 1 && personCounts[it.second] == 1 }
}
