package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.stemOf
import dev.piko.shared.viewer.imports.normalizeVersionSuffix
import dev.piko.shared.viewer.imports.normalizedVersionMark

internal data class VideoSearchKey(val code: String?, val part: String?, val tags: List<String>) {
    fun matches(term: String) = code?.contains(term, true) == true || tags.any { it.contains(term, true) }
}

private fun versionBase(name: String): String {
    val stem = normalizeVersionSuffix(stemOf(name))
    return stem.removeSuffix(normalizedVersionMark(stem)).trim().lowercase()
}

fun PeopleIndex.versionsOf(name: String): List<String> {
    val av = dev.piko.shared.naming.parseMediaName(name).av
    if (av != null) return searchKeys.filterValues { it.code == av.code && it.part == av.part }.keys.toList()
    val base = versionBase(name)
    if (base.isBlank()) return emptyList()
    return files.filterValues { versionBase(it.name) == base }.keys.toList()
}

private fun Person.matches(term: String) = name.contains(term, true) || also.any { it.contains(term, true) } ||
    kinds.any { it.wire.contains(term, true) || when (it) {
        PersonKind.CODE -> "番号主演"
        PersonKind.PERSON -> "人物"
        PersonKind.WESTERN -> "欧美"
        PersonKind.UNNAMED -> "未命名"
        PersonKind.OTHER -> "其他"
    }.contains(term) }

fun PeopleIndex.matchingPeople(query: String): List<Person> {
    val term = query.trim()
    if (term.isBlank()) return people
    val ids = files.filter { (id, file) -> file.name.contains(term, true) || searchKeys[id]?.matches(term) == true }.keys
    return people.filter { it.matches(term) || it.videoIds.any(ids::contains) }
}

/** Filter the current account's local index only. No directory scans or cloud calls. */
fun PeopleIndex.libraryVideoIds(
    query: String,
    favourites: Set<String>? = null,
    subtitledOnly: Boolean = false,
    watched: Set<String>? = null,
    unseenOnly: Boolean = false,
): List<String> {
    val term = query.trim()
    val matches = if (term.isEmpty()) emptySet() else people.asSequence()
        .filter { it.matches(term) }
        .flatMap { it.videoIds.asSequence() }.toHashSet()
    return files.asSequence().filter { (id, file) ->
        (favourites == null || id in favourites) &&
            (!subtitledOnly || subtitled?.contains(id) == true) &&
            (!unseenOnly || watched?.contains(id) != true) &&
            (term.isEmpty() || id in matches || file.name.contains(term, true) || id.contains(term, true) || searchKeys[id]?.matches(term) == true)
    }.sortedByDescending { it.value.created }.map { it.key }.toList()
}
