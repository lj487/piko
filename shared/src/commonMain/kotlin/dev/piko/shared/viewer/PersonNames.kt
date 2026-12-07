package dev.piko.shared.viewer

import dev.piko.shared.search.nfkcNormalize
import dev.piko.shared.viewer.imports.RuleData

/** Resolve confirmed names before assigning newly discovered videos. */
internal class PersonNames(index: PeopleIndex, private val rules: RuleData?) {
    private val indexed = index.people.filter { it.folderId == null }
    private val byId = indexed.associateBy { it.id }
    private val legacy = indexed.filter { person -> person.sourceIds.isEmpty() }
    private val legacyById = legacy.associateBy { it.id }
    private val legacyByName = legacy.groupBy { key(it.name) }
    private val legacySpellings = legacy.flatMap { person ->
        (person.also + listOfNotNull(person.automaticNameSource)).map { key(it) to person }
    }.groupBy({ it.first }, { it.second })
    private val bySource = indexed.flatMap { person -> person.sourceIds.map { it to person } }.groupBy({ it.first }, { it.second })
    private val byName = indexed.filter { it.automaticNameSource == null }.groupBy { key(it.name) }
    private val translations = rules?.names.orEmpty().entries.groupBy({ key(it.key) }, { it.value })
    private val aliasGroups = buildMap<String, Set<String>> {
        for (group in rules?.personAliases.orEmpty()) {
            val names = group.map(::key).filter { it.isNotEmpty() }.toSet()
            for (name in names) put(name, get(name).orEmpty() + names)
        }
    }
    private val hidden = index.edits.orEmpty().filter { it.kind == EditKind.HIDE && it.state == DoneEdit.State.OK }
        .mapTo(mutableSetOf()) { key(it.from) }

    private val resolved = mutableMapOf<String, String?>()

    fun resolve(source: String): String? = resolved.getOrPut(source) { resolveUncached(source) }

    fun resolveAll(sources: List<String>): Map<String, List<String>> =
        sources.mapNotNull { source -> resolve(source)?.let { it to source.trim() } }
            .groupBy({ it.first }, { it.second })

    fun spellings(name: String): List<String> = listOfNotNull(key(name), resolve(name)?.let(::key))

    fun automaticDisplay(name: String, sources: List<String>): String? {
        if (byId[personIdOf(name)] != null || byName[key(name)].orEmpty().isNotEmpty()) return null
        if (key(name) in translations || sources.none { key(name) == key(it) }) return null
        return japanesePersonDisplay(name, rules?.trad.orEmpty())
    }

    fun legacyMatch(name: String): Person? {
        val spelling = key(name)
        val exact = legacyByName[spelling].orEmpty() + listOfNotNull(legacyById[personIdOf(name)], legacyById[personIdOf(clean(name))])
        return ((exact + confirmedLegacyMatches(spelling)).distinctBy { it.id }.singleOrNull())
            ?.takeUnless { spelling in hidden || key(it.name) in hidden }
    }

    fun confirmedLegacyMatch(name: String): Person? {
        val spelling = key(name)
        val confirmed = confirmedLegacyMatches(spelling).distinctBy { it.id }.singleOrNull() ?: return null
        return confirmed.takeIf { legacyMatch(name)?.id == it.id }
    }

    private fun confirmedLegacyMatches(spelling: String): List<Person> {
        val approved = translations[spelling].orEmpty().map(::key).distinct()
        if (approved.size > 1) return emptyList()
        val aliases = (aliasGroups[spelling].orEmpty() + approved) - spelling
        return legacySpellings[spelling].orEmpty() + aliases.flatMap { legacyByName[it].orEmpty() }
    }

    fun identified(actor: AvbaseActor, source: String): Person? {
        val raw = clean(actor.name)
        if (raw.isBlank() || key(raw) in hidden) return null
        val bound = bySource[source].orEmpty()
        if (bound.size > 1) return null
        val existing = bound.singleOrNull()
        if (existing != null) {
            if (key(existing.name) in hidden) return null
            return existing.changed(also = (existing.also + raw).filterNot { it == existing.name }.distinct(),
                sourceIds = existing.sourceIds + source)
        }
        val approved = translations[key(raw)].orEmpty().distinctBy(::key).singleOrNull()
        val automatic = if (approved == null && source.startsWith("avbase:")) japanesePersonDisplay(raw, rules?.trad.orEmpty()) else null
        val label = approved ?: automatic ?: raw
        if (key(label) in hidden) return null
        return Person(personIdOf(source), label, also = listOf(raw).filterNot { it == label },
            automaticNameSource = raw.takeIf { automatic != null }, sourceIds = setOf(source))
    }

    fun applyConfirmedDisplay(index: PeopleIndex): PeopleIndex {
        if (translations.isEmpty()) return index
        val names = index.people.map { person ->
            val raw = person.automaticNameSource ?: return@map person
            val approved = translations[key(raw)].orEmpty().distinctBy(::key).singleOrNull()
                ?.takeUnless { it.isBlank() || key(it) in hidden } ?: return@map person
            person.changed(name = approved, also = (person.also + raw).distinct(), automaticNameSource = null)
        }
        return if (names == index.people) index else index.changed(people = names)
    }

    private fun resolveUncached(source: String): String? {
        val sourceKey = key(source)
        if (sourceKey.isEmpty() || sourceKey in hidden) return null
        val existing = byName[sourceKey].orEmpty()
        if (existing.size > 1) return null
        if (existing.isNotEmpty()) return existing.single().name
        // The original hash still identifies a person renamed in the index.
        byId[personIdOf(source)]?.let { person -> return source.takeUnless { key(person.name) in hidden } }

        val mapped = translations[sourceKey].orEmpty().distinctBy(::key)
        if (mapped.size > 1) return null
        val preferred = mapped.singleOrNull()
        val aliases = aliasGroups[sourceKey].orEmpty() + listOfNotNull(preferred?.let(::key))
        val matches = aliases.flatMap { byName[it].orEmpty() }.distinctBy { it.id }
        if (matches.isNotEmpty()) return matches.singleOrNull()?.name?.takeUnless { key(it) in hidden }

        return (preferred ?: clean(source)).takeUnless { key(it) in hidden }
    }

    private fun key(name: String): String = clean(name).lowercase()

    private fun clean(name: String): String = nfkcNormalize(name).trim().replace(spaces, " ")

    private companion object {
        val spaces = Regex("[\\s\\p{Z}]+")
    }
}
